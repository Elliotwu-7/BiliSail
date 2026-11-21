import 'dart:io';

import 'package:bilisail/core/storage/credential_store.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:path_provider/path_provider.dart';

void main() {
  IntegrationTestWidgetsFlutterBinding.ensureInitialized();
  testWidgets('E371 secure credentials survive process restart', (
    tester,
  ) async {
    const channel = MethodChannel('dev.bilisail/credential_storage');
    expect(await channel.invokeMethod<bool>('useAutomaticAes'), isTrue);
    final directory = await getApplicationSupportDirectory();
    final marker = File('${directory.path}/bilisail-aes-validation-marker');
    final store = AndroidCompatibleCredentialStore(
      keyPrefix: 'bilisail.validation.cross_process',
    );
    if (!await marker.exists()) {
      await store.write('synthetic-credential-only');
      expect(await store.read(), 'synthetic-credential-only');
      await marker.writeAsString('written', flush: true);
    } else {
      expect(await store.read(), 'synthetic-credential-only');
      try {
        await store.delete();
      } catch (_) {
        expect(await store.read(), isNull);
      }
      expect(await store.read(), isNull);
      await channel.invokeMethod<void>('delete', {
        'key': 'bilisail.validation.cross_process.active',
      });
      await marker.delete();
    }
  });
}
