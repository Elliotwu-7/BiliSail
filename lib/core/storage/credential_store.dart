import 'package:flutter_secure_storage/flutter_secure_storage.dart';

abstract interface class CredentialStore {
  Future<String?> read();
  Future<void> write(String value);
  Future<void> delete();
}

/// Writes a complete encrypted slot before switching the active reference.
/// An explicit signed-out marker prevents orphan slots from restoring a login.
class SystemCredentialStore implements CredentialStore {
  SystemCredentialStore({
    FlutterSecureStorage? storage,
    String keyPrefix = 'bilisail.web_session.v1',
  }) : _storage = storage ?? defaultStorage,
       _prefix = keyPrefix;

  // Ad-hoc macOS distribution cannot authorize Keychain Sharing. Keep secrets
  // in the system Keychain without requiring a provisioning profile.
  static const defaultStorage = FlutterSecureStorage(
    mOptions: MacOsOptions(usesDataProtectionKeychain: false),
  );

  final FlutterSecureStorage _storage;
  final String _prefix;

  @override
  Future<String?> read() async {
    final reference = await _storage.read(key: '$_prefix.active');
    // A signed-out marker must never fall back to an older slot. Other
    // invalid or missing references can occur after an interrupted secure
    // storage write, so probe both slots and recover an available
    // snapshot instead of silently turning the user into a guest.
    if (reference == 'signed_out') return null;
    final slots = switch (reference) {
      'a' => const ['a', 'b'],
      'b' => const ['b', 'a'],
      _ => const ['a', 'b'],
    };
    for (final slot in slots) {
      final value = await _storage.read(key: '$_prefix.$slot');
      if (value != null) return value;
    }
    return null;
  }

  @override
  Future<void> write(String value) async {
    final reference = await _storage.read(key: '$_prefix.active');
    final slot = reference == 'a' ? 'b' : 'a';
    await _storage.write(key: '$_prefix.$slot', value: value);
    await _storage.write(key: '$_prefix.active', value: slot);
  }

  @override
  Future<void> delete() async {
    await _storage.write(key: '$_prefix.active', value: 'signed_out');
    await _storage.delete(key: '$_prefix.a');
    await _storage.delete(key: '$_prefix.b');
    await _storage.delete(key: '$_prefix.active');
  }
}
