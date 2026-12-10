import 'dart:async';

/// What the driver can see of the app's pending work.
abstract interface class Activity {
  /// Why the app isn't idle (such as `frame`), or null if it is.
  String? get busy;

  /// Completes when something that [busy] depends on changes: a frame is
  /// requested or ends, the platform answers a message, a queued timer
  /// runs.
  Future<void> get changed;
}

/// Waits until [app] is idle, and returns true; or until [cap] has passed,
/// and returns false.
///
/// Yields to the event loop initially and before confirming idle, so that
/// queued tasks and their microtasks run before settling succeeds. While
/// [app] stays busy, waiting for [Activity.changed] already yields: no
/// extra event-loop turn is needed between its signals. [cap] is only a
/// fallback for apps that never go idle, like one showing a spinner.
///
/// [yieldToEventLoop] defaults to a zero-delay timer. [onWait] hears why
/// each wait happens, for timing logs.
Future<bool> settle(
  Activity app, {
  required Duration cap,
  Future<void> Function()? yieldToEventLoop,
  void Function(String reason)? onWait,
}) async {
  final elapsed = Stopwatch()..start();
  final yield_ = yieldToEventLoop ?? () => Future<void>(() {});
  await yield_();
  Timer? timer;
  Completer<void>? waiter;
  try {
    while (true) {
      final busy = app.busy;
      if (busy == null) return true;
      onWait?.call(busy);
      if (timer == null) {
        final left = cap - elapsed.elapsed;
        if (left <= Duration.zero) return false;
        timer = Timer(left, () {
          timer = null;
          final pending = waiter;
          waiter = null;
          pending?.complete();
        });
      }
      final step = Completer<void>();
      waiter = step;
      app.changed.then((_) {
        if (identical(waiter, step)) {
          waiter = null;
          step.complete();
        }
      });
      await step.future;
      if (app.busy == null) await yield_();
    }
  } finally {
    waiter = null;
    timer?.cancel();
  }
}
