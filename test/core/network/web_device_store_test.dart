import 'dart:convert';

import 'package:bilisail/core/network/web_device_store.dart';
import 'package:bilisail/core/storage/credential_store.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('secure device slot persists only device fields', () async {
    final credentials = _Credentials();
    final store = WebDeviceStore(credentials);
    await store.save({
      'buvid3': 'three',
      'buvid4': 'four',
      'SESSDATA': 'secret',
    });
    expect(jsonDecode(credentials.value!), {
      'version': 1,
      'buvid3': 'three',
      'buvid4': 'four',
    });
    expect(await store.load(), {'buvid3': 'three', 'buvid4': 'four'});
  });

  test(
    'missing or invalid saved identity can be obtained from server',
    () async {
      final credentials = _Credentials();
      final store = WebDeviceStore(credentials);
      for (final value in [null, '{', '{"version":2}', '[]']) {
        credentials.value = value;
        expect(await store.load(), isNull);
      }
    },
  );

  test(
    'secure storage failure propagates without plaintext fallback',
    () async {
      final credentials = _Credentials()..fail = true;
      final store = WebDeviceStore(credentials);
      await expectLater(store.save({'buvid3': 'three'}), throwsStateError);
      expect(credentials.value, isNull);
    },
  );

  testWidgets(
    'AndroidCompatibleCredentialStore persists web device via AES when legacy Keystore fails',
    (tester) async {
      const credentialChannel = MethodChannel(
        'dev.bilisail/credential_storage',
      );
      const legacyChannel = MethodChannel(
        'plugins.it_nomads.com/flutter_secure_storage',
      );
      final keyRegex = RegExp(r'^[A-Za-z0-9_.-]{1,200}$');
      final aesValues = <String, String>{};
      final hasLegacyPrefixes = <String>[];
      var legacyCalls = 0;

      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        legacyChannel,
        (call) async {
          legacyCalls++;
          throw PlatformException(
            code: 'Exception encountered',
            message: 'java.security.ProviderException: Failed to generate key pair (KeyStoreException: -49)',
          );
        },
      );
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        credentialChannel,
        (call) async {
          final args = (call.arguments as Map?)?.cast<String, Object?>();
          switch (call.method) {
            case 'useAutomaticAes':
              return true;
            case 'hasLegacyData':
              final prefix = args?['prefix'] as String?;
              expect(prefix, isNotNull);
              expect(keyRegex.hasMatch(prefix!), isTrue);
              hasLegacyPrefixes.add(prefix);
              return false;
            case 'read':
              final key = args?['key'] as String?;
              expect(key, isNotNull);
              expect(keyRegex.hasMatch(key!), isTrue);
              return aesValues[key];
            case 'write':
              final key = args?['key'] as String?;
              final value = args?['value'] as String?;
              expect(key, isNotNull);
              expect(value, isNotNull);
              expect(keyRegex.hasMatch(key!), isTrue);
              aesValues[key] = value!;
              return null;
            case 'delete':
              final key = args?['key'] as String?;
              expect(key, isNotNull);
              expect(keyRegex.hasMatch(key!), isTrue);
              aesValues.remove(key);
              return null;
            default:
              throw MissingPluginException('Unexpected method: ${call.method}');
          }
        },
      );
      addTearDown(() {
        tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          credentialChannel,
          null,
        );
        tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          legacyChannel,
          null,
        );
      });

      // Confirm the mocked legacy channel faithfully simulates KeyStoreException -49.
      await expectLater(
        SystemCredentialStore(keyPrefix: 'bilisail.web_device.v1').read(),
        throwsA(isA<PlatformException>()),
      );
      expect(legacyCalls, 1);
      legacyCalls = 0;

      final store = WebDeviceStore(
        AndroidCompatibleCredentialStore(keyPrefix: 'bilisail.web_device.v1'),
      );

      // Cold start: empty AES store + no legacy keys -> null without touching legacy.
      expect(await store.load(), isNull);
      expect(hasLegacyPrefixes, ['bilisail.web_device.v1']);
      expect(legacyCalls, 0);

      // Save device identity through AES channel (ignoring non-device fields).
      await store.save({
        'buvid3': 'b3-e371',
        'buvid4': 'b4-e371',
        'b_nut': '1766880000',
        'SESSDATA': 'secret',
      });
      expect(aesValues['bilisail.web_device.v1.active'], 'a');
      expect(aesValues['bilisail.web_device.v1.a'], isNotNull);
      expect(legacyCalls, 0);

      // Reload reads from AES directly without querying legacy data again.
      expect(await store.load(), {
        'buvid3': 'b3-e371',
        'buvid4': 'b4-e371',
        'b_nut': '1766880000',
      });
      expect(hasLegacyPrefixes, ['bilisail.web_device.v1']);
      expect(legacyCalls, 0);

      // Subsequent save rotates to slot b and remains readable via AES.
      await store.save({
        'buvid3': 'b3-next',
        'buvid4': 'b4-next',
        'b_nut': '1766889999',
      });
      expect(aesValues['bilisail.web_device.v1.active'], 'b');
      expect(await store.load(), {
        'buvid3': 'b3-next',
        'buvid4': 'b4-next',
        'b_nut': '1766889999',
      });
      expect(legacyCalls, 0);
    },
  );
}

class _Credentials implements CredentialStore {
  String? value;
  bool fail = false;
  @override
  Future<String?> read() async => value;
  @override
  Future<void> write(String saved) async {
    if (fail) throw StateError('secure store unavailable');
    value = saved;
  }

  @override
  Future<void> delete() async => value = null;
}
