import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';

import '../test/support/primary_switch_app.dart';

void main() {
  final binding = IntegrationTestWidgetsFlutterBinding.ensureInitialized();
  testWidgets('profile wide Android navigation and scrolling', (tester) async {
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder);
    canvas.drawRect(
      const Rect.fromLTWH(0, 0, 480, 270),
      Paint()
        ..shader = ui.Gradient.linear(Offset.zero, const Offset(480, 270), [
          Colors.blue,
          Colors.amber,
        ]),
    );
    final picture = recorder.endRecording();
    final image = await picture.toImage(480, 270);
    final data = await image.toByteData(format: ui.ImageByteFormat.png);
    expect(data, isNotNull);
    final fixture = PrimarySwitchFixture(data!.buffer.asUint8List());
    image.dispose();
    picture.dispose();
    final timings = <ui.FrameTiming>[];
    final samples = <Map<String, Object>>[];
    void collect(List<ui.FrameTiming> frames) => timings.addAll(frames);
    Future<void> settle() =>
        tester.pumpAndSettle(const Duration(milliseconds: 16));
    Future<void> navigate(String name) async {
      await tester.tap(find.byKey(ValueKey('workspace-nav-$name')));
      await settle();
    }

    Future<void> measure(String name, Future<void> Function() action) async {
      await tester.runAsync(
        () => Future<void>.delayed(const Duration(milliseconds: 250)),
      );
      timings.clear();
      await action();
      await tester.runAsync(
        () => Future<void>.delayed(const Duration(milliseconds: 250)),
      );
      samples.add({
        'target': name,
        'uiUs': timings
            .map((frame) => frame.buildDuration.inMicroseconds)
            .toList(),
        'rasterUs': timings
            .map((frame) => frame.rasterDuration.inMicroseconds)
            .toList(),
        'totalUs': timings
            .map((frame) => frame.totalSpan.inMicroseconds)
            .toList(),
      });
    }

    try {
      await tester.pumpWidget(fixture.app);
      await settle();
      for (final name in ['dynamic', 'mine', 'settings', 'home']) {
        await navigate(name);
      }
      final reads = Map.of(fixture.home.reads);
      final feedReads = fixture.feed.reads;
      binding.addTimingsCallback(collect);
      for (var round = 0; round < 5; round++) {
        for (final name in ['dynamic', 'mine', 'settings', 'home']) {
          await measure('navigate-$name', () => navigate(name));
        }
        final body = tester.getRect(
          find.byKey(const ValueKey('workspace-body')),
        );
        for (final direction in [-1.0, 1.0]) {
          await measure('scroll-${direction < 0 ? 'down' : 'up'}', () async {
            await tester.timedDragFrom(
              body.center,
              Offset(0, direction * body.height * 0.3),
              const Duration(milliseconds: 600),
            );
            await settle();
          });
        }
      }
      binding.reportData = {
        'widePerformance': {
          'label': const String.fromEnvironment(
            'SWITCH_LABEL',
            defaultValue: 'current',
          ),
          'samples': samples,
          'refreshRate':
              ui.PlatformDispatcher.instance.views.first.display.refreshRate,
          'width':
              tester.view.physicalSize.width / tester.view.devicePixelRatio,
          'feedReads': fixture.feed.reads,
          'homeReads': fixture.home.reads,
        },
      };
      expect(fixture.home.reads, reads);
      expect(fixture.feed.reads, feedReads);
      expect(
        samples.every((sample) => (sample['uiUs']! as List).isNotEmpty),
        isTrue,
      );
      expect(tester.takeException(), isNull);
    } finally {
      binding.removeTimingsCallback(collect);
      await tester.pumpWidget(const SizedBox());
      await settle();
      await fixture.dispose();
    }
  });
}
