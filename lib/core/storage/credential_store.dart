import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';

abstract interface class CredentialStore {
  Future<String?> read();
  Future<void> write(String value);
  Future<void> delete();
}

abstract interface class CredentialStoreAvailability {
  Future<void> ensureAvailable();
}

class CredentialStorageUnavailable implements Exception {
  const CredentialStorageUnavailable();

  static const message = '系统安全存储不可用，暂时无法保存登录。请先恢复系统密钥服务后再扫码；本应用不要求设置车机密码。';

  @override
  String toString() => message;
}

/// Writes a complete encrypted slot before switching the active reference.
/// An explicit signed-out marker prevents orphan slots from restoring a login.
class SystemCredentialStore implements CredentialStore {
  SystemCredentialStore({
    FlutterSecureStorage? storage,
    String keyPrefix = 'bilisail.web_session.v1',
    this.retainSignedOutMarker = false,
  }) : _storage = storage ?? defaultStorage,
       _prefix = keyPrefix;

  // Ad-hoc macOS distribution cannot authorize Keychain Sharing. Keep secrets
  // in the system Keychain without requiring a provisioning profile.
  static const defaultStorage = FlutterSecureStorage(
    aOptions: AndroidOptions(resetOnError: false),
    mOptions: MacOsOptions(usesDataProtectionKeychain: false),
  );

  final FlutterSecureStorage _storage;
  final String _prefix;
  final bool retainSignedOutMarker;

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
    String? reference;
    try {
      reference = await _storage.read(key: '$_prefix.active');
    } on Object {
      // A previously stored active pointer may be undecryptable after a
      // Keystore reset; allow overwriting with a fresh verified slot instead
      // of permanently blocking re-login.
      reference = null;
    }
    final slot = reference == 'a' ? 'b' : 'a';
    await _storage.write(key: '$_prefix.$slot', value: value);
    if (await _storage.read(key: '$_prefix.$slot') != value) {
      throw StateError('Secure credential snapshot was not persisted');
    }
    await _storage.write(key: '$_prefix.active', value: slot);
    if (await _storage.read(key: '$_prefix.active') != slot) {
      throw StateError('Secure credential reference was not persisted');
    }
  }

  @override
  Future<void> delete() async {
    await _storage.write(key: '$_prefix.active', value: 'signed_out');
    if (await _storage.read(key: '$_prefix.active') != 'signed_out') {
      throw StateError('Secure signed-out marker was not persisted');
    }
    await _storage.delete(key: '$_prefix.a');
    await _storage.delete(key: '$_prefix.b');
    if (!retainSignedOutMarker) {
      await _storage.delete(key: '$_prefix.active');
    }
  }
}

class AndroidCompatibleCredentialStore
    implements CredentialStore, CredentialStoreAvailability {
  AndroidCompatibleCredentialStore({
    String keyPrefix = 'bilisail.web_session.v1',
    FlutterSecureStorage? legacyStorage,
    FlutterSecureStorage? aesStorage,
    Future<bool> Function()? useAes,
  }) : _hasCustomLegacy = legacyStorage != null,
       _legacy = SystemCredentialStore(
         storage: legacyStorage,
         keyPrefix: keyPrefix,
       ),
       _aes = SystemCredentialStore(
         storage: aesStorage ?? _aesStorage,
         keyPrefix: keyPrefix,
         retainSignedOutMarker: true,
       ),
       _useAes = useAes ?? _detectAes;

  static const _channel = MethodChannel('dev.bilisail/credential_storage');
  static const _aesStorage = _AndroidAesStorage();

  static Future<bool> _detectAes() async =>
      await _channel.invokeMethod<bool>('useAutomaticAes') ?? false;

  static Future<bool> _hasNativeLegacyData(String prefix) async {
    try {
      return await _channel.invokeMethod<bool>('hasLegacyData', {
            'prefix': prefix,
          }) ??
          true;
    } on MissingPluginException {
      return true;
    }
  }

  static Future<bool> _clearNativeLegacyKeys(String prefix) async {
    try {
      return await _channel.invokeMethod<bool>('clearLegacyKeys', {
            'prefix': prefix,
          }) ??
          false;
    } on MissingPluginException {
      return false;
    }
  }

  final bool _hasCustomLegacy;
  final SystemCredentialStore _legacy;
  final SystemCredentialStore _aes;
  final Future<bool> Function() _useAes;
  Future<bool>? _selected;

  Future<bool> get _usesAes =>
      _selected ??= _useAes().catchError((Object error, StackTrace stack) {
        _selected = null;
        Error.throwWithStackTrace(error, stack);
      });

  @override
  Future<void> ensureAvailable() async {
    if (await _usesAes) {
      await _aesStorage.ensureAvailable();
    }
  }

  @override
  Future<String?> read() async {
    if (!await _usesAes) return _legacy.read();
    final reference = await _aes._storage.read(key: '${_aes._prefix}.active');
    if (reference == 'signed_out') return null;
    final saved = await _aes.read();
    if (saved != null) return saved;
    if (reference != null) {
      throw StateError('Secure credential snapshot is missing');
    }
    if (!_hasCustomLegacy && !await _hasNativeLegacyData(_legacy._prefix)) {
      return null;
    }
    final legacy = await _legacy.read();
    if (legacy != null) await _aes.write(legacy);
    return legacy;
  }

  @override
  Future<void> write(String value) async {
    if (await _usesAes) {
      await _aes.write(value);
    } else {
      await _legacy.write(value);
    }
  }

  @override
  Future<void> delete() async {
    if (!await _usesAes) return _legacy.delete();
    await _aes.delete();
    if (!_hasCustomLegacy && await _clearNativeLegacyKeys(_legacy._prefix)) {
      return;
    }
    await _legacy.delete();
  }
}

class _AndroidAesStorage extends FlutterSecureStorage {
  const _AndroidAesStorage();

  static const _channel = MethodChannel('dev.bilisail/credential_storage');

  Future<Result?> _invoke<Result>(
    String method, [
    Map<String, String?>? arguments,
  ]) async {
    try {
      return await _channel.invokeMethod<Result>(method, arguments);
    } on PlatformException {
      throw const CredentialStorageUnavailable();
    }
  }

  Future<void> ensureAvailable() => _invoke<void>('checkAvailability').timeout(
    const Duration(seconds: 10),
    onTimeout: () => throw const CredentialStorageUnavailable(),
  );

  @override
  Future<String?> read({
    required String key,
    AppleOptions? iOptions,
    AndroidOptions? aOptions,
    LinuxOptions? lOptions,
    WebOptions? webOptions,
    AppleOptions? mOptions,
    WindowsOptions? wOptions,
  }) => _invoke<String>('read', {'key': key});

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
  }) => _invoke<void>('write', {'key': key, 'value': value});

  @override
  Future<void> delete({
    required String key,
    AppleOptions? iOptions,
    AndroidOptions? aOptions,
    LinuxOptions? lOptions,
    WebOptions? webOptions,
    AppleOptions? mOptions,
    WindowsOptions? wOptions,
  }) => _invoke<void>('delete', {'key': key});
}
