#if os(macOS)
import ApplicationServices
import Foundation

/// Event-driven Accessibility notification observer for macOS settling.
///
/// Subscribes to AX mutation notifications on a dedicated CFRunLoop thread so
/// `MacAppDriver` can avoid redundant full-tree Mach IPC reads while the app is
/// actively animating or mutating its UI.
final class AXMutationObserver: @unchecked Sendable {
    private static let watchedNotifications: [String] = [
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
    ]

    private let pid: pid_t
    private let lock = NSLock()
    private var _mutationCount: UInt64 = 0
    private var _lastMutationNs: UInt64 = 0
    private var waiter: DispatchSemaphore?
    private var runLoop: CFRunLoop?
    private var observer: AXObserver?
    private var thread: Thread?
    private var stopped = false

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

    init?(pid: pid_t) {
        self.pid = pid
        var obs: AXObserver?
        let status = AXObserverCreate(pid, Self.axCallback, &obs)
        guard status == .success, let obs else { return nil }
        self.observer = obs

        let appElement = AXUIElementCreateApplication(pid)
        let refcon = Unmanaged.passUnretained(self).toOpaque()
        var subscribed = 0
        for name in Self.watchedNotifications {
            if AXObserverAddNotification(obs, appElement, name as CFString, refcon) == .success {
                subscribed += 1
            }
        }
        guard subscribed > 0 else { return nil }

        let ready = DispatchSemaphore(value: 0)
        let bg = Thread { [weak self] in
            guard let self, let observer = self.observer else {
                ready.signal()
                return
            }
            let rl = CFRunLoopGetCurrent()
            CFRunLoopAddSource(rl, AXObserverGetRunLoopSource(observer), .defaultMode)
            self.lock.lock()
            let alreadyStopped = self.stopped
            if !alreadyStopped { self.runLoop = rl }
            self.lock.unlock()
            ready.signal()
            if !alreadyStopped {
                CFRunLoopRun()
            }
        }
        bg.name = "bombadil-macos.ax-observer"
        bg.start()
        _ = ready.wait(timeout: .now() + 2)
        self.thread = bg
    }

    func stop() {
        lock.lock()
        stopped = true
        let rl = runLoop
        runLoop = nil
        let activeWaiter = waiter
        waiter = nil
        lock.unlock()
        activeWaiter?.signal()
        if let rl { CFRunLoopStop(rl) }
        if let obs = observer {
            let appElement = AXUIElementCreateApplication(pid)
            for name in Self.watchedNotifications {
                AXObserverRemoveNotification(obs, appElement, name as CFString)
            }
            observer = nil
        }
    }

    deinit {
        stop()
    }

    /// Waits up to `interval` (bounded by `deadline`) for a mutation after
    /// `baselineCount`. Returns `true` if a mutation occurred during the window,
    /// `false` if the app stayed quiet for the full interval.
    func waitForMutation(since baselineCount: UInt64, timeout interval: TimeInterval, deadline: Date) -> Bool {
        let remaining = min(interval, deadline.timeIntervalSinceNow)
        guard remaining > 0 else { return mutationCount != baselineCount }
        let sem = DispatchSemaphore(value: 0)
        lock.lock()
        if _mutationCount != baselineCount {
            lock.unlock()
            return true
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

    /// Waits until no AX mutation has fired for `quietWindow` (bounded by
    /// `deadline`). Accounts for time already elapsed since `lastMutationNs`
    /// so completed synchronous mutations return immediately.
    func waitForQuiet(window quietWindow: TimeInterval, deadline: Date) -> Bool {
        guard quietWindow > 0 else { return true }
        let quietNs = UInt64(quietWindow * 1_000_000_000)
        while Date() < deadline {
            lock.lock()
            let count = _mutationCount
            let last = _lastMutationNs
            lock.unlock()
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

    private func recordMutation() {
        let now = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        _mutationCount &+= 1
        _lastMutationNs = now
        let activeWaiter = waiter
        waiter = nil
        lock.unlock()
        activeWaiter?.signal()
    }

    private static let axCallback: AXObserverCallback = { _, _, _, refcon in
        guard let refcon else { return }
        let observer = Unmanaged<AXMutationObserver>.fromOpaque(refcon).takeUnretainedValue()
        observer.recordMutation()
    }
}
#endif
