import 'dart:async';

import 'package:bili_player/bili_player.dart';
import 'package:bilisail/domain/request_cancellation.dart';
import 'package:bilisail/domain/video.dart';
import 'package:bilisail/features/playback/application/car_media_coordinator.dart';
import 'package:bilisail/features/playback/application/playback_session.dart';
import 'package:bilisail/features/playback/domain/playback_repository.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

final class _FakeEngine extends Fake implements PlayerEngine {
  final _snapshots = StreamController<PlaybackSnapshot>.broadcast(sync: true);
  final _failures = StreamController<PlayerFailure>.broadcast(sync: true);
  PlaybackSnapshot _current = const PlaybackSnapshot(
    phase: PlaybackPhase.idle,
    generation: 0,
  );
  int plays = 0;
  int pauses = 0;
  final seeks = <Duration>[];

  @override
  PlayerCapabilities get capabilities => const PlayerCapabilities(
    externalAudio: true,
    externalAudioHeaders: true,
  );

  @override
  PlaybackSnapshot get currentSnapshot => _current;

  @override
  Stream<PlaybackSnapshot> get snapshots => _snapshots.stream;

  @override
  Stream<PlayerFailure> get failures => _failures.stream;

  void _emit(PlaybackSnapshot next) {
    _current = next;
    if (!_snapshots.isClosed) _snapshots.add(next);
  }

  @override
  Future<void> open(ResolvedMediaSource source, OpenOptions options) async {
    _emit(
      PlaybackSnapshot(
        phase: options.play ? PlaybackPhase.playing : PlaybackPhase.paused,
        generation: _current.generation + 1,
        position: options.startPosition,
        duration: const Duration(minutes: 3),
        rate: options.rate,
        volume: options.volume,
        desiredPlaying: options.play,
      ),
    );
  }

  @override
  Future<void> play() async {
    plays++;
    _emit(
      _current.copyWith(phase: PlaybackPhase.playing, desiredPlaying: true),
    );
  }

  @override
  Future<void> pause() async {
    pauses++;
    _emit(
      _current.copyWith(phase: PlaybackPhase.paused, desiredPlaying: false),
    );
  }

  @override
  Future<void> seek(Duration position) async {
    seeks.add(position);
    _emit(_current.copyWith(position: position));
  }

  @override
  Future<void> setRate(double rate) async {
    _emit(_current.copyWith(rate: rate));
  }

  @override
  Future<void> setVolume(double volume) async {
    _emit(_current.copyWith(volume: volume));
  }

  @override
  Future<void> stop() async {
    _emit(
      PlaybackSnapshot(
        phase: PlaybackPhase.idle,
        generation: _current.generation + 1,
      ),
    );
  }

  @override
  Future<void> dispose() async {
    await _snapshots.close();
    await _failures.close();
  }
}

final class _FakeRepo implements PlaybackRepository {
  @override
  Future<PlaybackMedia> resolve(
    VideoId videoId,
    String cid, {
    required int quality,
    VideoCodecPreference preferredCodec = VideoCodecPreference.h264,
    required RequestCancellation cancellation,
  }) async => PlaybackMedia(
    video: PlaybackTrack(
      urls: [Uri.parse('https://example.test/video.m4s')],
      codec: 'avc',
      bandwidth: 1000,
    ),
    audio: PlaybackTrack(
      urls: [Uri.parse('https://example.test/audio.m4s')],
      codec: 'aac',
      bandwidth: 128,
    ),
    quality: 80,
    qualities: const [80],
    duration: const Duration(minutes: 3),
    headers: const {},
  );

  @override
  Future<List<TimedComment>> comments(
    String cid,
    int segment, {
    required RequestCancellation cancellation,
  }) async => const [];

  @override
  Future<List<SubtitleTrack>> subtitles(
    VideoId video,
    String cid, {
    required RequestCancellation cancellation,
  }) async => const [];

  @override
  Future<List<SubtitleCue>> subtitleCues(
    SubtitleTrack track, {
    required RequestCancellation cancellation,
  }) async => const [];
}

final class _FakeProgress implements PlaybackProgressStore {
  @override
  Future<Duration?> read(String scope, VideoId id, String cid) async => null;

  @override
  Future<void> write(
    String scope,
    VideoSummary video,
    VideoPart part,
    Duration position,
    Duration duration, {
    String? episodeId,
  }) async {}
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test(
    'publishes XSF payload without duplicate MediaSession calls and handles car commands',
    () async {
      const channel = MethodChannel('dev.bilisail/car_media');
      final calls = <MethodCall>[];
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            calls.add(call);
            if (call.method == 'initialize') return <String>['pause'];
            return null;
          });
      addTearDown(
        () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(channel, null),
      );

      final engine = _FakeEngine();
      final session = PlaybackSession(
        engine: engine,
        repository: _FakeRepo(),
        progress: _FakeProgress(),
        accountScope: () => 'guest',
      );
      final coordinator = CarMediaCoordinator(
        channel: channel,
        enabledOverride: true,
      );
      addTearDown(() async {
        await coordinator.close();
        await session.close();
      });

      await coordinator.initialize();
      const detail = VideoDetail(
        summary: VideoSummary(
          id: VideoId('BV1xx411c7mD'),
          title: '车机测试视频',
          coverUrl: 'https://i0.hdslb.com/bfs/archive/test.jpg',
          author: '测试UP',
          duration: Duration(minutes: 3),
        ),
        description: '',
        parts: [
          VideoPart(
            cid: '1001',
            page: 1,
            title: 'P1',
            duration: Duration(minutes: 3),
          ),
        ],
      );
      await session.open(detail, detail.parts.first);

      var prevCalls = 0;
      var nextCalls = 0;
      coordinator.attach(
        session: session,
        previous: () => prevCalls++,
        next: () => nextCalls++,
        canNext: true,
      );
      await Future<void>.delayed(Duration.zero);

      // Pending 'pause' from initialize was drained on attach.
      expect(engine.pauses, 1);
      expect(
        calls.where(
          (c) => c.method == 'setMetadata' || c.method == 'setPlaybackState',
        ),
        isEmpty,
      );
      final payloads = calls.where((c) => c.method == 'setXsfPayload').toList();
      expect(payloads, isNotEmpty);
      final lastPayload = Map<Object?, Object?>.from(
        payloads.last.arguments as Map,
      );
      expect(lastPayload['title'], '车机测试视频');
      expect(lastPayload['artist'], '测试UP');
      expect(lastPayload['mediaId'], 'BV1xx411c7mD:1001');

      // Simulate incoming car.CONTROL commands delivered via CarMediaBridge.
      final codec = channel.codec;
      Future<void> invokeFromNative(String method, Object? args) async {
        await TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .handlePlatformMessage(
              channel.name,
              codec.encodeMethodCall(MethodCall(method, args)),
              (_) {},
            );
      }

      await invokeFromNative('pending', <String>[
        'play',
        'next',
        'prev',
        'seekForward',
      ]);
      await Future<void>.delayed(Duration.zero);
      expect(engine.plays, greaterThanOrEqualTo(1));
      expect(nextCalls, 1);
      expect(prevCalls, 1);
      expect(engine.seeks, contains(const Duration(seconds: 10)));

      coordinator.detach(session);
      expect(calls.any((c) => c.method == 'clear'), isTrue);
    },
  );
}
