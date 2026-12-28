import 'dart:async';
import 'dart:ffi' show Abi;

import '../android_audio_output.dart';
import 'native_readiness.dart';
import 'validated_source.dart';

const _lavfTimeout = 'rw_timeout=5000000';

/// File-local options replace the global lavf list until mpv unloads the
/// entry. Keep the TLS timeout and let lavf build each Range, including seeks.
Map<String, String> nativeHttpOptions(ValidatedSource plan) {
  final ranges = plan.vodHttpRanges;
  if (ranges == null) return const {};
  return {
    // Some lavf versions default to closing the connection after each range.
    'stream-lavf-o':
        '$_lavfTimeout,multiple_requests=1,initial_request_size=${ranges.initialBytes},'
        'request_size=${ranges.requestBytes}',
  };
}

/// Keep the decoder and DASH pair alive without opening a physical output.
/// mpv's timed null driver still supplies the audio clock and decoded params.
final class MobileAudioRoute {
  String? _savedDriver;
  bool get silent => _savedDriver != null;

  void update({
    required bool muted,
    required String Function(String) read,
    required void Function(String, String) write,
  }) {
    if (muted == silent) return;
    if (muted) {
      final driver = read('ao');
      write('ao', 'null');
      _savedDriver = driver;
    } else {
      write('ao', _savedDriver!);
      _savedDriver = null;
    }
  }
}

/// Resolve the Android mpv audio driver string. On Android x86_64 vehicle
/// builds (e.g. E371), mpv's audiotrack AO busy-spins (~60% CPU) and starves
/// the audio queue; prefer OpenSL ES when Auto is selected.
String resolveAndroidAudioDriverValue(
  AndroidAudioDriver driver, {
  bool? isAndroidX64,
}) {
  final x64 = isAndroidX64 ?? Abi.current() == Abi.androidX64;
  if (x64 && driver == AndroidAudioDriver.auto) {
    return 'opensles,aaudio,audiotrack';
  }
  return driver.mpvValue;
}

/// The ao option itself reloads mpv's output. A mode-only change needs an
/// explicit reload only when the active output's mode changes.
Future<void> applyAndroidAudioOutput(
  AndroidAudioOutput output, {
  required String Function(String) read,
  required void Function(String, String) write,
  required Future<void> Function() reload,
  bool? isAndroidX64,
}) async {
  final activeDriver = read('current-ao');
  final modes = {
    'aaudio': output.mode.mpvValue,
    'opensles': output.mode.openSlMode.label,
    'audiotrack': output.mode.mpvValue,
  };
  var activeModeChanged = false;
  for (final entry in modes.entries) {
    final property = '${entry.key}-performance-mode';
    final current = read(property);
    if (current.isEmpty || current == entry.value) continue;
    write(property, entry.value);
    activeModeChanged |= activeDriver == entry.key;
  }
  final targetAo = resolveAndroidAudioDriverValue(
    output.driver,
    isAndroidX64: isAndroidX64,
  );
  if (read('ao') != targetAo) {
    write('ao', targetAo);
  } else if (activeModeChanged) {
    await reload();
  }
}

/// Native playback defaults, independent of source and playback rate.
/// Pitch correction, audio buffering and decoder queues remain owned by mpv.
Future<void> configureNativePlaybackPolicy({
  required bool isAndroid,
  required bool isMacOS,
  required Future<void> Function(String, String) write,
  required Future<String> Function(String) read,
  required bool Function() isCurrent,
  required Duration timeout,
  int? experimentalAutosync,
  bool? isAndroidX64,
}) async {
  final x64Android =
      isAndroid && (isAndroidX64 ?? Abi.current() == Abi.androidX64);
  final watch = Stopwatch()..start();
  Duration remaining() {
    if (!isCurrent()) throw const SourceSuperseded();
    final value = timeout - watch.elapsed;
    if (value <= Duration.zero) {
      throw TimeoutException('Native playback configuration timed out.');
    }
    return value;
  }

  // Older SDKs, including PiliPlus's Windows build, use lavf already. Newer
  // libmpv builds enable curl, whose retry budget spans an unbounded response.
  // Use the same lavf reconnect path on builds that expose this capability.
  final capabilityTimeout = remaining();
  final transport = await read('curl-enabled').timeout(capabilityTimeout);
  remaining();
  final properties = {
    if (transport == 'yes' || transport == 'no') 'curl-enabled': 'no',
    // network-timeout bounds TCP waits, but not lavf's outer TLS EAGAIN loop.
    // SChannel can keep returning EAGAIN for an incomplete record after TCP
    // EOF. Bound that loop too, so lavf can reconnect from the received offset
    // instead of leaving an empty demuxer cache paused indefinitely.
    'stream-lavf-o': _lavfTimeout,
    // Android x86_64 uses ImageReader SurfaceProducer without hardware vsync
    // pacing; display-resample chases a synthetic clock and triggers avDesync
    // and frame drops. Keep audio sync like v1.2.4+5 on Android x86_64.
    'video-sync': x64Android ? 'audio' : 'display-resample',
    'autosync':
        '${experimentalAutosync ?? (isAndroid && !x64Android ? 30 : 0)}',
    if (isAndroid)
      'ao': resolveAndroidAudioDriverValue(
        defaultAndroidAudioOutput.driver,
        isAndroidX64: x64Android,
      ),
    // CoreAudio can reject 48 kHz planar float when setting the channel layout.
    // mpv applies this option only to decoded PCM, including fallback from JOC.
    if (isMacOS) 'audio-format': 'float',
    // The official SDK overrides these; PiliPlus leaves mpv's defaults intact.
    'hr-seek': 'default',
    'hr-seek-framedrop': 'yes',
    'cache-on-disk': 'no',
  };
  for (final entry in properties.entries) {
    final writeTimeout = remaining();
    await write(entry.key, entry.value).timeout(writeTimeout);
    final readTimeout = remaining();
    final applied = await read(entry.key).timeout(readTimeout);
    remaining();
    if (applied != entry.value) {
      throw StateError('The native backend rejected playback configuration.');
    }
  }
}

/// Fast gpu-next & software-decode mpv options for Android x86_64 vehicle builds
/// (e.g. E371) where heavy libplacebo scaling/dithering saturates CPU/GPU.
const androidX64FastRenderProperties = <String, String>{
  'scale': 'bilinear',
  'cscale': 'bilinear',
  'dscale': 'bilinear',
  'correct-downscaling': 'no',
  'sigmoid-upscaling': 'no',
  'dither-depth': 'no',
  'dither': 'no',
  'deband': 'no',
  'interpolation': 'no',
  'hdr-compute-peak': 'no',
  'allow-delayed-peak-detect': 'no',
  'fbo-format': 'rgba8',
  // Disable FFmpeg direct rendering into vo=gpu-next buffers. On AMD RADV
  // (e.g. E371), libplacebo allocates uncached Write-Combined GPU memory
  // without VK_MEMORY_PROPERTY_HOST_CACHED_BIT; FFmpeg motion compensation,
  // deblocking, and reference-frame reads from WC memory collapse ~10x.
  'vd-lavc-dr': 'no',
  // Use 6 of 8 threads on 4C/8T Zen 2 (E371) with standard compliant decoding
  // (default vd-lavc-fast=no), leaving headroom for Flutter and vehicle apps.
  'vd-lavc-threads': '6',
  'framedrop': 'decoder+vo',
};

Future<void> configureAndroidX64FastRender({
  required Future<void> Function(String, String) write,
  required bool Function() isCurrent,
  required Duration timeout,
}) async {
  final watch = Stopwatch()..start();
  for (final entry in androidX64FastRenderProperties.entries) {
    if (!isCurrent()) throw const SourceSuperseded();
    final remaining = timeout - watch.elapsed;
    if (remaining <= Duration.zero) {
      throw TimeoutException('Android x64 fast-render configuration timed out.');
    }
    await write(entry.key, entry.value).timeout(remaining);
  }
}
