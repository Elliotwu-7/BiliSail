import 'dart:async';
import 'dart:io';

import 'package:bili_player/bili_player.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'playback_session.dart';

final carMediaCoordinatorProvider = Provider<CarMediaCoordinator?>(
  (ref) => null,
);

/// Bridges the selected BiliSail [PlaybackSession] to E371 XSF/MediaControl
/// hosts via `dev.bilisail/car_media` (`xsf_payload.json` + FridaHub + explicit
/// `dev.bilisail.bilisail.car.CONTROL` commands).
///
/// Standard Android `MediaSession` and `MEDIA_BUTTON` events are owned by
/// upstream `audio_service` (`PlaybackSystemMediaController`). Both coordinators
/// observe and mutate the same [PlaybackSession] so XSF and OS media state stay
/// synchronized without duplicate MediaSessions.
final class CarMediaCoordinator {
  CarMediaCoordinator({
    MethodChannel? channel,
    bool? enabledOverride,
    Stopwatch? clock,
  }) : _channel = channel ?? _defaultChannel,
       _enabled = enabledOverride ?? Platform.isAndroid,
       _clock = clock ?? (Stopwatch()..start());

  static const _defaultChannel = MethodChannel('dev.bilisail/car_media');

  final MethodChannel _channel;
  final bool _enabled;
  final Stopwatch _clock;

  PlaybackSession? _session;
  VoidCallback? _next;
  bool _canNext = false;
  VoidCallback? _previous;
  bool _initialized = false;
  bool _closed = false;
  Future<void>? _initializing;
  List<String> _pending = const [];
  String? _lastPayloadVideoId;
  String? _lastPayloadCid;
  String? _lastPayloadTitle;
  String? _lastPayloadAuthor;
  String? _lastPayloadAlbum;
  String? _lastPayloadCover;
  int? _lastPayloadDurationMs;
  PlaybackPhase? _lastPayloadPhase;
  int _lastPayloadElapsedMs = -10000;
  int _lastPayloadPositionMs = 0;
  double _lastPayloadRate = 1.0;
  bool _lastPayloadPlaying = false;

  void _resetPublishCache() {
    _lastPayloadVideoId = null;
    _lastPayloadCid = null;
    _lastPayloadTitle = null;
    _lastPayloadAuthor = null;
    _lastPayloadAlbum = null;
    _lastPayloadCover = null;
    _lastPayloadDurationMs = null;
    _lastPayloadPhase = null;
    _lastPayloadElapsedMs = -10000;
    _lastPayloadPositionMs = 0;
    _lastPayloadRate = 1.0;
    _lastPayloadPlaying = false;
  }

  Future<void> initialize() => _initializing ??= _initialize();

  Future<void> _initialize() async {
    if (!_enabled || _closed) return;
    _channel.setMethodCallHandler(_onNativeCall);
    try {
      final pending = await _channel.invokeMethod<List<dynamic>>('initialize');
      _pending = [
        for (final value in pending ?? const <dynamic>[]) value.toString(),
      ];
    } on PlatformException {
      // A desktop build or an older Android host may not expose the channel.
      _pending = const [];
    } on MissingPluginException {
      _pending = const [];
    }
    _initialized = true;
    _drainPending();
  }

  void attach({
    required PlaybackSession session,
    required VoidCallback previous,
    required VoidCallback next,
    required bool canNext,
  }) {
    if (_closed || !_enabled) return;
    if (!identical(_session, session)) {
      _session?.removeListener(_onSessionChanged);
      _session?.snapshots.removeListener(_onSnapshot);
      _session = session;
      _session!.addListener(_onSessionChanged);
      _session!.snapshots.addListener(_onSnapshot);
      _resetPublishCache();
    }
    _next = next;
    _canNext = canNext;
    _previous = previous;
    _publishXsfPayload(session.snapshots.value, force: true);
    _drainPending();
  }

  void detach(PlaybackSession session) {
    if (!_enabled || !identical(_session, session)) return;
    session.removeListener(_onSessionChanged);
    session.snapshots.removeListener(_onSnapshot);
    _session = null;
    _next = null;
    _canNext = false;
    _previous = null;
    _resetPublishCache();
    unawaited(_channel.invokeMethod<void>('clear').catchError((_) {}));
  }

  Future<void> _onNativeCall(MethodCall call) async {
    if (call.method == 'pending') {
      final values = call.arguments is List ? call.arguments as List : const [];
      _pending = [for (final value in values) value.toString()];
      _drainPending();
      return;
    }
    if (call.method != 'command') return;
    final session = _session;
    if (session == null) return;
    final args = call.arguments is Map
        ? Map<Object?, Object?>.from(call.arguments as Map)
        : const <Object?, Object?>{};
    switch (args['command']) {
      case 'play':
        await session.play();
      case 'pause':
        await session.pause();
      case 'toggle':
        await session.togglePlaying();
      case 'next':
        if (_canNext) _next?.call();
      case 'prev':
        _previous?.call();
      case 'seekForward':
        await _seekBy(session, const Duration(seconds: 10));
      case 'seekBack':
        await _seekBy(session, const Duration(seconds: -10));
      case 'seekTo':
        final value = args['positionMs'];
        if (value is num) {
          await session.seek(Duration(milliseconds: value.toInt()));
        }
    }
    if (identical(_session, session)) {
      _publishXsfPayload(session.snapshots.value, force: true);
    }
  }

  Future<void> _seekBy(PlaybackSession session, Duration amount) async {
    if (session.isLive) return;
    final snapshot = session.snapshots.value;
    final duration = snapshot.duration;
    final raw = snapshot.position + amount;
    final target = raw < Duration.zero
        ? Duration.zero
        : duration > Duration.zero && raw > duration
        ? duration
        : raw;
    await session.seek(target);
  }

  void _onSessionChanged() {
    final snapshot = _session?.snapshots.value;
    if (snapshot == null) return;
    _publishXsfPayload(snapshot);
  }

  void _onSnapshot() {
    final snapshot = _session?.snapshots.value;
    if (snapshot == null) return;
    _publishXsfPayload(snapshot);
  }

  void _publishXsfPayload(PlaybackSnapshot snapshot, {bool force = false}) {
    final session = _session;
    if (session == null) return;
    final playing =
        snapshot.phase == PlaybackPhase.playing ||
        snapshot.phase == PlaybackPhase.buffering;
    final videoId = session.detail?.summary.id.value ?? session.title;
    final cid = session.part?.cid ?? '';
    final title = session.title;
    final artist = session.detail?.summary.author ?? '';
    final album = session.part?.title ?? 'BiliSail';
    final cover = session.detail?.summary.coverUrl ?? '';
    final positionMs = snapshot.position.inMilliseconds.clamp(0, 2147483647);
    final durationMs = snapshot.duration.inMilliseconds.clamp(0, 2147483647);
    final sameStatic =
        _lastPayloadVideoId == videoId &&
        _lastPayloadCid == cid &&
        _lastPayloadTitle == title &&
        _lastPayloadAuthor == artist &&
        _lastPayloadAlbum == album &&
        _lastPayloadCover == cover &&
        _lastPayloadDurationMs == durationMs &&
        _lastPayloadPlaying == playing &&
        _lastPayloadPhase == snapshot.phase &&
        _lastPayloadRate == snapshot.rate;
    final elapsedNow = _clock.elapsedMilliseconds;
    final elapsedMs = elapsedNow - _lastPayloadElapsedMs;
    final expectedPositionMs = _lastPayloadPlaying
        ? _lastPayloadPositionMs + (elapsedMs * _lastPayloadRate).round()
        : _lastPayloadPositionMs;
    final seeked = (positionMs - expectedPositionMs).abs() >= 1500;
    // XSF/MediaControl extrapolate progress from progressWallMs and treat a
    // playing payload as fresh for 30s. Keep steady-state heartbeats at 5s to
    // avoid spawning root mirror processes twice every second during playback.
    if (!force && sameStatic && !seeked && elapsedMs < 5000) {
      return;
    }
    _lastPayloadVideoId = videoId;
    _lastPayloadCid = cid;
    _lastPayloadTitle = title;
    _lastPayloadAuthor = artist;
    _lastPayloadAlbum = album;
    _lastPayloadCover = cover;
    _lastPayloadDurationMs = durationMs;
    _lastPayloadPhase = snapshot.phase;
    _lastPayloadElapsedMs = elapsedNow;
    _lastPayloadPositionMs = positionMs;
    _lastPayloadRate = snapshot.rate;
    _lastPayloadPlaying = playing;
    final wallNow = DateTime.now().millisecondsSinceEpoch;
    unawaited(
      _channel
          .invokeMethod<void>('setXsfPayload', {
            'appName': 'BiliSail',
            'mediaId': '$videoId:$cid',
            'title': title,
            'subtitle': artist,
            'artist': artist,
            'album': album,
            'coverUri': cover,
            'coverLocalUri': '',
            'progressMs': positionMs,
            'durationMs': durationMs,
            'sourceType': 6,
            'playing': playing,
            'progressWallMs': wallNow,
            'updatedAtMs': wallNow,
          })
          .catchError((_) {}),
    );
  }

  void _drainPending() {
    if (!_initialized || _session == null || _pending.isEmpty) return;
    final pending = _pending;
    _pending = const [];
    for (final command in pending) {
      unawaited(_onNativeCall(MethodCall('command', {'command': command})));
    }
  }

  Future<void> close() async {
    if (_closed) return;
    _closed = true;
    final session = _session;
    if (session != null) {
      session.removeListener(_onSessionChanged);
      session.snapshots.removeListener(_onSnapshot);
    }
    _session = null;
    _next = null;
    _previous = null;
    _pending = const [];
    if (_enabled) {
      await _channel.invokeMethod<void>('clear').catchError((_) {});
    }
    _channel.setMethodCallHandler(null);
  }
}
