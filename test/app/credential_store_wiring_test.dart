import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

String _stripDartComments(String source) {
  final withoutBlock = source.replaceAll(
    RegExp(r'/\*[\s\S]*?\*/', multiLine: true),
    '',
  );
  return withoutBlock.replaceAll(RegExp(r'//.*$', multiLine: true), '');
}

String _normalizeArgs(String args) =>
    args.replaceAll(RegExp(r'\s+'), '').replaceFirst(RegExp(r',$'), '');

void main() {
  test('production Dart files outside credential_store, dependencies, and release_smoke never instantiate SystemCredentialStore or FlutterSecureStorage directly', () {
    const allowed = {
      'lib/core/storage/credential_store.dart',
      'lib/app/dependencies.dart',
      'lib/app/release_smoke.dart',
    };
    final violations = <String>[];
    for (final root in [Directory('lib'), Directory('packages')]) {
      if (!root.existsSync()) continue;
      for (final entity in root.listSync(recursive: true)) {
        if (entity is! File || !entity.path.endsWith('.dart')) continue;
        final relative = entity.path.replaceAll('\\', '/');
        if (relative.contains('/test/') || relative.contains('/tool/')) {
          continue;
        }
        if (allowed.contains(relative)) continue;
        final code = _stripDartComments(entity.readAsStringSync());
        if (RegExp(r'\b(SystemCredentialStore|FlutterSecureStorage)\b')
            .hasMatch(code)) {
          violations.add(relative);
        }
      }
    }
    expect(
      violations,
      isEmpty,
      reason: 'Production code must route Android credentials through AndroidCompatibleCredentialStore in lib/app/dependencies.dart.',
    );
  });

  test('dependencies.dart guards every CredentialStore instantiation with AndroidCompatibleCredentialStore on Android', () {
    final code = _stripDartComments(
      File('lib/app/dependencies.dart').readAsStringSync(),
    );
    expect(
      RegExp(r'\bFlutterSecureStorage\b').hasMatch(code),
      isFalse,
      reason: 'dependencies.dart must not instantiate FlutterSecureStorage directly.',
    );

    final guardedPattern = RegExp(
      r'Platform\.isAndroid\s*\?\s*AndroidCompatibleCredentialStore\(([^)]*)\)\s*:\s*SystemCredentialStore\(([^)]*)\)',
      dotAll: true,
    );
    final guardedMatches = guardedPattern.allMatches(code).toList();
    final allSystemCalls = RegExp(r'\bSystemCredentialStore\s*\(')
        .allMatches(code)
        .toList();
    final allAndroidCalls = RegExp(r'\bAndroidCompatibleCredentialStore\s*\(')
        .allMatches(code)
        .toList();

    expect(
      guardedMatches.length,
      allSystemCalls.length,
      reason: 'Every SystemCredentialStore in dependencies.dart must have a matching Platform.isAndroid ? AndroidCompatibleCredentialStore(...) branch.',
    );
    expect(guardedMatches.length, allAndroidCalls.length);

    final normalizedPrefixes = <String>{};
    final nativeKeyRegex = RegExp(r'^[A-Za-z0-9_.-]{1,200}$');
    for (final match in guardedMatches) {
      final androidArgs = _normalizeArgs(match.group(1)!);
      final fallbackArgs = _normalizeArgs(match.group(2)!);
      expect(
        androidArgs,
        fallbackArgs,
        reason: 'Android and non-Android CredentialStore branches must share identical keyPrefix configuration.',
      );
      final prefixMatch = RegExp(r"""keyPrefix:'([^']+)'""")
          .firstMatch(androidArgs);
      final prefix = prefixMatch?.group(1) ?? 'bilisail.web_session.v1';
      normalizedPrefixes.add(prefix);
      for (final key in [prefix, '$prefix.active', '$prefix.a', '$prefix.b']) {
        expect(
          nativeKeyRegex.hasMatch(key),
          isTrue,
          reason: 'CredentialStorageHandler KEY_REGEX must accept $key.',
        );
      }
    }

    expect(
      normalizedPrefixes,
      containsAll([
        'bilisail.web_session.v1',
        'bilisail.web_device.v1',
        'bilisail.app_recommendation.v1',
      ]),
    );
  });
}
