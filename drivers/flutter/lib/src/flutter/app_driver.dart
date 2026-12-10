import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/semantics.dart';

import '../driver.dart';
import '../protocol.dart';
import 'actions.dart';
import 'binding.dart';
import 'png.dart';
import 'semantics.dart';
import 'settle.dart' as quiescence;

/// The driver for the app that [binding] runs: states are its semantics
/// tree, actions are semantics actions on its nodes.
class FlutterAppDriver implements BombadilDriver, ActionTarget {
  FlutterAppDriver(
    this.binding, {
    required this.name,
    this.settleCap = const Duration(seconds: 5),
    this.startupCap = const Duration(seconds: 45),
    this.timing = false,
    this.screenshots = true,
  });

  final BombadilBinding binding;

  @override
  final String name;

  /// How long to wait for the app to settle after an action before
  /// reporting a state with `settled: false`.
  final Duration settleCap;

  /// How long to wait for the app's first semantics tree.
  final Duration startupCap;

  /// Whether to log where each step's time goes to stderr.
  final bool timing;

  /// Whether to capture a PNG screenshot for each state.
  final bool screenshots;

  bool? _sceneIsRgba8;
  List<int>? _lastScreenshot;
  bool _reuseScreenshot = false;

  @override
  SemanticsSnapshot snapshot = SemanticsSnapshot.empty();

  ui.FlutterView get _view => binding.platformDispatcher.implicitView!;

  @override
  ui.Size get screen => _view.physicalSize / _view.devicePixelRatio;

  SemanticsNode? get _root {
    for (final view in binding.renderViews) {
      if (view.flutterView.viewId == _view.viewId) {
        return view.owner?.semanticsOwner?.rootSemanticsNode;
      }
    }
    return null;
  }

  @override
  SemanticsSnapshot refresh() {
    binding.flushSemantics();
    return snapshot = SemanticsSnapshot.capture(
      _root,
      screen: screen,
      devicePixelRatio: _view.devicePixelRatio,
    );
  }

  /// Wall time spent waiting this step, by what the app was busy with.
  final _waits = <String, Duration>{};
  final _waitClock = Stopwatch()..start();

  Future<bool> _settle(Duration cap) async {
    String? reason;
    var since = _waitClock.elapsed;
    void account(String? next) {
      final now = _waitClock.elapsed;
      if (reason case final r?) {
        _waits[r] = (_waits[r] ?? Duration.zero) + (now - since);
      }
      reason = next;
      since = now;
    }

    final settled = await quiescence.settle(
      binding,
      cap: cap,
      yieldToEventLoop: () => binding.driverZone.run(() => Future<void>(() {})),
      onWait: timing ? account : null,
    );
    account(null);
    return settled;
  }

  @override
  Future<void> settle() => _settle(settleCap);

  @override
  Future<void> tapAt(Offset position) => binding.tapAt(position);

  @override
  Future<void> back() => binding.back();

  @override
  Future<List<int>?> screenshotPng() async {
    if (!screenshots) return null;
    if (_reuseScreenshot) {
      _reuseScreenshot = false;
      if (_lastScreenshot case final cached?) return cached;
    }
    final view = binding.renderViews.firstWhere(
      (view) => view.flutterView.viewId == _view.viewId,
    );
    // ignore: invalid_use_of_protected_member
    final scene = view.layer!.buildScene(ui.SceneBuilder());
    try {
      final image = await scene.toImage(
        _view.physicalSize.width.ceil(),
        _view.physicalSize.height.ceil(),
      );
      try {
        final knownRgba8 = _sceneIsRgba8 ??= await isSrgbRgba8(image);
        final png = await encodePng(image, knownRgba8: knownRgba8);
        _lastScreenshot = png;
        return png;
      } finally {
        image.dispose();
      }
    } finally {
      scene.dispose();
    }
  }

  @override
  Future<State> start() async {
    _lastScreenshot = null;
    _reuseScreenshot = false;
    binding.clock.startStep();
    final elapsed = Stopwatch()..start();
    while (true) {
      final settled = await _settle(startupCap - elapsed.elapsed);
      binding.flushSemantics();
      if (_root != null) {
        final state = _state(settled, null);
        return State(
          state,
          settled: settled,
          timestampUs: DateTime.now().microsecondsSinceEpoch,
        );
      }
      final left = startupCap - elapsed.elapsed;
      if (left <= Duration.zero) {
        throw StateError(
          'the app reported no semantics tree within '
          '${startupCap.inSeconds}s of starting',
        );
      }
      // Idle without a tree: the app waits for something before it shows
      // anything.
      await binding.changed.timeout(left, onTimeout: () {});
    }
  }

  @override
  Future<State> apply(Object? json) async {
    final action = DriverAction.parse(json);
    final step = Stopwatch()..start();
    binding.clock.startStep();
    _waits.clear();
    String? error;
    try {
      await binding.appZone.run(() => perform(action, this));
    } on ActionError catch (e) {
      error = e.message;
    } on Object catch (e, stack) {
      // The app threw while handling the action: an app error, which the
      // state reports.
      binding.monitor.reportError('Unhandled exception: $e');
      stderr.writeln('Unhandled exception: $e\n$stack');
    }
    final dispatched = step.elapsed;
    final settled = await _settle(settleCap);
    final settledAt = step.elapsed;
    final frames = binding.clock.frames;
    _reuseScreenshot = frames == 0 && _lastScreenshot != null;
    final state = _state(settled, {
      'action': json,
      'ok': error == null,
      'error': ?error,
    });
    final timestampUs = DateTime.now().microsecondsSinceEpoch;
    final captured = step.elapsed;
    final encoded = EncodedJson(jsonEncode(state));
    if (timing) {
      final end = step.elapsed;
      String ms(Duration d) => (d.inMicroseconds / 1000).toStringAsFixed(1);
      stderr.writeln(
        'bombadil_flutter timing: action=${ms(dispatched)}ms '
        'settle=${ms(settledAt - dispatched)}ms frames=$frames '
        'capture=${ms(captured - settledAt)}ms '
        'encode=${ms(end - captured)}ms total=${ms(end)}ms '
        'waits=${_waits.entries.map((e) => '${e.key}:${ms(e.value)}').join(',')} '
        'bytes=${encoded.json.length} settled=$settled',
      );
    }
    return State(
      encoded,
      settled: settled,
      notApplied: error,
      timestampUs: timestampUs,
    );
  }

  Map<String, Object?> _state(bool settled, Map<String, Object?>? lastAction) {
    final tree = refresh().tree;
    final platform = binding.platform;
    final exitRequested = platform.exitRequested;
    platform.exitRequested = false;
    return {
      'route': platform.route,
      'size': [screen.width, screen.height],
      'tree': tree,
      'errors': binding.monitor.takeErrors(),
      'exitRequested': exitRequested,
      'settled': settled,
      'lastAction': ?lastAction,
    };
  }

  @override
  Future<void> stop() async {}
}
