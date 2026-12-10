import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:bombadil_flutter/src/flutter/actions.dart';
import 'package:bombadil_flutter/src/flutter/app_driver.dart';
import 'package:bombadil_flutter/src/flutter/binding.dart';
import 'package:bombadil_flutter/src/flutter/platform.dart';
import 'package:bombadil_flutter/src/flutter/png.dart';
import 'package:bombadil_flutter/src/flutter/semantics.dart';
import 'package:bombadil_flutter/src/flutter/settle.dart';
import 'package:flutter/material.dart';
import 'package:flutter/semantics.dart';
import 'package:flutter_test/flutter_test.dart';

/// The test app's view, as the driver sees it.
SemanticsSnapshot capture(WidgetTester tester) {
  final view = tester.view;
  return SemanticsSnapshot.capture(
    tester.binding.renderViews.first.owner!.semanticsOwner!.rootSemanticsNode,
    screen: view.physicalSize / view.devicePixelRatio,
    devicePixelRatio: view.devicePixelRatio,
  );
}

List<Map<String, Object?>> flatten(Map<String, Object?> node) => [
  node,
  for (final child in node['children']! as List)
    ...flatten(child as Map<String, Object?>),
];

Map<String, Object?> labelled(SemanticsSnapshot snapshot, String label) =>
    flatten(snapshot.tree!).singleWhere((n) => n['label'] == label);

/// An [ActionTarget] on a widget test.
class TesterTarget implements ActionTarget {
  TesterTarget(this.tester) : snapshot = capture(tester);

  final WidgetTester tester;
  var backs = 0;

  @override
  SemanticsSnapshot snapshot;

  @override
  SemanticsSnapshot refresh() => snapshot = capture(tester);

  @override
  ui.Size get screen => tester.view.physicalSize / tester.view.devicePixelRatio;

  @override
  Future<void> tapAt(Offset position) => tester.tapAt(position);

  @override
  Future<void> back() async {
    backs++;
    await tester.binding.handlePopRoute();
  }

  @override
  Future<void> settle() => tester.pumpAndSettle();
}

class Counter extends StatefulWidget {
  const Counter({super.key, this.extra = false});

  /// Adds an anonymous, tappable node before the others.
  final bool extra;

  @override
  State<Counter> createState() => _CounterState();
}

class _CounterState extends State<Counter> {
  var count = 0;
  var text = '';
  var slider = 0.5;

  @override
  Widget build(BuildContext context) => MaterialApp(
    home: Scaffold(
      body: ListView(
        children: [
          if (widget.extra)
            IconButton(onPressed: () {}, icon: const Icon(Icons.add)),
          Text('Count $count'),
          ElevatedButton(
            onPressed: () => setState(() => count++),
            child: const Text('Increment'),
          ),
          // Labelled, but without a tap action: only a pointer tap works.
          Semantics(
            label: 'Add ten',
            child: Listener(
              behavior: HitTestBehavior.opaque,
              onPointerUp: (_) => setState(() => count += 10),
              child: const SizedBox(width: 100, height: 40),
            ),
          ),
          TextField(
            decoration: const InputDecoration(labelText: 'Name'),
            onChanged: (value) => setState(() => text = value),
          ),
          Text('Hello $text'),
          Slider(
            value: slider,
            onChanged: (value) => setState(() => slider = value),
          ),
          for (final row in ['One', 'Two'])
            ListTile(
              title: Text(row),
              onTap: () {},
              trailing: IconButton(
                tooltip: 'Delete',
                onPressed: () {},
                icon: const Icon(Icons.delete),
              ),
            ),
        ],
      ),
    ),
  );
}

/// Supplies real widget semantics with controlled activity for driver tests.
class DriverBinding extends Fake implements BombadilBinding {
  DriverBinding(this.tester);

  final WidgetTester tester;

  @override
  final clock = FrameClock();
  @override
  final monitor = AppMonitor();
  @override
  final platform = PlatformState();
  @override
  Zone get driverZone => Zone.current;
  @override
  Zone get appZone => Zone.current;
  @override
  String? busy;
  @override
  get renderViews => tester.binding.renderViews;
  @override
  get platformDispatcher => tester.binding.platformDispatcher;
  @override
  Future<void> back() async {}
  @override
  void flushSemantics() {}
}

void main() {
  test(
    'screenshot PNG preserves pixels, alpha, dimensions and color space',
    () async {
      final pixels = Uint8List(7 * 2 * 4);
      const alphas = [0, 1, 64, 127, 128, 254, 255];
      for (var y = 0; y < 2; y++) {
        for (var x = 0; x < 7; x++) {
          final alpha = alphas[x];
          final offset = (y * 7 + x) * 4;
          pixels.setRange(offset, offset + 4, [
            alpha * (y == 0 ? 17 : 211) ~/ 255,
            alpha * 133 ~/ 255,
            alpha * (y == 0 ? 241 : 43) ~/ 255,
            alpha,
          ]);
        }
      }
      final precise = Float32List(7 * 2 * 4);
      for (var i = 0; i < precise.length; i += 4) {
        precise.setRange(i, i + 4, [0.12345, 0.56789, 0.87654, 0.625]);
      }
      final opaque = Uint8List(64 * 64 * 4);
      for (var i = 0; i < opaque.length; i += 4) {
        final px = i >> 2;
        opaque[i] = (px * 37) & 0xff;
        opaque[i + 1] = (px * 73 + 19) & 0xff;
        opaque[i + 2] = (px * 131 + 5) & 0xff;
        opaque[i + 3] = 255;
      }
      for (final (bytes, width, height, format, knownRgba8) in [
        (pixels, 7, 2, ui.PixelFormat.rgba8888, false),
        (opaque, 64, 64, ui.PixelFormat.rgba8888, true),
        (precise.buffer.asUint8List(), 7, 2, ui.PixelFormat.rgbaFloat32, false),
      ]) {
        final ready = Completer<ui.Image>();
        ui.decodeImageFromPixels(bytes, width, height, format, ready.complete);
        final image = await ready.future;
        try {
          final native = (await image.toByteData(
            format: ui.ImageByteFormat.png,
          ))!;
          final png = await encodePng(image, knownRgba8: knownRgba8);
          Future<Uint8List> decode(Uint8List bytes) async {
            final codec = await ui.instantiateImageCodec(bytes);
            final decoded = (await codec.getNextFrame()).image;
            try {
              expect([decoded.width, decoded.height], [width, height]);
              expect(decoded.colorSpace, image.colorSpace);
              final data = (await decoded.toByteData(
                format: ui.ImageByteFormat.rawExtendedRgba128,
              ))!;
              return data.buffer.asUint8List(
                data.offsetInBytes,
                data.lengthInBytes,
              );
            } finally {
              decoded.dispose();
              codec.dispose();
            }
          }

          expect(
            await decode(png),
            await decode(
              native.buffer.asUint8List(
                native.offsetInBytes,
                native.lengthInBytes,
              ),
            ),
          );
        } finally {
          image.dispose();
        }
      }
    },
  );

  testWidgets('app driver reports settling, capture time and real rejection', (
    tester,
  ) async {
    final handle = tester.ensureSemantics();
    await tester.pumpWidget(const Counter());
    final binding = DriverBinding(tester);
    final driver = FlutterAppDriver(
      binding,
      name: 'test',
      settleCap: Duration.zero,
      startupCap: Duration.zero,
    );
    await tester.runAsync(() async {
      final before = DateTime.now().microsecondsSinceEpoch;
      final initial = await driver.start();
      expect(initial.settled, isTrue);
      expect(initial.notApplied, isNull);
      expect(
        initial.timestampUs,
        inInclusiveRange(before, DateTime.now().microsecondsSinceEpoch),
      );

      binding.busy = 'frame';
      final unsettledInitial = await driver.start();
      expect(unsettledInitial.settled, isFalse);
      expect(unsettledInitial.notApplied, isNull);
      final rejected = await driver.apply({
        'Tap': {'node': 'missing'},
      });
      final envelope = jsonDecode(rejected.encode()) as Map;
      expect(envelope['settled'], isFalse);
      expect(envelope['not_applied'], 'no node missing');
      expect(
        envelope['timestamp_us'],
        greaterThanOrEqualTo(initial.timestampUs!),
      );
      expect(envelope['state']['lastAction']['error'], 'no node missing');
      expect(envelope['state']['tree'], isNotNull);

      binding.busy = null;
      final applied = jsonDecode((await driver.apply('Back')).encode()) as Map;
      expect(applied['settled'], isTrue);
      expect(applied.containsKey('not_applied'), isFalse);
      expect(applied['state']['lastAction']['ok'], isTrue);
      final rawPng = (await driver.screenshotPng())!;
      final png = Uint8List.fromList(rawPng);
      final codec = await ui.instantiateImageCodec(png);
      final screenshot = (await codec.getNextFrame()).image;
      expect(screenshot.width, tester.view.physicalSize.width);
      expect(screenshot.height, tester.view.physicalSize.height);
      screenshot.dispose();
      codec.dispose();

      // Zero frames rendered during a rejected action reuses the cached PNG.
      await driver.apply({
        'Tap': {'node': 'missing'},
      });
      expect(await driver.screenshotPng(), same(rawPng));

      // Opting out of screenshots skips capture.
      final headless = FlutterAppDriver(
        binding,
        name: 'no-ss',
        settleCap: Duration.zero,
        startupCap: Duration.zero,
        screenshots: false,
      );
      expect(await headless.screenshotPng(), isNull);
    });
    handle.dispose();
  });

  group('semantics', () {
    testWidgets('reports labels, flags, actions and logical rects', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(1200, 900);
      tester.view.devicePixelRatio = 1.5;
      addTearDown(tester.view.reset);
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(const Counter());

      final snapshot = capture(tester);
      final button = labelled(snapshot, 'Increment');
      expect(button['flags'], containsAll(['button', 'enabled', 'focusable']));
      expect(button['actions'], containsAll(['tap', 'focus']));
      expect(button['visible'], isTrue);
      final rect = tester.getRect(find.byType(ElevatedButton));
      expect(button['rect'], [
        rect.left.roundToDouble(),
        rect.top.roundToDouble(),
        rect.width.roundToDouble(),
        rect.height.roundToDouble(),
      ]);
      expect(snapshot.tree!['rect'], [0, 0, 800, 600]);
      expect(labelled(snapshot, 'Count 0').containsKey('hint'), isFalse);
      final field = flatten(
        snapshot.tree!,
      ).singleWhere((n) => (n['flags']! as List).contains('textField'));
      expect(field['label'], 'Name');
      final slider = flatten(
        snapshot.tree!,
      ).singleWhere((n) => (n['flags']! as List).contains('slider'));
      expect(slider['value'], '50%');
      expect(slider['actions'], containsAll(['increase', 'decrease']));
      final list = flatten(
        snapshot.tree!,
      ).firstWhere((n) => n.containsKey('scroll'));
      expect(list['scroll'], containsPair('position', 0));
      handle.dispose();
    });

    testWidgets('marks nodes off screen as not visible', (tester) async {
      tester.view.physicalSize = const Size(800, 150);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(const Counter());
      final snapshot = capture(tester);
      expect(labelled(snapshot, 'Count 0')['visible'], isTrue);
      // ListView keeps a cache extent of nodes beyond the screen.
      final offscreen = flatten(
        snapshot.tree!,
      ).where((n) => n['visible'] == false && n.containsKey('label'));
      expect(offscreen, isNotEmpty);
      handle.dispose();
    });

    testWidgets('derives ids from what nodes are, not from build order', (
      tester,
    ) async {
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(const Counter());
      final before = capture(tester);
      await tester.pumpWidget(const Counter(key: ValueKey(2), extra: true));
      final after = capture(tester);

      for (final label in ['Increment', 'Count 0', 'Add ten']) {
        expect(labelled(after, label)['id'], labelled(before, label)['id']);
      }
      // Flutter's ids changed: the tree was rebuilt.
      expect(
        labelled(after, 'Increment')['flutterId'],
        isNot(labelled(before, 'Increment')['flutterId']),
      );
      // The identical delete buttons differ by the row they are in.
      final deletes = flatten(
        after.tree!,
      ).where((n) => n['tooltip'] == 'Delete').map((n) => n['id']).toList();
      expect(deletes, hasLength(2));
      expect(deletes.toSet(), hasLength(2));
      expect(deletes.every((id) => !(id! as String).contains('-')), isTrue);
      handle.dispose();
    });

    test('hashes with FNV-1a', () {
      expect(fnv1a(''), '811c9dc5');
      expect(fnv1a('a'), 'e40c292c');
    });

    test('names actions and flags', () {
      expect(
        actionNames(
          SemanticsAction.tap.index | SemanticsAction.scrollDown.index,
        ),
        ['tap', 'scrollDown'],
      );
    });
  });

  group('actions', () {
    test('parses the action shapes', () {
      expect(DriverAction.parse('Back'), isA<Back>());
      expect(
        DriverAction.parse({
          'Tap': {'node': 'a1'},
        }),
        isA<NodeAction>()
            .having((a) => a.node, 'node', 'a1')
            .having((a) => a.action, 'action', SemanticsAction.tap),
      );
      expect(
        DriverAction.parse({
          'ScrollDown': {'node': 'a1'},
        }),
        isA<NodeAction>().having(
          (a) => a.action,
          'action',
          SemanticsAction.scrollDown,
        ),
      );
      expect(
        DriverAction.parse({
          'SetText': {'node': 'a1', 'text': 'hi'},
        }),
        isA<SetText>().having((a) => a.text, 'text', 'hi'),
      );
      expect(
        DriverAction.parse({
          'PointerTap': {'x': 1, 'y': 2.5},
        }),
        isA<PointerTap>().having(
          (a) => a.position,
          'position',
          const Offset(1, 2.5),
        ),
      );
      for (final bad in [
        'Forward',
        {'Tap': {}},
        {
          'Tap': {'node': 3},
        },
        {
          'Fly': {'node': 'a1'},
        },
        {
          'Tap': {'node': 'a'},
          'Back': {},
        },
      ]) {
        expect(() => DriverAction.parse(bad), throwsFormatException);
      }
    });

    testWidgets('taps, sets text and adjusts through semantics', (
      tester,
    ) async {
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(const Counter());
      final target = TesterTarget(tester);
      String id(String label) =>
          labelled(target.snapshot, label)['id']! as String;

      await perform(NodeAction(id('Increment'), SemanticsAction.tap), target);
      await tester.pumpAndSettle();
      expect(find.text('Count 1'), findsOneWidget);

      // No tap action: a pointer tap at the node's centre.
      target.refresh();
      final addTen = labelled(target.snapshot, 'Add ten');
      expect(addTen['actions'], isNot(contains('tap')));
      await perform(
        NodeAction(addTen['id']! as String, SemanticsAction.tap),
        target,
      );
      await tester.pumpAndSettle();
      expect(find.text('Count 11'), findsOneWidget);

      target.refresh();
      final field =
          flatten(
                target.snapshot.tree!,
              ).singleWhere((n) => n['label'] == 'Name')['id']!
              as String;
      await perform(SetText(field, 'Bombadil'), target);
      await tester.pumpAndSettle();
      expect(find.text('Hello Bombadil'), findsOneWidget);

      target.refresh();
      final slider =
          flatten(target.snapshot.tree!).singleWhere(
                (n) => (n['flags']! as List).contains('slider'),
              )['id']!
              as String;
      await perform(NodeAction(slider, SemanticsAction.increase), target);
      await tester.pumpAndSettle();
      expect(
        tester.widget<Slider>(find.byType(Slider)).value,
        greaterThan(0.5),
      );
      handle.dispose();
    });

    testWidgets('reports actions that do not apply', (tester) async {
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(const Counter());
      final target = TesterTarget(tester);
      final count = labelled(target.snapshot, 'Count 0')['id']! as String;
      Future<String?> failure(DriverAction action) async {
        try {
          await perform(action, target);
        } on ActionError catch (e) {
          return e.message;
        }
        return null;
      }

      expect(
        await failure(const NodeAction('nope', SemanticsAction.tap)),
        'no node nope',
      );
      expect(
        await failure(NodeAction(count, SemanticsAction.scrollDown)),
        contains('scrollDown'),
      );
      expect(await failure(SetText(count, 'x')), contains('text'));
      handle.dispose();
    });

    testWidgets('goes back through the navigator', (tester) async {
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(
        MaterialApp(
          home: Builder(
            builder: (context) => TextButton(
              onPressed: () => Navigator.of(
                context,
              ).push(MaterialPageRoute(builder: (_) => const Text('Second'))),
              child: const Text('Open'),
            ),
          ),
        ),
      );
      final target = TesterTarget(tester);
      await perform(
        NodeAction(
          labelled(target.snapshot, 'Open')['id']! as String,
          SemanticsAction.tap,
        ),
        target,
      );
      await tester.pumpAndSettle();
      expect(find.text('Second'), findsOneWidget);
      await perform(const Back(), target);
      await tester.pumpAndSettle();
      expect(find.text('Second'), findsNothing);
      expect(target.backs, 1);
      handle.dispose();
    });
  });

  group('settle', () {
    test('returns once the app is idle, following its signals', () async {
      final app = FakeActivity()..busy = 'frame';
      var done = false;
      final settled = settle(
        app,
        cap: const Duration(seconds: 5),
      ).then((s) => done = s);
      await pumpEventQueue();
      expect(done, isFalse);
      app.busy = 'timer';
      app.change();
      await pumpEventQueue();
      expect(done, isFalse);
      expect(app.waits, ['frame', 'timer']);
      app.busy = null;
      app.change();
      expect(await settled, isTrue);
    });

    test('drains queued work before deciding the app is idle', () async {
      final app = FakeActivity()..busy = 'frame';
      // Work already queued when settling starts.
      Timer.run(() => app.busy = null);
      expect(await settle(app, cap: const Duration(seconds: 5)), isTrue);
      expect(app.waits, isEmpty);

      // A change can look idle before an already-queued task starts more work.
      app.busy = 'frame';
      var finished = false;
      final settled = settle(app, cap: const Duration(seconds: 5));
      await pumpEventQueue();
      app.busy = null;
      app.change();
      Timer.run(() {
        app.busy = 'timer';
        Timer.run(() {
          finished = true;
          app.busy = null;
          app.change();
        });
      });
      expect(await settled, isTrue);
      expect(finished, isTrue);
    });

    test('gives up after the cap, for apps that never go idle', () async {
      final app = FakeActivity()..busy = 'frame';
      final watch = Stopwatch()..start();
      expect(await settle(app, cap: const Duration(milliseconds: 50)), isFalse);
      expect(
        watch.elapsed,
        greaterThanOrEqualTo(const Duration(milliseconds: 50)),
      );
    });
  });
}

class FakeActivity implements Activity {
  @override
  String? busy;

  final waits = <String>[];
  var _changed = Completer<void>();

  @override
  Future<void> get changed {
    waits.add(busy!);
    return _changed.future;
  }

  void change() {
    _changed.complete();
    _changed = Completer<void>();
  }
}
