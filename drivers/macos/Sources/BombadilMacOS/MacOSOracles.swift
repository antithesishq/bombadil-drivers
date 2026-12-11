#if os(macOS)
import BombadilDriver
import Darwin
import Foundation

/// Maps a Darwin signal number to its canonical POSIX/Darwin signal name.
/// Returns `nil` for non-positive signal numbers and `"SIG<n>"` for unknown positive signals.
public func macOSSignalName(for signal: Int32) -> String? {
    guard signal > 0 else { return nil }
    switch signal {
    case SIGHUP: return "SIGHUP"
    case SIGINT: return "SIGINT"
    case SIGQUIT: return "SIGQUIT"
    case SIGILL: return "SIGILL"
    case SIGTRAP: return "SIGTRAP"
    case SIGABRT: return "SIGABRT"
    case SIGEMT: return "SIGEMT"
    case SIGFPE: return "SIGFPE"
    case SIGKILL: return "SIGKILL"
    case SIGBUS: return "SIGBUS"
    case SIGSEGV: return "SIGSEGV"
    case SIGSYS: return "SIGSYS"
    case SIGPIPE: return "SIGPIPE"
    case SIGALRM: return "SIGALRM"
    case SIGTERM: return "SIGTERM"
    case SIGURG: return "SIGURG"
    case SIGSTOP: return "SIGSTOP"
    case SIGTSTP: return "SIGTSTP"
    case SIGCONT: return "SIGCONT"
    case SIGCHLD: return "SIGCHLD"
    case SIGTTIN: return "SIGTTIN"
    case SIGTTOU: return "SIGTTOU"
    case SIGIO: return "SIGIO"
    case SIGXCPU: return "SIGXCPU"
    case SIGXFSZ: return "SIGXFSZ"
    case SIGVTALRM: return "SIGVTALRM"
    case SIGPROF: return "SIGPROF"
    case SIGWINCH: return "SIGWINCH"
    case SIGINFO: return "SIGINFO"
    case SIGUSR1: return "SIGUSR1"
    case SIGUSR2: return "SIGUSR2"
    default: return "SIG\(signal)"
    }
}

/// A structured crash or fatal termination event observed for the target macOS app.
public struct MacOSCrashEvent: Equatable, Sendable {
    /// `"ips"`, `"jetsam"`, or `"exit"`.
    public let source: String
    public let processName: String?
    public let pid: Int?
    public let signal: String?
    public let exceptionType: String?
    public let exceptionSubtype: String?
    public let terminationReason: String?
    public let summary: String
    public let reportPath: String?
    public let excerpt: String?

    public init(
        source: String,
        processName: String? = nil,
        pid: Int? = nil,
        signal: String? = nil,
        exceptionType: String? = nil,
        exceptionSubtype: String? = nil,
        terminationReason: String? = nil,
        summary: String,
        reportPath: String? = nil,
        excerpt: String? = nil
    ) {
        self.source = source
        self.processName = processName
        self.pid = pid
        self.signal = signal
        self.exceptionType = exceptionType
        self.exceptionSubtype = exceptionSubtype
        self.terminationReason = terminationReason
        self.summary = summary
        self.reportPath = reportPath
        self.excerpt = excerpt
    }

    public func toJSON() -> JSONValue {
        [
            "source": .string(source),
            "processName": processName.map(JSONValue.string) ?? .null,
            "pid": pid.map(JSONValue.int) ?? .null,
            "signal": signal.map(JSONValue.string) ?? .null,
            "exceptionType": exceptionType.map(JSONValue.string) ?? .null,
            "exceptionSubtype": exceptionSubtype.map(JSONValue.string) ?? .null,
            "terminationReason": terminationReason.map(JSONValue.string) ?? .null,
            "summary": .string(summary),
            "reportPath": reportPath.map(JSONValue.string) ?? .null,
            "excerpt": excerpt.map(JSONValue.string) ?? .null,
        ]
    }
}

/// A structured main-thread hang / unresponsiveness event observed for the target macOS app.
public struct MacOSHangEvent: Equatable, Sendable {
    public let source: String
    public let durationMs: Int
    public let recovered: Bool
    public let sample: String?

    public init(source: String, durationMs: Int, recovered: Bool, sample: String? = nil) {
        self.source = source
        self.durationMs = durationMs
        self.recovered = recovered
        self.sample = sample
    }

    public func toJSON() -> JSONValue {
        [
            "source": .string(source),
            "durationMs": .int(durationMs),
            "recovered": .bool(recovered),
            "sample": sample.map(JSONValue.string) ?? .null,
        ]
    }
}

/// A structured log error, runtime warning, or fatal message captured from stdout/stderr or `os_log`.
public struct MacOSLogError: Equatable, Sendable {
    /// `"stdout"`, `"stderr"`, or `"os_log"`.
    public let source: String
    /// `"fatal"`, `"fault"`, `"error"`, or `"warning"`.
    public let level: String
    public let subsystem: String?
    public let category: String?
    public let message: String

    public init(
        source: String,
        level: String,
        subsystem: String? = nil,
        category: String? = nil,
        message: String
    ) {
        self.source = source
        self.level = level
        self.subsystem = subsystem
        self.category = category
        self.message = message
    }

    public func toJSON() -> JSONValue {
        [
            "source": .string(source),
            "level": .string(level),
            "subsystem": subsystem.map(JSONValue.string) ?? .null,
            "category": category.map(JSONValue.string) ?? .null,
            "message": .string(message),
        ]
    }
}

/// Active system or application alert/sheet metadata.
public struct MacOSAlertInfo: Equatable, Sendable {
    public let source: String
    public let ownerName: String?
    public let ownerBundleId: String?
    public let ownerPid: Int?
    public let title: String?
    public let message: String?
    public let buttons: [String]

    public init(
        source: String,
        ownerName: String? = nil,
        ownerBundleId: String? = nil,
        ownerPid: Int? = nil,
        title: String? = nil,
        message: String? = nil,
        buttons: [String] = []
    ) {
        self.source = source
        self.ownerName = ownerName
        self.ownerBundleId = ownerBundleId
        self.ownerPid = ownerPid
        self.title = title
        self.message = message
        self.buttons = buttons
    }

    public func toJSON() -> JSONValue {
        [
            "source": .string(source),
            "ownerName": ownerName.map(JSONValue.string) ?? .null,
            "ownerBundleId": ownerBundleId.map(JSONValue.string) ?? .null,
            "ownerPid": ownerPid.map(JSONValue.int) ?? .null,
            "title": title.map(JSONValue.string) ?? .null,
            "message": message.map(JSONValue.string) ?? .null,
            "buttons": .array(buttons.map(JSONValue.string)),
        ]
    }
}

/// Frontmost macOS application identity observed alongside the target app.
public struct MacOSForegroundApp: Equatable, Sendable {
    public let name: String?
    public let bundleId: String?
    public let pid: Int
    public let isTarget: Bool

    public init(name: String?, bundleId: String?, pid: Int, isTarget: Bool) {
        self.name = name
        self.bundleId = bundleId
        self.pid = pid
        self.isTarget = isTarget
    }

    public func toJSON() -> JSONValue {
        [
            "name": name.map(JSONValue.string) ?? .null,
            "bundleId": bundleId.map(JSONValue.string) ?? .null,
            "pid": .int(pid),
            "isTarget": .bool(isTarget),
        ]
    }
}

/// Black-box macOS OS oracles for `MacAppDriver`:
/// - Piped stdout/stderr tee + runtime fault/warning/fatal classifier
/// - Optional `/usr/bin/log stream --style ndjson` PID-scoped Unified Logging reader
/// - `kqueue` (`EVFILT_PROC`/`NOTE_EXIT`) watcher for immediate exit detection
/// - On-demand `.ips` DiagnosticReports crash & Jetsam parser (baseline-seeded)
/// - On-demand `/usr/bin/sample <pid> 1 -mayDie` main-thread stack sampler
public final class MacOSOracles: @unchecked Sendable {
    public static let maxIpsFileBytes = 16 * 1024 * 1024
    public static let maxExcerptChars = 4096
    public static let maxLogMessageChars = 1024
    public static let maxLogErrorsPerStep = 64

    private static let maxStreamLineBytes = 64 * 1024
    private static let maxSampleReadBytes = 512 * 1024
    private static let incompleteIpsGraceSeconds: TimeInterval = 3.0

    public let processName: String?
    public let bundleIdentifier: String?
    private let diagnosticDirs: [String]
    private let enableOSLog: Bool

    private final class KqueueBox: @unchecked Sendable {
        private let lock = NSLock()
        private var fd: Int32

        init(fd: Int32) {
            self.fd = fd
        }

        func triggerStop() {
            lock.lock()
            defer { lock.unlock() }
            guard fd >= 0 else { return }
            var trigger = Darwin.kevent(
                ident: 1,
                filter: Int16(EVFILT_USER),
                flags: 0,
                fflags: UInt32(NOTE_TRIGGER),
                data: 0,
                udata: nil
            )
            _ = kevent(fd, &trigger, 1, nil, 0, nil)
        }

        func close() {
            lock.lock()
            if fd >= 0 {
                _ = Darwin.close(fd)
                fd = -1
            }
            lock.unlock()
        }
    }

    private let lock = NSLock()

    private var observedTargetPID: pid_t?
    private var seenReportPaths: Set<String> = []
    private var logErrors: [MacOSLogError] = []
    private var fatalLogObserved = false
    private var cancelled = false
    private var stopped = false

    // Output pipe reader state.
    private var outputWakeWriteFD: Int32 = -1
    private var outputReaderDone: DispatchSemaphore?

    // `log stream` subprocess state.
    private var logProcess: Process?
    private var logWakeWriteFD: Int32 = -1
    private var logReaderDone: DispatchSemaphore?

    // `kqueue` exit watcher state.
    private var kqueueBox: KqueueBox?
    private var kqueueDone: DispatchSemaphore?
    private var processExited = false
    private var exitSignalSem = DispatchSemaphore(value: 0)

    // Active `sample` subprocess for prompt cancellation.
    private var activeSampleProcess: Process?

    public init(executablePath: String, diagnosticDirs: [String]? = nil, enableOSLog: Bool = true) {
        let name = URL(fileURLWithPath: executablePath).lastPathComponent
        self.processName = name.isEmpty ? nil : name
        self.bundleIdentifier = Self.deriveBundleIdentifier(fromExecutablePath: executablePath)
        self.diagnosticDirs = diagnosticDirs ?? [
            "\(NSHomeDirectory())/Library/Logs/DiagnosticReports",
            "/Library/Logs/DiagnosticReports",
        ]
        self.enableOSLog = enableOSLog
    }

    deinit {
        stop()
    }

    // MARK: - Baseline & Lifecycle

    /// Records existing `.ips` and `.crash` filenames in `diagnosticDirs` so pre-existing
    /// reports are ignored by subsequent `collectNewCrashes` calls.
    public func baselineDiagnosticReports() {
        var baseline: Set<String> = []
        let fm = FileManager.default
        for dir in diagnosticDirs {
            let dirURL = URL(fileURLWithPath: dir, isDirectory: true)
            guard let urls = try? fm.contentsOfDirectory(
                at: dirURL,
                includingPropertiesForKeys: nil,
                options: [.skipsHiddenFiles]
            ) else { continue }
            for url in urls where Self.isDiagnosticReportFilename(url.lastPathComponent) {
                baseline.insert(url.standardizedFileURL.path)
            }
        }
        lock.lock()
        seenReportPaths = baseline
        lock.unlock()
    }

    /// Creates a `Pipe` for app stdout/stderr, starts an asynchronous reader thread that tees
    /// raw bytes to `appLogPath` (via POSIX `open`/`write`) or `STDERR_FILENO`, splits lines,
    /// and classifies errors/warnings/fatals into the ring buffer.
    ///
    /// Call before `process.run()` and assign the returned `Pipe` to `standardOutput`/`standardError`.
    public func prepareOutputPipe(appLogPath: String?) -> Pipe {
        stopOutputReader()

        lock.lock()
        cancelled = false
        stopped = false
        logErrors.removeAll(keepingCapacity: true)
        fatalLogObserved = false
        lock.unlock()

        let pipe = Pipe()
        let readHandle = pipe.fileHandleForReading
        let readFD = readHandle.fileDescriptor

        let teeFD: Int32
        let closeTeeFD: Bool
        if let appLogPath, !appLogPath.isEmpty {
            let opened = appLogPath.withCString { cPath in
                Darwin.open(cPath, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode_t(0o644))
            }
            if opened >= 0 {
                teeFD = opened
                closeTeeFD = true
            } else {
                teeFD = -1
                closeTeeFD = false
            }
        } else {
            teeFD = STDERR_FILENO
            closeTeeFD = false
        }

        let (wakeReadFD, wakeWriteFD) = Self.makeWakePipe()
        let readerDone = DispatchSemaphore(value: 0)

        lock.lock()
        outputWakeWriteFD = wakeWriteFD
        outputReaderDone = readerDone
        lock.unlock()

        let thread = Thread { [weak self] in
            defer {
                if wakeReadFD >= 0 { _ = Darwin.close(wakeReadFD) }
                if closeTeeFD && teeFD >= 0 { _ = Darwin.close(teeFD) }
                try? readHandle.close()
                readerDone.signal()
            }

            var chunk = [UInt8](repeating: 0, count: 4096)
            var lineBuf = Data()
            lineBuf.reserveCapacity(4096)
            var discardingOversized = false

            while true {
                if wakeReadFD >= 0 {
                    var fds = [
                        pollfd(fd: readFD, events: Int16(POLLIN), revents: 0),
                        pollfd(fd: wakeReadFD, events: Int16(POLLIN), revents: 0),
                    ]
                    let pollRes = Darwin.poll(&fds, nfds_t(2), -1)
                    if pollRes < 0 {
                        if Darwin.errno == EINTR { continue }
                        break
                    }
                    if (fds[1].revents & Int16(POLLIN | POLLHUP | POLLERR | POLLNVAL)) != 0 {
                        break
                    }
                    if (fds[0].revents & Int16(POLLNVAL)) != 0 {
                        break
                    }
                    if (fds[0].revents & Int16(POLLIN | POLLHUP | POLLERR)) == 0 {
                        continue
                    }
                }

                let n = Darwin.read(readFD, &chunk, chunk.count)
                if n > 0 {
                    if teeFD >= 0 {
                        Self.posixWriteAll(fd: teeFD, bytes: chunk, count: n)
                    }
                    var offset = 0
                    while offset < n {
                        var nlIndex: Int?
                        for i in offset..<n where chunk[i] == 0x0a {
                            nlIndex = i
                            break
                        }
                        if let nl = nlIndex {
                            if !discardingOversized {
                                let segmentLen = nl - offset
                                if lineBuf.count + segmentLen <= Self.maxStreamLineBytes {
                                    if segmentLen > 0 {
                                        lineBuf.append(contentsOf: chunk[offset..<nl])
                                    }
                                    if !lineBuf.isEmpty {
                                        let line = String(decoding: lineBuf, as: UTF8.self)
                                        self?.ingestOutputLine(line, source: "stderr")
                                    }
                                }
                            }
                            lineBuf.removeAll(keepingCapacity: true)
                            discardingOversized = false
                            offset = nl + 1
                        } else {
                            let remLen = n - offset
                            if !discardingOversized {
                                if lineBuf.count + remLen <= Self.maxStreamLineBytes {
                                    lineBuf.append(contentsOf: chunk[offset..<n])
                                } else {
                                    lineBuf.removeAll(keepingCapacity: true)
                                    discardingOversized = true
                                }
                            }
                            offset = n
                        }
                    }
                } else if n == 0 {
                    if !discardingOversized && !lineBuf.isEmpty {
                        let line = String(decoding: lineBuf, as: UTF8.self)
                        self?.ingestOutputLine(line, source: "stderr")
                    }
                    break
                } else if Darwin.errno == EINTR {
                    continue
                } else {
                    break
                }
            }
        }
        thread.name = "bombadil-macos.output-pipe"
        thread.start()

        return pipe
    }

    /// Starts PID-scoped monitoring (`os_log` stream when `enableOSLog` is true and a
    /// `kqueue` `EVFILT_PROC`/`NOTE_EXIT` watcher) after `process.run()`.
    public func startMonitoring(pid: pid_t) {
        stopMonitoringSubsystems(graceMs: 150)

        let freshExitSem = DispatchSemaphore(value: 0)
        lock.lock()
        cancelled = false
        stopped = false
        observedTargetPID = pid > 0 ? pid : nil
        processExited = false
        exitSignalSem = freshExitSem
        lock.unlock()

        guard pid > 0 else { return }

        startKqueueWatcher(pid: pid)
        if enableOSLog {
            startOSLogStream(pid: pid)
        }
    }

    /// Convenience wrapper that calls `prepareOutputPipe(appLogPath:)` and `startMonitoring(pid:)`.
    public func attach(pid: pid_t, appLogPath: String?) -> Pipe {
        let pipe = prepareOutputPipe(appLogPath: appLogPath)
        startMonitoring(pid: pid)
        return pipe
    }

    /// Non-destructive check indicating whether a fatal log or buffered log errors are pending.
    /// Useful for guarding fast-reuse paths without draining `logErrors` or clearing `fatalLogObserved`.
    public func hasPendingFatalOrLogErrors() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return fatalLogObserved || !logErrors.isEmpty
    }

    /// Reads and resets the fatal log indicator observed from stdout/stderr or `os_log`.
    public func consumeFatalLogFlag() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let value = fatalLogObserved
        fatalLogObserved = false
        return value
    }

    /// Drains all buffered log errors captured since the previous drain.
    public func drainLogErrors() -> [MacOSLogError] {
        lock.lock()
        defer { lock.unlock() }
        guard !logErrors.isEmpty else { return [] }
        let drained = logErrors
        logErrors.removeAll(keepingCapacity: true)
        return drained
    }

    /// Requests prompt cancellation of active monitors and subprocesses.
    /// Uses a 150ms `SIGTERM` grace period before escalating to `SIGKILL`. Idempotent.
    public func cancel() {
        lock.lock()
        cancelled = true
        let exitSem = exitSignalSem
        lock.unlock()
        exitSem.signal()

        stopActiveSample(graceMs: 150)
        stopMonitoringSubsystems(graceMs: 150)
        stopOutputReader()
    }

    /// Stops all background watchers, pipes, and subprocesses cleanly.
    /// Uses a 500ms `SIGTERM` grace period for `log stream` before `SIGKILL`. Idempotent.
    public func stop() {
        lock.lock()
        stopped = true
        cancelled = true
        let exitSem = exitSignalSem
        lock.unlock()
        exitSem.signal()

        stopActiveSample(graceMs: 150)
        stopMonitoringSubsystems(graceMs: 500)
        stopOutputReader()

        lock.lock()
        logErrors.removeAll(keepingCapacity: false)
        fatalLogObserved = false
        observedTargetPID = nil
        lock.unlock()
    }

    // MARK: - Exit Detection & Sampling

    /// Waits briefly for `process` to exit, using the `kqueue` `NOTE_EXIT` watcher when
    /// monitoring the same PID or a short polling fallback otherwise.
    public func waitForBriefExit(process: Process, timeoutSeconds: TimeInterval = 0.25) -> Bool {
        if !process.isRunning { return true }
        guard timeoutSeconds > 0 else { return !process.isRunning }

        let deadline = Date().addingTimeInterval(timeoutSeconds)
        let pid = process.processIdentifier

        lock.lock()
        let matchesWatchedPID = (pid > 0 && observedTargetPID == pid)
        let alreadyExited = matchesWatchedPID && processExited
        let exitSem = exitSignalSem
        let isCancelled = cancelled || stopped
        lock.unlock()

        if isCancelled {
            return !process.isRunning
        }

        if alreadyExited {
            return waitUntilProcessStopped(process, deadline: deadline, assumeExitedOnTimeout: true)
        }

        if matchesWatchedPID {
            let remaining = deadline.timeIntervalSinceNow
            if remaining > 0 {
                _ = exitSem.wait(timeout: .now() + remaining)
            }
            lock.lock()
            let exitedNow = processExited
            let stillWatched = (observedTargetPID == pid)
            lock.unlock()
            if exitedNow && stillWatched {
                exitSem.signal()
                return waitUntilProcessStopped(process, deadline: deadline, assumeExitedOnTimeout: true)
            }
            return !process.isRunning
        }

        return waitUntilProcessStopped(process, deadline: deadline, assumeExitedOnTimeout: false)
    }

    /// Captures a bounded main-thread stack sample via `/usr/bin/sample <pid> 1 -mayDie`.
    public func sampleProcess(pid: pid_t, timeoutSeconds: TimeInterval = 3.5) -> String? {
        guard pid > 0 else { return nil }
        lock.lock()
        let blocked = cancelled || stopped
        lock.unlock()
        guard !blocked else { return nil }

        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/sample")
        proc.arguments = ["\(pid)", "1", "-mayDie"]
        let stdoutPipe = Pipe()
        proc.standardInput = FileHandle.nullDevice
        proc.standardOutput = stdoutPipe
        proc.standardError = FileHandle.nullDevice

        let procDone = DispatchSemaphore(value: 0)
        proc.terminationHandler = { _ in procDone.signal() }

        do {
            try proc.run()
        } catch {
            try? stdoutPipe.fileHandleForWriting.close()
            try? stdoutPipe.fileHandleForReading.close()
            return nil
        }
        try? stdoutPipe.fileHandleForWriting.close()

        lock.lock()
        if cancelled || stopped {
            lock.unlock()
            Self.terminateProcess(proc, graceMs: 150)
            try? stdoutPipe.fileHandleForReading.close()
            return nil
        }
        activeSampleProcess = proc
        lock.unlock()

        final class LockedDataBuffer: @unchecked Sendable {
            private let lock = NSLock()
            private var data = Data()
            func append(_ bytes: [UInt8], count: Int) {
                lock.lock()
                data.append(bytes, count: count)
                lock.unlock()
            }
            func string() -> String {
                lock.lock()
                let copy = data
                lock.unlock()
                return String(decoding: copy, as: UTF8.self)
            }
        }

        let readHandle = stdoutPipe.fileHandleForReading
        let readerDone = DispatchSemaphore(value: 0)
        let buffer = LockedDataBuffer()
        let readerThread = Thread {
            defer {
                try? readHandle.close()
                readerDone.signal()
            }
            let fd = readHandle.fileDescriptor
            var buf = [UInt8](repeating: 0, count: 4096)
            var totalRead = 0
            while true {
                let n = Darwin.read(fd, &buf, buf.count)
                if n > 0 {
                    if totalRead < Self.maxSampleReadBytes {
                        let take = min(n, Self.maxSampleReadBytes - totalRead)
                        buffer.append(buf, count: take)
                        totalRead += take
                    }
                } else if n == 0 {
                    break
                } else if Darwin.errno == EINTR {
                    continue
                } else {
                    break
                }
            }
        }
        readerThread.name = "bombadil-macos.sample-reader"
        readerThread.start()

        let effectiveTimeout = max(0.05, timeoutSeconds)
        let finished = procDone.wait(timeout: .now() + effectiveTimeout) == .success
        if !finished {
            Self.terminateProcess(proc, graceMs: 150)
        }

        lock.lock()
        if activeSampleProcess === proc {
            activeSampleProcess = nil
        }
        lock.unlock()

        _ = readerDone.wait(timeout: .now() + 0.5)
        return Self.extractSampleExcerpt(buffer.string(), maxChars: Self.maxExcerptChars)
    }

    // MARK: - DiagnosticReports (.ips) Collection

    /// Scans `diagnosticDirs` for newly written `.ips` crash/Jetsam reports matching the target
    /// process or its helper/XPC processes. When `waitBriefly` is `true`, polls up to 400ms in
    /// 50ms steps if no report is immediately present.
    public func collectNewCrashes(pid: pid_t? = nil, waitBriefly: Bool = false) -> [MacOSCrashEvent] {
        let first = scanDiagnosticDirsOnce(pid: pid)
        if !first.isEmpty || !waitBriefly {
            return first
        }

        let deadline = Date().addingTimeInterval(0.4)
        while Date() < deadline {
            lock.lock()
            let blocked = cancelled || stopped
            lock.unlock()
            if blocked { return [] }

            Thread.sleep(forTimeInterval: 0.05)
            let found = scanDiagnosticDirsOnce(pid: pid)
            if !found.isEmpty {
                return found
            }
        }
        return []
    }

    private func scanDiagnosticDirsOnce(pid: pid_t?) -> [MacOSCrashEvent] {
        lock.lock()
        if cancelled || stopped {
            lock.unlock()
            return []
        }
        if let pid, pid > 0 {
            observedTargetPID = pid
        }
        let effectivePID = (pid ?? 0) > 0 ? pid : observedTargetPID
        let seenSnapshot = seenReportPaths
        lock.unlock()

        var newlySeen: [String] = []
        var crashes: [MacOSCrashEvent] = []
        let fm = FileManager.default
        let now = Date()

        for dir in diagnosticDirs {
            let dirURL = URL(fileURLWithPath: dir, isDirectory: true)
            guard let urls = try? fm.contentsOfDirectory(
                at: dirURL,
                includingPropertiesForKeys: [.isRegularFileKey, .fileSizeKey, .contentModificationDateKey],
                options: [.skipsHiddenFiles]
            ) else { continue }

            let sorted = urls.sorted { $0.lastPathComponent < $1.lastPathComponent }
            for url in sorted {
                guard Self.isIpsFilename(url.lastPathComponent) else { continue }
                let canonicalPath = url.standardizedFileURL.path
                if seenSnapshot.contains(canonicalPath) { continue }

                let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey, .contentModificationDateKey])
                if values?.isRegularFile == false { continue }
                if let size = values?.fileSize, size > Self.maxIpsFileBytes {
                    newlySeen.append(canonicalPath)
                    continue
                }

                guard let data = try? Data(contentsOf: url), !data.isEmpty else {
                    if let mtime = values?.contentModificationDate,
                       now.timeIntervalSince(mtime) >= Self.incompleteIpsGraceSeconds
                    {
                        newlySeen.append(canonicalPath)
                    }
                    continue
                }

                if data.count > Self.maxIpsFileBytes {
                    newlySeen.append(canonicalPath)
                    continue
                }

                guard Self.splitIpsDocuments(data) != nil else {
                    // ReportCrash may still be flushing a brand-new report; retry until grace elapses.
                    if let mtime = values?.contentModificationDate,
                       now.timeIntervalSince(mtime) >= Self.incompleteIpsGraceSeconds
                    {
                        newlySeen.append(canonicalPath)
                    }
                    continue
                }

                newlySeen.append(canonicalPath)
                if let event = Self.parseIpsData(
                    data,
                    path: canonicalPath,
                    expectedPID: effectivePID,
                    expectedProcessName: processName,
                    expectedBundleId: bundleIdentifier
                ) {
                    crashes.append(event)
                }
            }
        }

        if !newlySeen.isEmpty {
            lock.lock()
            for path in newlySeen {
                seenReportPaths.insert(path)
            }
            lock.unlock()
        }
        return crashes
    }

    // MARK: - Static Parsing & Classification Helpers

    /// Reads and parses a `.ips` file at `path`, enforcing `maxIpsFileBytes`.
    public static func parseIpsReport(
        at path: String,
        expectedPID: pid_t?,
        expectedProcessName: String?,
        expectedBundleId: String?
    ) -> MacOSCrashEvent? {
        let url = URL(fileURLWithPath: path)
        if let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]) {
            if values.isRegularFile == false { return nil }
            if let size = values.fileSize, size > maxIpsFileBytes { return nil }
        }
        guard let data = try? Data(contentsOf: url),
              !data.isEmpty,
              data.count <= maxIpsFileBytes
        else { return nil }
        return parseIpsData(
            data,
            path: path,
            expectedPID: expectedPID,
            expectedProcessName: expectedProcessName,
            expectedBundleId: expectedBundleId
        )
    }

    /// Parses Apple `.ips` v2 (header JSON + payload JSON), single-JSON crash reports, and
    /// Jetsam (`bug_type == "298"`) reports.
    public static func parseIpsData(
        _ data: Data,
        path: String?,
        expectedPID: pid_t?,
        expectedProcessName: String?,
        expectedBundleId: String?
    ) -> MacOSCrashEvent? {
        guard !data.isEmpty, data.count <= maxIpsFileBytes else { return nil }
        guard let (header, payload) = splitIpsDocuments(data) else { return nil }

        let bugType = (payload["bug_type"] as? String)
            ?? (header["bug_type"] as? String)
            ?? (payload["bug_type"] as? NSNumber)?.stringValue
            ?? (header["bug_type"] as? NSNumber)?.stringValue

        if bugType == "298" || (payload["procName"] == nil && payload["processes"] is [[String: Any]]) {
            return parseJetsamPayload(
                payload: payload,
                path: path,
                expectedPID: expectedPID,
                expectedProcessName: expectedProcessName,
                expectedBundleId: expectedBundleId
            )
        }

        let procName = nonEmptyString(payload["procName"])
            ?? nonEmptyString(header["app_name"])
            ?? nonEmptyString(header["name"])
        let reportPid = intValue(payload["pid"])
        let bundleInfo = payload["bundleInfo"] as? [String: Any]
        let reportBundleId = nonEmptyString(bundleInfo?["CFBundleIdentifier"])
            ?? nonEmptyString(header["bundleID"])

        guard matchesTarget(
            reportPID: reportPid,
            reportProcessName: procName,
            reportBundleId: reportBundleId,
            expectedPID: expectedPID,
            expectedProcessName: expectedProcessName,
            expectedBundleId: expectedBundleId
        ) else {
            return nil
        }

        let exceptionDict = payload["exception"] as? [String: Any]
        let terminationDict = payload["termination"] as? [String: Any]

        let signal: String? = {
            if let sig = nonEmptyString(exceptionDict?["signal"]) {
                return sig
            }
            if let sig = nonEmptyString(terminationDict?["signal"]) {
                return sig
            }
            if let sigNum = intValue(terminationDict?["signal"]),
               let name = macOSSignalName(for: Int32(clamping: sigNum))
            {
                return name
            }
            if nonEmptyString(terminationDict?["namespace"]) == "SIGNAL",
               let code = intValue(terminationDict?["code"]),
               let name = macOSSignalName(for: Int32(clamping: code))
            {
                return name
            }
            return nil
        }()

        let exceptionType = nonEmptyString(exceptionDict?["type"])
        let exceptionSubtype = nonEmptyString(exceptionDict?["subtype"])
            ?? nonEmptyString(exceptionDict?["codes"])

        let terminationReason: String? = {
            if let reasons = terminationDict?["reasons"] as? [String] {
                let nonEmpty = reasons.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
                if !nonEmpty.isEmpty {
                    return nonEmpty.joined(separator: "; ")
                }
            }
            if let indicator = nonEmptyString(terminationDict?["indicator"]) {
                return indicator
            }
            if let reason = nonEmptyString(terminationDict?["reason"]) {
                return reason
            }
            return nil
        }()

        let summary = buildCrashSummary(
            processName: procName,
            exceptionType: exceptionType,
            signal: signal,
            terminationReason: terminationReason
        )
        let excerpt = buildCrashExcerpt(payload: payload, terminationDict: terminationDict)

        return MacOSCrashEvent(
            source: "ips",
            processName: procName,
            pid: reportPid,
            signal: signal,
            exceptionType: exceptionType,
            exceptionSubtype: exceptionSubtype,
            terminationReason: terminationReason,
            summary: summary,
            reportPath: path,
            excerpt: excerpt
        )
    }

    /// Classifies a single line of app stdout/stderr output for fatal traps, runtime warnings,
    /// and framework errors. Returns `nil` for benign lines.
    public static func classifyOutputLine(_ line: String, source: String) -> (error: MacOSLogError, isFatal: Bool)? {
        let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        let boundedMessage = capString(trimmed, maxChars: maxLogMessageChars)
        let lower = trimmed.lowercased()

        // 1. Fatal runtime traps, uncaught exceptions, panics, aborts, and fatal sanitizers.
        if containsAny(trimmed, fatalCaseSensitiveMarkers)
            || containsAny(lower, fatalLowercaseMarkers)
            || (lower.contains("nsexception") && (lower.contains("terminating") || lower.contains("uncaught")))
            || (trimmed.contains("Assertion `") && trimmed.contains("failed."))
        {
            return (
                MacOSLogError(source: source, level: "fatal", subsystem: nil, category: nil, message: boundedMessage),
                true
            )
        }

        // 2. Framework faults (e.g. CoreData fault).
        if trimmed.contains("CoreData: fault:") || lower.contains("coredata: fault:") {
            return (
                MacOSLogError(source: source, level: "fault", subsystem: nil, category: nil, message: boundedMessage),
                false
            )
        }

        // 3. Framework errors, non-terminating NSException logs, and non-fatal sanitizers.
        if containsAny(trimmed, errorCaseSensitiveMarkers) || containsAny(lower, errorLowercaseMarkers) {
            return (
                MacOSLogError(source: source, level: "error", subsystem: nil, category: nil, message: boundedMessage),
                false
            )
        }

        // 4. Runtime warnings (SwiftUI / AttributeGraph / Main Thread Checker / Auto Layout).
        if containsAny(trimmed, warningCaseSensitiveMarkers) || containsAny(lower, warningLowercaseMarkers) {
            return (
                MacOSLogError(source: source, level: "warning", subsystem: nil, category: nil, message: boundedMessage),
                false
            )
        }

        return nil
    }

    /// Parses one NDJSON line emitted by `/usr/bin/log stream --style ndjson`.
    /// Strictly requires `processID == expectedPID` when `expectedPID != nil`.
    public static func parseOSLogNDJSONLine(
        _ line: String,
        expectedPID: pid_t?
    ) -> (error: MacOSLogError, isFatal: Bool)? {
        let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("{"), let data = trimmed.data(using: .utf8) else { return nil }
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return nil }

        let actualPID = intValue(obj["processID"])
        if let expectedPID {
            guard let actualPID, actualPID == Int(expectedPID) else { return nil }
        }

        guard let rawMessage = nonEmptyString(obj["eventMessage"]) else { return nil }
        let singleLine = rawMessage
            .replacingOccurrences(of: "\r\n", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\r", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !singleLine.isEmpty else { return nil }

        let boundedMessage = capString(singleLine, maxChars: maxLogMessageChars)
        let messageType = (nonEmptyString(obj["messageType"]) ?? "").lowercased()
        let subsystem = nonEmptyString(obj["subsystem"])
        let category = nonEmptyString(obj["category"])

        if let classified = classifyOutputLine(singleLine, source: "os_log") {
            if classified.isFatal {
                return (
                    MacOSLogError(
                        source: "os_log",
                        level: "fatal",
                        subsystem: subsystem,
                        category: category,
                        message: boundedMessage
                    ),
                    true
                )
            }
            let level: String
            if messageType == "fault" {
                level = "fault"
            } else if messageType == "error" {
                level = "error"
            } else {
                level = classified.error.level
            }
            return (
                MacOSLogError(
                    source: "os_log",
                    level: level,
                    subsystem: subsystem,
                    category: category,
                    message: boundedMessage
                ),
                false
            )
        }

        if messageType == "fault" {
            return (
                MacOSLogError(
                    source: "os_log",
                    level: "fault",
                    subsystem: subsystem,
                    category: category,
                    message: boundedMessage
                ),
                false
            )
        }
        if messageType == "error" {
            return (
                MacOSLogError(
                    source: "os_log",
                    level: "error",
                    subsystem: subsystem,
                    category: category,
                    message: boundedMessage
                ),
                false
            )
        }

        return nil
    }

    /// Extracts a bounded main-thread stack excerpt from `/usr/bin/sample` output.
    public static func extractSampleExcerpt(_ rawOutput: String, maxChars: Int = maxExcerptChars) -> String? {
        let trimmed = rawOutput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        guard let callGraphRange = trimmed.range(of: "Call graph:") else {
            return capString(trimmed, maxChars: maxChars)
        }

        let prefixLines = trimmed[..<callGraphRange.lowerBound]
            .split(separator: "\n", omittingEmptySubsequences: true)
            .filter { line in
                line.hasPrefix("Process:") || line.hasPrefix("Path:") || line.hasPrefix("Date/Time:")
            }
            .prefix(3)
            .map(String.init)

        let callGraphLines = trimmed[callGraphRange.lowerBound...]
            .split(separator: "\n", omittingEmptySubsequences: false)
            .map(String.init)

        // Isolate the main thread block under `Call graph:` when multiple threads exist.
        var bodyLines: [String] = []
        if !callGraphLines.isEmpty {
            bodyLines.append(callGraphLines[0]) // "Call graph:"
            let contentLines = Array(callGraphLines.dropFirst())

            // Identify indices where top-level thread blocks start (e.g. "    1000 Thread_1234 ...").
            var threadStarts: [Int] = []
            for (idx, line) in contentLines.enumerated() {
                if isSampleThreadHeaderLine(line) {
                    threadStarts.append(idx)
                } else if line.hasPrefix("Total number in stack") || line.hasPrefix("Sort by top of stack") {
                    break
                }
            }

            if let mainStart = threadStarts.first(where: { contentLines[$0].contains("com.apple.main-thread") })
                ?? threadStarts.first
            {
                let nextThreadStart = threadStarts.first(where: { $0 > mainStart })
                var endIdx = nextThreadStart ?? contentLines.count
                for i in mainStart..<endIdx {
                    let line = contentLines[i]
                    if line.trimmingCharacters(in: .whitespaces).isEmpty
                        || line.hasPrefix("Total number in stack")
                        || line.hasPrefix("Sort by top of stack")
                    {
                        endIdx = i
                        break
                    }
                }
                bodyLines.append(contentsOf: contentLines[mainStart..<endIdx])
            } else {
                // Fallback: include call graph lines up to summary sections.
                for line in contentLines {
                    if line.hasPrefix("Total number in stack") || line.hasPrefix("Sort by top of stack") {
                        break
                    }
                    bodyLines.append(line)
                }
            }
        }

        let callGraphBlock = bodyLines.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        let combined = prefixLines.isEmpty
            ? callGraphBlock
            : prefixLines.joined(separator: "\n") + "\n\n" + callGraphBlock
        return capString(combined, maxChars: maxChars)
    }

    /// Terminates `process` with `SIGTERM`, waits up to `graceMs`, and escalates to `SIGKILL`
    /// if it is still running.
    public static func terminateProcess(_ process: Process, graceMs: Int) {
        guard process.isRunning else { return }
        process.terminate()
        let boundedGrace = max(0, graceMs)
        if boundedGrace > 0 {
            let deadline = Date().addingTimeInterval(Double(boundedGrace) / 1000.0)
            while process.isRunning && Date() < deadline {
                Thread.sleep(forTimeInterval: 0.01)
            }
        }
        if process.isRunning {
            let pid = process.processIdentifier
            if pid > 0 {
                _ = Darwin.kill(pid, SIGKILL)
            }
            let killDeadline = Date().addingTimeInterval(0.25)
            while process.isRunning && Date() < killDeadline {
                Thread.sleep(forTimeInterval: 0.01)
            }
        }
    }

    // MARK: - Private Monitoring Implementation

    private func startOSLogStream(pid: pid_t) {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/log")
        proc.arguments = [
            "stream",
            "--style", "ndjson",
            "--predicate", "processID == \(pid) AND messageType >= 16",
        ]
        let stdoutPipe = Pipe()
        proc.standardInput = FileHandle.nullDevice
        proc.standardOutput = stdoutPipe
        proc.standardError = FileHandle.nullDevice

        do {
            try proc.run()
        } catch {
            try? stdoutPipe.fileHandleForWriting.close()
            try? stdoutPipe.fileHandleForReading.close()
            return
        }
        try? stdoutPipe.fileHandleForWriting.close()

        let (wakeReadFD, wakeWriteFD) = Self.makeWakePipe()
        let readerDone = DispatchSemaphore(value: 0)

        lock.lock()
        if cancelled || stopped {
            lock.unlock()
            if wakeReadFD >= 0 { _ = Darwin.close(wakeReadFD) }
            if wakeWriteFD >= 0 { _ = Darwin.close(wakeWriteFD) }
            Self.terminateProcess(proc, graceMs: 150)
            try? stdoutPipe.fileHandleForReading.close()
            return
        }
        logProcess = proc
        logWakeWriteFD = wakeWriteFD
        logReaderDone = readerDone
        lock.unlock()

        let readHandle = stdoutPipe.fileHandleForReading
        let readFD = readHandle.fileDescriptor
        let thread = Thread { [weak self] in
            defer {
                if wakeReadFD >= 0 { _ = Darwin.close(wakeReadFD) }
                try? readHandle.close()
                readerDone.signal()
            }

            var chunk = [UInt8](repeating: 0, count: 4096)
            var lineBuf = Data()
            lineBuf.reserveCapacity(4096)
            var discardingOversized = false

            while true {
                if wakeReadFD >= 0 {
                    var fds = [
                        pollfd(fd: readFD, events: Int16(POLLIN), revents: 0),
                        pollfd(fd: wakeReadFD, events: Int16(POLLIN), revents: 0),
                    ]
                    let pollRes = Darwin.poll(&fds, nfds_t(2), -1)
                    if pollRes < 0 {
                        if Darwin.errno == EINTR { continue }
                        break
                    }
                    if (fds[1].revents & Int16(POLLIN | POLLHUP | POLLERR | POLLNVAL)) != 0 {
                        break
                    }
                    if (fds[0].revents & Int16(POLLNVAL)) != 0 {
                        break
                    }
                    if (fds[0].revents & Int16(POLLIN | POLLHUP | POLLERR)) == 0 {
                        continue
                    }
                }

                let n = Darwin.read(readFD, &chunk, chunk.count)
                if n > 0 {
                    var offset = 0
                    while offset < n {
                        var nlIndex: Int?
                        for i in offset..<n where chunk[i] == 0x0a {
                            nlIndex = i
                            break
                        }
                        if let nl = nlIndex {
                            if !discardingOversized {
                                let segmentLen = nl - offset
                                if lineBuf.count + segmentLen <= Self.maxStreamLineBytes {
                                    if segmentLen > 0 {
                                        lineBuf.append(contentsOf: chunk[offset..<nl])
                                    }
                                    if !lineBuf.isEmpty {
                                        let line = String(decoding: lineBuf, as: UTF8.self)
                                        self?.ingestOSLogLine(line, expectedPID: pid)
                                    }
                                }
                            }
                            lineBuf.removeAll(keepingCapacity: true)
                            discardingOversized = false
                            offset = nl + 1
                        } else {
                            let remLen = n - offset
                            if !discardingOversized {
                                if lineBuf.count + remLen <= Self.maxStreamLineBytes {
                                    lineBuf.append(contentsOf: chunk[offset..<n])
                                } else {
                                    lineBuf.removeAll(keepingCapacity: true)
                                    discardingOversized = true
                                }
                            }
                            offset = n
                        }
                    }
                } else if n == 0 {
                    if !discardingOversized && !lineBuf.isEmpty {
                        let line = String(decoding: lineBuf, as: UTF8.self)
                        self?.ingestOSLogLine(line, expectedPID: pid)
                    }
                    break
                } else if Darwin.errno == EINTR {
                    continue
                } else {
                    break
                }
            }
        }
        thread.name = "bombadil-macos.oslog-stream"
        thread.start()
    }

    private func startKqueueWatcher(pid: pid_t) {
        let kq = Darwin.kqueue()
        guard kq >= 0 else { return }

        var userChange = Darwin.kevent(
            ident: 1,
            filter: Int16(EVFILT_USER),
            flags: UInt16(EV_ADD | EV_ENABLE | EV_CLEAR),
            fflags: 0,
            data: 0,
            udata: nil
        )
        _ = kevent(kq, &userChange, 1, nil, 0, nil)

        var procChange = Darwin.kevent(
            ident: UInt(pid),
            filter: Int16(EVFILT_PROC),
            flags: UInt16(EV_ADD | EV_ENABLE | EV_ONESHOT),
            fflags: UInt32(NOTE_EXIT),
            data: 0,
            udata: nil
        )
        let regRes = kevent(kq, &procChange, 1, nil, 0, nil)
        if regRes < 0 {
            let err = Darwin.errno
            _ = Darwin.close(kq)
            if err == ESRCH {
                markProcessExited(pid: pid)
            }
            return
        }

        let box = KqueueBox(fd: kq)
        let doneSem = DispatchSemaphore(value: 0)
        lock.lock()
        if cancelled || stopped {
            lock.unlock()
            box.close()
            return
        }
        kqueueBox = box
        kqueueDone = doneSem
        lock.unlock()

        let thread = Thread { [weak self] in
            defer {
                box.close()
                doneSem.signal()
            }

            var event = Darwin.kevent(ident: 0, filter: 0, flags: 0, fflags: 0, data: 0, udata: nil)
            while true {
                let n = kevent(kq, nil, 0, &event, 1, nil)
                if n < 0 {
                    if Darwin.errno == EINTR { continue }
                    break
                }
                if n > 0 {
                    if event.filter == Int16(EVFILT_PROC) {
                        self?.markProcessExited(pid: pid)
                        break
                    }
                    if event.filter == Int16(EVFILT_USER) {
                        break
                    }
                }
            }
        }
        thread.name = "bombadil-macos.kqueue-exit"
        thread.start()
    }

    private func markProcessExited(pid: pid_t) {
        lock.lock()
        let matches = (observedTargetPID == pid)
        if matches {
            processExited = true
        }
        let sem = exitSignalSem
        lock.unlock()
        if matches {
            sem.signal()
        }
    }

    private func waitUntilProcessStopped(
        _ process: Process,
        deadline: Date,
        assumeExitedOnTimeout: Bool
    ) -> Bool {
        while process.isRunning && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.005)
        }
        return !process.isRunning || assumeExitedOnTimeout
    }

    private func stopOutputReader() {
        lock.lock()
        let wakeFD = outputWakeWriteFD
        outputWakeWriteFD = -1
        let done = outputReaderDone
        outputReaderDone = nil
        lock.unlock()

        if wakeFD >= 0 {
            _ = Darwin.close(wakeFD)
        }
        _ = done?.wait(timeout: .now() + 0.5)
    }

    private func stopMonitoringSubsystems(graceMs: Int) {
        // Grab kqueue and `log stream` handles under `lock` and tear down outside `lock`.
        lock.lock()
        let kqBox = kqueueBox
        kqueueBox = nil
        let kqDone = kqueueDone
        kqueueDone = nil
        let proc = logProcess
        logProcess = nil
        let logWakeFD = logWakeWriteFD
        logWakeWriteFD = -1
        let logDone = logReaderDone
        logReaderDone = nil
        lock.unlock()

        kqBox?.triggerStop()
        if logWakeFD >= 0 {
            _ = Darwin.close(logWakeFD)
        }
        if let proc {
            Self.terminateProcess(proc, graceMs: graceMs)
        }
        _ = logDone?.wait(timeout: .now() + 0.5)
        _ = kqDone?.wait(timeout: .now() + 0.5)
    }

    private func stopActiveSample(graceMs: Int) {
        lock.lock()
        let sampleProc = activeSampleProcess
        activeSampleProcess = nil
        lock.unlock()
        if let sampleProc {
            Self.terminateProcess(sampleProc, graceMs: graceMs)
        }
    }

    private func ingestOutputLine(_ line: String, source: String) {
        guard let result = Self.classifyOutputLine(line, source: source) else { return }
        recordLogError(result.error, isFatal: result.isFatal)
    }

    private func ingestOSLogLine(_ line: String, expectedPID: pid_t) {
        guard let result = Self.parseOSLogNDJSONLine(line, expectedPID: expectedPID) else { return }
        recordLogError(result.error, isFatal: result.isFatal)
    }

    private func recordLogError(_ error: MacOSLogError, isFatal: Bool) {
        lock.lock()
        if isFatal {
            fatalLogObserved = true
        }
        if !stopped && !cancelled {
            if logErrors.count >= Self.maxLogErrorsPerStep {
                logErrors.removeFirst()
            }
            logErrors.append(error)
        }
        lock.unlock()
    }

    // MARK: - Private Classification & Parsing Helpers

    private static let fatalCaseSensitiveMarkers: [String] = [
        "Fatal error:",
        "Precondition failed:",
        "Assertion failed:",
        "Swift runtime failure:",
        "Unexpectedly found nil while",
        "Terminating app due to uncaught exception",
        "An uncaught exception was raised",
        "*** First throw call stack",
        "libc++abi: terminating",
        "libc++abi.dylib: terminating",
        "abort() called",
        "AddressSanitizer:",
    ]

    private static let fatalLowercaseMarkers: [String] = [
        "fatal error:",
        "precondition failed:",
        "assertion failed:",
        "panicked at",
        "fatal runtime error:",
        "terminating with uncaught exception",
        "terminating due to uncaught exception",
    ]

    private static let errorCaseSensitiveMarkers: [String] = [
        "CoreData: error:",
        "ThreadSanitizer:",
        "UndefinedBehaviorSanitizer",
        "LeakSanitizer:",
        "NSException",
        "NSInternalInconsistencyException",
        "NSInvalidArgumentException",
        "NSRangeException",
        "NSGenericException",
    ]

    private static let errorLowercaseMarkers: [String] = [
        "coredata: error:",
    ]

    private static let warningCaseSensitiveMarkers: [String] = [
        "Main Thread Checker:",
        "Thread Performance Checker:",
        "AttributeGraph:",
        "AttributeGraph precondition failure",
        "Publishing changes from within view updates",
        "Accessing StateObject's object without being installed on a View",
        "Accessing State's value outside of being installed on a View",
        "Modifying state during view update",
        "Unable to simultaneously satisfy constraints",
        "[LayoutConstraints]",
        "SwiftUI runtime warning",
        "Purple Runtime Warning",
    ]

    private static let warningLowercaseMarkers: [String] = [
        "runtime warning:",
    ]

    private static func containsAny(_ text: String, _ markers: [String]) -> Bool {
        markers.contains { text.contains($0) }
    }

    private static func parseJetsamPayload(
        payload: [String: Any],
        path: String?,
        expectedPID: pid_t?,
        expectedProcessName: String?,
        expectedBundleId: String?
    ) -> MacOSCrashEvent? {
        guard let processes = payload["processes"] as? [[String: Any]] else { return nil }
        for entry in processes {
            let entryBundle = nonEmptyString(entry["bundleIdentifier"]) ?? nonEmptyString(entry["bundleID"])
            let entryPid = intValue(entry["pid"])
            let entryName = nonEmptyString(entry["name"])
            guard let reason = nonEmptyString(entry["reason"]) else { continue }

            guard matchesTarget(
                reportPID: entryPid,
                reportProcessName: entryName,
                reportBundleId: entryBundle,
                expectedPID: expectedPID,
                expectedProcessName: expectedProcessName,
                expectedBundleId: expectedBundleId
            ) else {
                continue
            }

            var lines = ["Jetsam termination: \(reason)"]
            if let rpages = intValue(entry["rpages"]) {
                lines.append("rpages: \(rpages)")
            }
            if let states = entry["states"] as? [String], !states.isEmpty {
                lines.append("states: \(states.joined(separator: ", "))")
            }
            let excerpt = capString(lines.joined(separator: "\n"), maxChars: maxExcerptChars)
            let displayName = entryName ?? expectedProcessName ?? "process"
            return MacOSCrashEvent(
                source: "jetsam",
                processName: entryName,
                pid: entryPid,
                signal: "JETSAM",
                exceptionType: "JetsamEvent",
                exceptionSubtype: reason,
                terminationReason: reason,
                summary: "Jetsam killed \(displayName): \(reason)",
                reportPath: path,
                excerpt: excerpt
            )
        }
        return nil
    }

    private static func matchesTarget(
        reportPID: Int?,
        reportProcessName: String?,
        reportBundleId: String?,
        expectedPID: pid_t?,
        expectedProcessName: String?,
        expectedBundleId: String?
    ) -> Bool {
        let targetBundle = (expectedBundleId?.isEmpty == false) ? expectedBundleId : nil
        let targetName = (expectedProcessName?.isEmpty == false) ? expectedProcessName : nil
        let targetPID = (expectedPID ?? 0) > 0 ? Int(expectedPID!) : nil

        guard targetBundle != nil || targetName != nil || targetPID != nil else {
            return false
        }

        if let targetBundle, let reportBundleId {
            if reportBundleId == targetBundle || reportBundleId.hasPrefix(targetBundle + ".") {
                return true
            }
            // Report explicitly identifies an unrelated bundle ID.
            return false
        }

        if let targetPID, let reportPID, reportPID == targetPID {
            return true
        }

        if let targetName, let reportProcessName {
            if reportProcessName == targetName
                || reportProcessName.hasPrefix(targetName + " ")
                || reportProcessName.hasPrefix(targetName + "Helper")
                || reportProcessName.hasPrefix(targetName + ".")
            {
                return true
            }
        }

        return false
    }

    private static func buildCrashSummary(
        processName: String?,
        exceptionType: String?,
        signal: String?,
        terminationReason: String?
    ) -> String {
        let prefix = processName ?? "Process"
        var detailParts: [String] = []
        if let exceptionType {
            if let signal {
                detailParts.append("\(exceptionType) (\(signal))")
            } else {
                detailParts.append(exceptionType)
            }
        } else if let signal {
            detailParts.append(signal)
        }
        if let terminationReason {
            detailParts.append(terminationReason)
        }
        if detailParts.isEmpty {
            return "\(prefix) crashed"
        }
        return "\(prefix): \(detailParts.joined(separator: " - "))"
    }

    private static func buildCrashExcerpt(
        payload: [String: Any],
        terminationDict: [String: Any]?
    ) -> String? {
        var sections: [String] = []

        if let reasons = terminationDict?["reasons"] as? [String] {
            let nonEmpty = reasons.filter { !$0.isEmpty }
            if !nonEmpty.isEmpty {
                sections.append("Termination: " + nonEmpty.joined(separator: "; "))
            }
        } else if let indicator = nonEmptyString(terminationDict?["indicator"]) {
            let ns = nonEmptyString(terminationDict?["namespace"]) ?? ""
            sections.append(ns.isEmpty ? "Termination: \(indicator)" : "Termination: \(ns) \(indicator)")
        }

        if let asiDict = payload["asi"] as? [String: Any], !asiDict.isEmpty {
            var asiLines: [String] = []
            for key in asiDict.keys.sorted() {
                if let values = asiDict[key] as? [String] {
                    for line in values where !line.isEmpty {
                        asiLines.append("\(key): \(line)")
                    }
                } else if let value = asiDict[key] as? String, !value.isEmpty {
                    asiLines.append("\(key): \(value)")
                }
            }
            if !asiLines.isEmpty {
                sections.append("ASI:\n" + asiLines.joined(separator: "\n"))
            }
        } else if let asiList = payload["asi"] as? [String] {
            let nonEmpty = asiList.filter { !$0.isEmpty }
            if !nonEmpty.isEmpty {
                sections.append("ASI:\n" + nonEmpty.joined(separator: "\n"))
            }
        }

        if let asiBacktrace = payload["asiBacktrace"] as? [String], !asiBacktrace.isEmpty {
            sections.append("ASI Backtrace:\n" + asiBacktrace.prefix(15).joined(separator: "\n"))
        }

        let usedImages = payload["usedImages"] as? [[String: Any]] ?? []
        let imageNames: [String] = usedImages.map { image in
            if let name = nonEmptyString(image["name"]) { return name }
            if let path = nonEmptyString(image["path"]) {
                return URL(fileURLWithPath: path).lastPathComponent
            }
            return "???"
        }

        if let lastExc = payload["lastExceptionBacktrace"] as? [[String: Any]], !lastExc.isEmpty {
            let frames = formatFrames(lastExc.prefix(20), imageNames: imageNames)
            if !frames.isEmpty {
                sections.append("Last Exception Backtrace:\n" + frames.joined(separator: "\n"))
            }
        }

        if let threads = payload["threads"] as? [[String: Any]], !threads.isEmpty {
            let crashedThread: [String: Any]? = {
                if let idx = intValue(payload["faultingThread"]), threads.indices.contains(idx) {
                    return threads[idx]
                }
                return threads.first { ($0["triggered"] as? Bool) == true }
            }()
            if let crashedThread, let rawFrames = crashedThread["frames"] as? [[String: Any]], !rawFrames.isEmpty {
                let queue = nonEmptyString(crashedThread["queue"])
                let header = queue.map { "Crashed Thread (\($0)):" } ?? "Crashed Thread:"
                let frames = formatFrames(rawFrames.prefix(25), imageNames: imageNames)
                if !frames.isEmpty {
                    sections.append(header + "\n" + frames.joined(separator: "\n"))
                }
            }
        }

        guard !sections.isEmpty else { return nil }
        return capString(sections.joined(separator: "\n\n"), maxChars: maxExcerptChars)
    }

    private static func formatFrames(
        _ frames: ArraySlice<[String: Any]>,
        imageNames: [String]
    ) -> [String] {
        frames.enumerated().map { idx, frame in
            let imageName: String = {
                if let imageIdx = intValue(frame["imageIndex"]), imageNames.indices.contains(imageIdx) {
                    return imageNames[imageIdx]
                }
                return "???"
            }()
            if let symbol = nonEmptyString(frame["symbol"]) {
                var detail = "\(idx) \(imageName) \(symbol)"
                if let loc = intValue(frame["symbolLocation"]) {
                    detail += " + \(loc)"
                }
                if let file = nonEmptyString(frame["sourceFile"]) {
                    if let line = intValue(frame["sourceLine"]) {
                        detail += " (\(file):\(line))"
                    } else {
                        detail += " (\(file))"
                    }
                }
                return detail
            }
            if let offset = intValue(frame["imageOffset"]) {
                return "\(idx) \(imageName) + 0x\(String(offset, radix: 16))"
            }
            return "\(idx) \(imageName)"
        }
    }

    private static func splitIpsDocuments(_ data: Data) -> (header: [String: Any], payload: [String: Any])? {
        guard !data.isEmpty else { return nil }
        var start = data.startIndex
        while start < data.endIndex,
              data[start] == 0x20 || data[start] == 0x09 || data[start] == 0x0a || data[start] == 0x0d
        {
            start = data.index(after: start)
        }
        guard start < data.endIndex else { return nil }
        let slice = data[start...]

        if let newlineIdx = slice.firstIndex(of: 0x0a) {
            let firstLineData = Data(slice[..<newlineIdx])
            let remainderStart = slice.index(after: newlineIdx)
            let remainderData = Data(slice[remainderStart...])
            if let header = (try? JSONSerialization.jsonObject(with: firstLineData)) as? [String: Any],
               !remainderData.isEmpty,
               let payload = (try? JSONSerialization.jsonObject(with: remainderData)) as? [String: Any]
            {
                return (header, payload)
            }
        }

        if let single = (try? JSONSerialization.jsonObject(with: Data(slice))) as? [String: Any] {
            return ([:], single)
        }
        return nil
    }

    private static func isIpsFilename(_ name: String) -> Bool {
        name.hasSuffix(".ips") || name.hasSuffix(".ips.synced")
    }

    private static func isDiagnosticReportFilename(_ name: String) -> Bool {
        isIpsFilename(name) || name.hasSuffix(".crash")
    }

    private static func isSampleThreadHeaderLine(_ line: String) -> Bool {
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty, trimmed.first?.isNumber == true else { return false }
        let parts = trimmed.split(separator: " ", maxSplits: 2, omittingEmptySubsequences: true)
        guard parts.count >= 2 else { return false }
        return parts[0].allSatisfy(\.isNumber) && parts[1].hasPrefix("Thread_")
    }

    private static func deriveBundleIdentifier(fromExecutablePath executablePath: String) -> String? {
        guard !executablePath.isEmpty else { return nil }
        var url = URL(fileURLWithPath: executablePath).standardizedFileURL
        while url.pathComponents.count > 1 {
            if url.pathExtension == "app" {
                let infoURL = url.appendingPathComponent("Contents/Info.plist")
                if let data = try? Data(contentsOf: infoURL),
                   let plist = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any],
                   let bundleId = nonEmptyString(plist["CFBundleIdentifier"])
                {
                    return bundleId
                }
                return nil
            }
            url.deleteLastPathComponent()
        }
        return nil
    }

    private static func nonEmptyString(_ value: Any?) -> String? {
        guard let str = value as? String else { return nil }
        let trimmed = str.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }

    private static func intValue(_ value: Any?) -> Int? {
        guard let number = value as? NSNumber else { return nil }
        if CFGetTypeID(number) == CFBooleanGetTypeID() { return nil }
        return number.intValue
    }

    private static func capString(_ text: String, maxChars: Int) -> String {
        guard text.count > maxChars else { return text }
        guard maxChars > 3 else { return String(text.prefix(max(0, maxChars))) }
        return String(text.prefix(maxChars - 3)) + "..."
    }

    private static func makeWakePipe() -> (readFD: Int32, writeFD: Int32) {
        var fds: [Int32] = [-1, -1]
        guard Darwin.pipe(&fds) == 0 else { return (-1, -1) }
        _ = Darwin.fcntl(fds[0], F_SETFD, FD_CLOEXEC)
        _ = Darwin.fcntl(fds[1], F_SETFD, FD_CLOEXEC)
        return (fds[0], fds[1])
    }

    private static func posixWriteAll(fd: Int32, bytes: [UInt8], count: Int) {
        guard fd >= 0, count > 0 else { return }
        bytes.withUnsafeBufferPointer { raw in
            guard let base = raw.baseAddress else { return }
            var written = 0
            while written < count {
                let n = Darwin.write(fd, base.advanced(by: written), count - written)
                if n > 0 {
                    written += n
                } else if n < 0 && Darwin.errno == EINTR {
                    continue
                } else {
                    break
                }
            }
        }
    }
}
#endif
