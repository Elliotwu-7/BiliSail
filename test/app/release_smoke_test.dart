import 'dart:async';

import 'package:bilisail/app/release_smoke.dart';
import 'package:bilisail/core/storage/app_database.dart';
import 'package:bilisail/core/storage/credential_store.dart';
import 'package:bilisail/features/auth/domain/auth_repository.dart';
import 'package:bilisail/features/feed/data/app_recommendation_identity_store.dart';
import 'package:drift/native.dart';
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';

const runId = '0123456789abcdef0123456789abcdef';

ReleaseSmokeRequest request(String phase) =>
    ReleaseSmokeRequest.parse([ReleaseSmokeRequest.flag, phase, runId])
        as ReleaseSmokeRequest;

void main() {
  testWidgets('AES availability check is isolated and maps native failure', (
    tester,
  ) async {
    const channel = MethodChannel('dev.bilisail/credential_storage');
    final calls = <String>[];
    var fail = false;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      calls.add(call.method);
      expect(call.arguments, isNull);
      if (fail) throw PlatformException(code: 'secure_storage_failure');
      return null;
    });
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        channel,
        null,
      ),
    );
    final store = AndroidCompatibleCredentialStore(useAes: () async => true);
    await store.ensureAvailable();
    fail = true;
    await expectLater(
      store.ensureAvailable(),
      throwsA(isA<CredentialStorageUnavailable>()),
    );
    expect(calls, ['checkAvailability', 'checkAvailability']);
    await AndroidCompatibleCredentialStore(useAes: () async => false)
        .ensureAvailable();
    expect(calls, hasLength(2));
  });

  testWidgets('AES availability timeout never proceeds to a credential write', (
    tester,
  ) async {
    const channel = MethodChannel('dev.bilisail/credential_storage');
    final pending = Completer<void>();
    final calls = <String>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      calls.add(call.method);
      return pending.future;
    });
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        channel,
        null,
      ),
    );
    final store = AndroidCompatibleCredentialStore(useAes: () async => true);
    final result = expectLater(
      store.ensureAvailable(),
      throwsA(isA<CredentialStorageUnavailable>()),
    );
    await tester.pump();
    await tester.pump(const Duration(seconds: 10));
    await result;
    pending.complete();
    await tester.pump();
    expect(calls, ['checkAvailability']);
  });

  test(
    'startup guest cleanup keeps both production credential stores intact',
    () async {
      final storage = MemorySecureStorage();
      await SystemCredentialStore(storage: storage)
          .write('private web session');
      await SystemCredentialStore(
        storage: storage,
        keyPrefix: 'bilisail.app_recommendation.v1',
      ).write('private legacy app session');
      final before = Map<String, String>.of(storage.values);
      final smoke = request('startup');
      expect(await smoke.bootstrapCredentials(storage: storage).read(), isNull);

      final database = AppDatabase(NativeDatabase.memory());
      final changes = StreamController<AuthState>.broadcast(sync: true);
      final identity = AppRecommendationIdentityStore(
        database: database,
        credentials: smoke.recommendationCredentials(storage: storage),
        accountScope: () => 'guest',
        accountChanges: changes.stream,
      );
      try {
        changes.add(const AuthState());
        // close drains the actual guest-triggered legacy deletion queue.
        await identity.close();
        expect(storage.values, before);
      } finally {
        await changes.close();
        await database.close();
      }
    },
  );

  testWidgets(
    'a hung credential write times out without replay or later steps',
    (tester) async {
      final gate = Completer<void>();
      final storage = MemorySecureStorage(writeGate: gate.future);
      final stages = <ReleaseCredentialStep>[];
      final result = expectLater(
        request('write').probeCredentials(storage: storage, onStep: stages.add),
        throwsA(isA<TimeoutException>()),
      );
      await tester.pump();
      expect(stages.last, ReleaseCredentialStep.writeFirst);
      await tester.pump(const Duration(seconds: 10));
      await result;
      expect(storage.writes, hasLength(1));
      expect(stages.last, ReleaseCredentialStep.writeFirst);
    },
  );

  test('background smoke gets a first frame after window activation', () async {
    final frame = Completer<void>();
    var completed = false;
    unawaited(
      request('startup')
          .waitForFirstFrame(
            activate: () async => frame.complete(),
            rasterized: () => frame.future,
          )
          .then((_) => completed = true),
    );
    await Future<void>.delayed(Duration.zero);
    expect(completed, isTrue);
  });

  test(
    'platform storage retains credentials on Android errors and macOS signing',
    () {
      final storage = SystemCredentialStore.defaultStorage;
      expect(storage.mOptions.toMap()['usesDataProtectionKeychain'], 'false');
      expect(storage.mOptions.groupId, isNull);
      expect(
        storage.aOptions.toMap(),
        const AndroidOptions(resetOnError: false).toMap(),
      );
      expect(storage.iOptions.toMap(), const IOSOptions().toMap());
      expect(storage.wOptions.toMap(), const WindowsOptions().toMap());
    },
  );

  test('normal launch is inert and malformed probe arguments are rejected', () {
    expect(ReleaseSmokeRequest.parse([]), isNull);
    expect(ReleaseSmokeRequest.parse(['--normal']), isNull);
    for (final arguments in [
      [ReleaseSmokeRequest.flag],
      [ReleaseSmokeRequest.flag, 'delete-all', runId],
      [ReleaseSmokeRequest.flag, 'write', 'bilisail.web_session.v1'],
      [ReleaseSmokeRequest.flag, 'write', runId, '--extra'],
      ['--other', ReleaseSmokeRequest.flag, 'write', runId],
    ]) {
      expect(() => ReleaseSmokeRequest.parse(arguments), throwsFormatException);
    }
  });

  test(
    'new process reads saved snapshot and deletes both slots; user survives',
    () async {
      final storage = MemorySecureStorage();
      final user = SystemCredentialStore(storage: storage);
      await user.write('private user session');
      final before = Map<String, String>.of(storage.values);
      await request('startup').probeCredentials(storage: storage);
      expect(storage.values, before);
      await request('write').probeCredentials(storage: storage);
      expect(storage.values.keys, contains('${request('write').prefix}.a'));
      expect(storage.values.keys, contains('${request('write').prefix}.b'));
      // Each request constructs a fresh credential store, just like a restart.
      await request('read-delete').probeCredentials(storage: storage);
      await request('verify-deleted').probeCredentials(storage: storage);
      expect(storage.values, before);
      expect(await user.read(), 'private user session');
    },
  );

  test(
    'silent writes and missing persisted snapshots fail the probe',
    () async {
      await expectLater(
        request('write')
            .probeCredentials(storage: MemorySecureStorage(dropWrites: true)),
        throwsStateError,
      );
      await expectLater(
        request('read-delete').probeCredentials(storage: MemorySecureStorage()),
        throwsStateError,
      );
    },
  );

  test(
    'missing snapshot write never switches the active credential slot',
    () async {
      final storage = MemorySecureStorage();
      final credentials = SystemCredentialStore(storage: storage);
      await credentials.write('previous');
      storage.dropKeys.add('bilisail.web_session.v1.b');
      await expectLater(credentials.write('replacement'), throwsStateError);
      expect(storage.values['bilisail.web_session.v1.active'], 'a');
      expect(await credentials.read(), 'previous');
    },
  );

  test(
    'missing active reference write is not reported as successful',
    () async {
      final storage = MemorySecureStorage();
      final credentials = SystemCredentialStore(storage: storage);
      await credentials.write('previous');
      storage.dropKeys.add('bilisail.web_session.v1.active');
      await expectLater(credentials.write('replacement'), throwsStateError);
      expect(await credentials.read(), 'previous');
    },
  );

  test(
    'signed out marker takes precedence over orphan credential slots',
    () async {
      final storage = MemorySecureStorage();
      storage.values.addAll({
        'bilisail.web_session.v1.active': 'signed_out',
        'bilisail.web_session.v1.a': 'orphan',
      });
      expect(await SystemCredentialStore(storage: storage).read(), isNull);
    },
  );

  test(
    'orphan slots fail deletion check even when active reference is absent',
    () async {
      final storage = MemorySecureStorage();
      storage.values['${request('verify-deleted').prefix}.b'] = 'orphan';
      await expectLater(
        request('verify-deleted').probeCredentials(storage: storage),
        throwsStateError,
      );
      await request('cleanup').probeCredentials(storage: storage);
      expect(storage.values, isEmpty);
    },
  );

  test(
    'E371 copies a readable legacy session into separate AES storage',
    () async {
      final legacy = MemorySecureStorage();
      final aes = MemorySecureStorage();
      await SystemCredentialStore(storage: legacy).write('legacy-session');
      final compatible = AndroidCompatibleCredentialStore(
        legacyStorage: legacy,
        aesStorage: aes,
        useAes: () async => true,
      );
      expect(await compatible.read(), 'legacy-session');
      expect(
        await SystemCredentialStore(storage: aes).read(),
        'legacy-session',
      );
      expect(
        await SystemCredentialStore(storage: legacy).read(),
        'legacy-session',
      );
      await compatible.write('new-session');
      expect(await compatible.read(), 'new-session');
    },
  );

  test('E371 retains sign-out marker if legacy deletion fails', () async {
    final legacy = MemorySecureStorage();
    final aes = MemorySecureStorage();
    await SystemCredentialStore(storage: legacy).write('old-session');
    final compatible = AndroidCompatibleCredentialStore(
      legacyStorage: legacy,
      aesStorage: aes,
      useAes: () async => true,
    );
    await compatible.write('new-session');
    legacy.dropKeys.add('bilisail.web_session.v1.active');
    await expectLater(compatible.delete(), throwsStateError);
    expect(await compatible.read(), isNull);
    expect(await SystemCredentialStore(storage: legacy).read(), 'old-session');
  });

  test('other Android devices retain legacy secure storage', () async {
    final legacy = MemorySecureStorage();
    final aes = MemorySecureStorage();
    final compatible = AndroidCompatibleCredentialStore(
      legacyStorage: legacy,
      aesStorage: aes,
      useAes: () async => false,
    );
    await compatible.write('legacy-only');
    expect(await compatible.read(), 'legacy-only');
    expect(aes.values, isEmpty);
  });

  test(
    'missing selected AES slot never revives an older legacy account',
    () async {
      final legacy = MemorySecureStorage();
      final aes = MemorySecureStorage();
      await SystemCredentialStore(storage: legacy).write('old-session');
      aes.values['bilisail.web_session.v1.active'] = 'a';
      final compatible = AndroidCompatibleCredentialStore(
        legacyStorage: legacy,
        aesStorage: aes,
        useAes: () async => true,
      );
      await expectLater(compatible.read(), throwsStateError);
      expect(
        await SystemCredentialStore(storage: legacy).read(),
        'old-session',
      );
    },
  );

  test(
    'write recovers when existing active pointer is undecryptable',
    () async {
      final storage = MemorySecureStorage()
        ..failReadKeys.add('bilisail.web_session.v1.active');
      final credentials = SystemCredentialStore(storage: storage);
      await credentials.write('fresh-session');
      expect(storage.values['bilisail.web_session.v1.active'], 'a');
      expect(storage.values['bilisail.web_session.v1.a'], 'fresh-session');
      expect(await credentials.read(), 'fresh-session');
    },
  );

  testWidgets(
    'E371 skips legacy RSA read and delete when native store has no legacy keys',
    (tester) async {
      const channel = MethodChannel('dev.bilisail/credential_storage');
      final calls = <String>[];
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
        call,
      ) async {
        calls.add(call.method);
        return switch (call.method) {
          'useAutomaticAes' => true,
          'hasLegacyData' => false,
          'clearLegacyKeys' => true,
          'read' => null,
          'write' => null,
          'delete' => null,
          _ => null,
        };
      });
      addTearDown(
        () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          channel,
          null,
        ),
      );
      final aes = MemorySecureStorage();
      final compatible = AndroidCompatibleCredentialStore(
        aesStorage: aes,
        useAes: () async => true,
      );
      expect(await compatible.read(), isNull);
      await compatible.delete();
      expect(calls, ['hasLegacyData', 'clearLegacyKeys']);
      expect(aes.values['bilisail.web_session.v1.active'], 'signed_out');
    },
  );

  test('cleanup only removes its isolated prefix', () async {
    final storage = MemorySecureStorage();
    await request('write').probeCredentials(storage: storage);
    await request('startup')
        .bootstrapCredentials(storage: storage)
        .write('bootstrap');
    await request('startup')
        .recommendationCredentials(storage: storage)
        .write('legacy');
    storage.values['bilisail.web_session.v1.active'] = 'a';
    storage.values['another.probe.b'] = 'keep';
    await request('cleanup').probeCredentials(storage: storage);
    expect(storage.values, {
      'bilisail.web_session.v1.active': 'a',
      'another.probe.b': 'keep',
    });
  });
}

class MemorySecureStorage extends FlutterSecureStorage {
  MemorySecureStorage({this.dropWrites = false, this.writeGate});
  final bool dropWrites;
  final Future<void>? writeGate;
  final writes = <String>[];
  final dropKeys = <String>{};
  final failReadKeys = <String>{};
  final values = <String, String>{};

  @override
  Future<String?> read({
    required String key,
    AppleOptions? iOptions,
    AndroidOptions? aOptions,
    LinuxOptions? lOptions,
    WebOptions? webOptions,
    AppleOptions? mOptions,
    WindowsOptions? wOptions,
  }) async {
    if (failReadKeys.remove(key)) {
      throw const CredentialStorageUnavailable();
    }
    return values[key];
  }

  @override
  Future<void> write({
    required String key,
    required String? value,
    AppleOptions? iOptions,
    AndroidOptions? aOptions,
    LinuxOptions? lOptions,
    WebOptions? webOptions,
    AppleOptions? mOptions,
    WindowsOptions? wOptions,
  }) async {
    writes.add(key);
    await writeGate;
    if (dropWrites || dropKeys.contains(key)) return;
    if (value == null) {
      values.remove(key);
    } else {
      values[key] = value;
    }
  }

  @override
  Future<void> delete({
    required String key,
    AppleOptions? iOptions,
    AndroidOptions? aOptions,
    LinuxOptions? lOptions,
    WebOptions? webOptions,
    AppleOptions? mOptions,
    WindowsOptions? wOptions,
  }) async {
    values.remove(key);
  }
}
