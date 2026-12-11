#if os(macOS)
import ApplicationServices
import Foundation

/// Event-driven Accessibility notification observer for macOS settling.
///
/// Subscribes to AX mutation notifications on a dedicated CFRunLoop thread so
/// `MacAppDriver` can avoid redundant full-tree Mach IPC reads while the app is
/// actively animating or mutating its UI.
///
/// Lifetime & thread-safety invariants:
/// - `AXObserver` creation, notification registration, `CFRunLoopAddSource`,
///   `CFRunLoopRun`, notification removal, and `CFRunLoopRemoveSource` all
///   execute strictly on the dedicated background thread `bg`.
/// - `CallbackState` is retained via `Unmanaged.passRetained` for the exact
///   interval between notification registration and removal on `bg`, so an
///   in-flight `axCallback` can never dereference freed memory.
/// - `stop()` requests run-loop termination and joins `bg` via `stoppedSem`
///   before returning.
final class AXMutationObserver: @unchecked Sendable {
    static let watchedNotifications: [String] = [
        kAXLayoutChangedNotification as String,
        kAXUIElementDestroyedNotification as String,
        kAXWindowCreatedNotification as String,
        kAXFocusedWindowChangedNotification as String,
        kAXFocusedUIElementChangedNotification as String,
        kAXValueChangedNotification as String,
        kAXTitleChangedNotification as String,
        kAXSelectedChildrenChangedNotification as String,
        kAXMenuOpenedNotification as String,
        kAXMenuClosedNotification as String,
        kAXSheetCreatedNotification as String,
        kAXCreatedNotification as String,
        kAXRowCountChangedNotification as String,
        kAXMainWindowChangedNotification as String,
        kAXApplicationActivatedNotification as String,
        kAXApplicationDeactivatedNotification as String,
        kAXDrawerCreatedNotification as String,
        kAXWindowMiniaturizedNotification as String,
        kAXWindowMovedNotification as String,
        kAXWindowResizedNotification as String,
        "AXPopoverCreated",
        "AXLoadComplete",
    ]

    private final class CallbackState: @unchecked Sendable {
        private let lock = NSLock()
        private var _mutationCount: UInt64 = 0
        private var _lastMutationNs: UInt64 = 0
        private var waiter: DispatchSemaphore?
        private var runLoop: CFRunLoop?
        private var stopped = false
        private var exited = false
        private var setupSucceeded = false

        var mutationCount: UInt64 {
            lock.lock()
            defer { lock.unlock() }
            return _mutationCount
        }

        var lastMutationNs: UInt64 {
            lock.lock()
            defer { lock.unlock() }
            return _lastMutationNs
        }

        var didSetupSucceed: Bool {
            lock.lock()
            defer { lock.unlock() }
            return setupSucceeded
        }

        var hasExited: Bool {
            lock.lock()
            defer { lock.unlock() }
            return exited
        }

        func finishSetup(succeeded: Bool, runLoop: CFRunLoop? = nil) -> Bool {
            lock.lock()
            defer { lock.unlock() }
            setupSucceeded = succeeded
            guard succeeded, !stopped else {
                return false
            }
            self.runLoop = runLoop
            return true
        }

        func clearRunLoop() {
            lock.lock()
            runLoop = nil
            lock.unlock()
        }

        func markExited() {
            lock.lock()
            exited = true
            runLoop = nil
            let activeWaiter = waiter
            waiter = nil
            lock.unlock()
            activeWaiter?.signal()
        }

        func requestStop() -> (runLoop: CFRunLoop?, alreadyExited: Bool) {
            lock.lock()
            stopped = true
            let rl = runLoop
            runLoop = nil
            let activeWaiter = waiter
            waiter = nil
            let done = exited
            lock.unlock()
            activeWaiter?.signal()
            return (rl, done)
        }

        func recordMutation() {
            let now = DispatchTime.now().uptimeNanoseconds
            lock.lock()
            _mutationCount &+= 1
            _lastMutationNs = now
            let activeWaiter = waiter
            waiter = nil
            lock.unlock()
            activeWaiter?.signal()
        }

        func snapshot() -> (count: UInt64, lastNs: UInt64) {
            lock.lock()
            defer { lock.unlock() }
            return (_mutationCount, _lastMutationNs)
        }

        func waitForMutation(since baselineCount: UInt64, timeout interval: TimeInterval, deadline: Date) -> Bool {
            let remaining = min(interval, deadline.timeIntervalSinceNow)
            guard remaining > 0 else { return mutationCount != baselineCount }
            let sem = DispatchSemaphore(value: 0)
            lock.lock()
            if _mutationCount != baselineCount {
                lock.unlock()
                return true
            }
            if stopped || exited {
                lock.unlock()
                return false
            }
            waiter = sem
            lock.unlock()
            _ = sem.wait(timeout: .now() + remaining)
            lock.lock()
            if waiter === sem { waiter = nil }
            let changed = _mutationCount != baselineCount
            lock.unlock()
            return changed
        }
    }

    private let state: CallbackState
    private let stoppedSem: DispatchSemaphore

    var mutationCount: UInt64 {
        state.mutationCount
    }

    var lastMutationNs: UInt64 {
        state.lastMutationNs
    }

    init?(pid: pid_t) {
        guard pid > 0 else { return nil }

        let state = CallbackState()
        let ready = DispatchSemaphore(value: 0)
        let stoppedSem = DispatchSemaphore(value: 0)
        self.state = state
        self.stoppedSem = stoppedSem

        let bg = Thread {
            defer {
                state.markExited()
                stoppedSem.signal()
            }

            var obs: AXObserver?
            let status = AXObserverCreate(pid, Self.axCallback, &obs)
            guard status == .success, let observer = obs else {
                _ = state.finishSetup(succeeded: false)
                ready.signal()
                return
            }

            let appElement = AXUIElementCreateApplication(pid)
            let retainedState = Unmanaged.passRetained(state)
            let refcon = retainedState.toOpaque()

            var subscribedNames: [String] = []
            subscribedNames.reserveCapacity(Self.watchedNotifications.count)
            for name in Self.watchedNotifications {
                if AXObserverAddNotification(observer, appElement, name as CFString, refcon) == .success {
                    subscribedNames.append(name)
                }
            }

            guard !subscribedNames.isEmpty else {
                retainedState.release()
                _ = state.finishSetup(succeeded: false)
                ready.signal()
                return
            }

            let rl = CFRunLoopGetCurrent()
            let source = AXObserverGetRunLoopSource(observer)
            CFRunLoopAddSource(rl, source, .defaultMode)

            let shouldRun = state.finishSetup(succeeded: true, runLoop: rl)
            ready.signal()

            if shouldRun {
                CFRunLoopRun()
            }

            state.clearRunLoop()
            for name in subscribedNames {
                AXObserverRemoveNotification(observer, appElement, name as CFString)
            }
            CFRunLoopRemoveSource(rl, source, .defaultMode)
            retainedState.release()
        }
        bg.name = "bombadil-macos.ax-observer"
        bg.start()

        let readyResult = ready.wait(timeout: .now() + 2.0)
        guard readyResult == .success, state.didSetupSucceed else {
            stop()
            return nil
        }
    }

    func stop() {
        let (rl, alreadyExited) = state.requestStop()
        if let rl {
            CFRunLoopPerformBlock(rl, CFRunLoopMode.defaultMode.rawValue) {
                CFRunLoopStop(CFRunLoopGetCurrent())
            }
            CFRunLoopWakeUp(rl)
            CFRunLoopStop(rl)
        }
        if !alreadyExited && !state.hasExited {
            if stoppedSem.wait(timeout: .now() + 2.0) == .success {
                // Re-signal so concurrent or repeated `stop()` calls never block.
                stoppedSem.signal()
            }
        }
    }

    deinit {
        stop()
    }

    /// Waits up to `interval` (bounded by `deadline`) for a mutation after
    /// `baselineCount`. Returns `true` if a mutation occurred during the window,
    /// `false` if the app stayed quiet for the full interval.
    func waitForMutation(since baselineCount: UInt64, timeout interval: TimeInterval, deadline: Date) -> Bool {
        state.waitForMutation(since: baselineCount, timeout: interval, deadline: deadline)
    }

    /// Waits until no AX mutation has fired for `quietWindow` (bounded by
    /// `deadline`). Accounts for time already elapsed since `lastMutationNs`
    /// so completed synchronous mutations return immediately.
    func waitForQuiet(window quietWindow: TimeInterval, deadline: Date) -> Bool {
        guard quietWindow > 0 else { return true }
        let quietNs = UInt64(quietWindow * 1_000_000_000)
        while Date() < deadline {
            let (count, last) = state.snapshot()
            let now = DispatchTime.now().uptimeNanoseconds
            let remainingQuiet: TimeInterval
            if last > 0 && now >= last {
                let elapsed = now &- last
                if elapsed >= quietNs { return true }
                remainingQuiet = Double(quietNs &- elapsed) / 1_000_000_000
            } else {
                remainingQuiet = quietWindow
            }
            if !waitForMutation(since: count, timeout: remainingQuiet, deadline: deadline) {
                return Date() < deadline
            }
        }
        return false
    }

    private static let axCallback: AXObserverCallback = { _, _, _, refcon in
        guard let refcon else { return }
        let state = Unmanaged<CallbackState>.fromOpaque(refcon).takeUnretainedValue()
        state.recordMutation()
    }
}
#endif
