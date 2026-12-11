import BombadilDriver
import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

/// A structured crash or fatal termination event observed for the target iOS app.
public struct IOSCrashEvent: Equatable, Sendable {
    public let source: String
    public let process: String
    public let pid: Int?
    public let signal: String?
    public let exception: String?
    public let timestamp: String?
    public let excerpt: String?

    public init(
        source: String,
        process: String,
        pid: Int? = nil,
        signal: String? = nil,
        exception: String? = nil,
        timestamp: String? = nil,
        excerpt: String? = nil
    ) {
        self.source = source
        self.process = process
        self.pid = pid
        self.signal = signal
        self.exception = exception
        self.timestamp = timestamp
        self.excerpt = excerpt
    }

    public func toJSONValue() -> JSONValue {
        [
            "source": .string(source),
            "process": .string(process),
            "pid": pid.map(JSONValue.int) ?? .null,
            "signal": signal.map(JSONValue.string) ?? .null,
            "exception": exception.map(JSONValue.string) ?? .null,
            "timestamp": timestamp.map(JSONValue.string) ?? .null,
            "excerpt": excerpt.map(JSONValue.string) ?? .null,
        ]
    }
}

/// A structured main-thread hang / unresponsiveness event observed for the target iOS app.
public struct IOSHangEvent: Equatable, Sendable {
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

    public func toJSONValue() -> JSONValue {
        [
            "source": .string(source),
            "durationMs": .int(durationMs),
            "recovered": .bool(recovered),
            "sample": sample.map(JSONValue.string) ?? .null,
        ]
    }
}

/// Active system or application alert metadata observed via WebDriverAgent.
public struct IOSAlertInfo: Equatable, Sendable {
    public let text: String
    public let buttons: [String]

    public init(text: String, buttons: [String]) {
        self.text = text
        self.buttons = buttons
    }

    public func toJSONValue() -> JSONValue {
        [
            "text": .string(text),
            "buttons": .array(buttons.map(JSONValue.string)),
        ]
    }
}

/// Black-box Simulator-native OS oracles for `IOSDriver`:
/// - Background `xcrun simctl spawn <udid> log stream` filtered reader (0 ms/step hot path)
/// - On-demand `.ips` DiagnosticReports crash & Jetsam parser (baselined at `start()`)
/// - On-demand `sample <pid> 1 -mayDie` main-thread hang stack capture
internal final class IOSOracles: @unchecked Sendable {
    static let maxLogLinesPerStep = 20
    static let maxLogLineLength = 512
    static let maxExcerptChars = 4096
    private static let maxIpsFileBytes = 16 * 1024 * 1024
    private static let maxSampleReadBytes = 512 * 1024
    private static let maxStreamLineBytes = 64 * 1024
    private static let incompleteIpsGraceSeconds: TimeInterval = 3.0

    private let bundleIdentifier: String
    private let simulatorUDID: String?
    private let crashReportDirs: [URL]

    private let lock = NSLock()
    private var logQueue: [String] = []
    private var fatalLogObserved = false
    private var seenReportPaths: Set<String> = []
    private var observedTargetPID: Int?
    private var closing = false
    private var cancelled = false

    #if os(macOS)
    private var logProcess: Process?
    private var logReaderDone: DispatchSemaphore?
    private var activeSampleProcess: Process?
    #endif

    init(bundleIdentifier: String, simulatorUDID: String?, crashReportDirs: [URL]? = nil) {
        self.bundleIdentifier = bundleIdentifier
        let trimmedUDID = simulatorUDID?.trimmingCharacters(in: .whitespacesAndNewlines)
        self.simulatorUDID = (trimmedUDID?.isEmpty == false) ? trimmedUDID : nil
        if let crashReportDirs {
            self.crashReportDirs = crashReportDirs
        } else {
            let home = FileManager.default.homeDirectoryForCurrentUser
            var dirs = [
                home.appendingPathComponent("Library/Logs/DiagnosticReports", isDirectory: true),
                URL(fileURLWithPath: "/Library/Logs/DiagnosticReports", isDirectory: true),
            ]
            if let udid = self.simulatorUDID {
                dirs.append(
                    home.appendingPathComponent(
                        "Library/Developer/CoreSimulator/Devices/\(udid)/data/Library/Logs/CrashReporter",
                        isDirectory: true
                    )
                )
            }
            self.crashReportDirs = dirs
        }
    }

    deinit {
        stop()
    }

    func start() {
        stop()
        lock.lock()
        closing = false
        cancelled = false
        logQueue.removeAll(keepingCapacity: true)
        fatalLogObserved = false
        seenReportPaths.removeAll(keepingCapacity: true)
        observedTargetPID = nil
        lock.unlock()

        baselineExistingReports()
        #if os(macOS)
        if let udid = simulatorUDID {
            startLogStream(udid: udid)
        }
        #endif
    }

    func setTargetPID(_ pid: Int?) {
        lock.lock()
        observedTargetPID = (pid ?? 0) > 0 ? pid : nil
        lock.unlock()
    }

    func drainLogErrors() -> [String] {
        lock.lock()
        defer { lock.unlock() }
        guard !logQueue.isEmpty else { return [] }
        let drained = logQueue
        logQueue.removeAll(keepingCapacity: true)
        return drained
    }

    func consumeFatalLogSignal() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let wasFatal = fatalLogObserved
        fatalLogObserved = false
        return wasFatal
    }

    func collectNewCrashes(pid: Int? = nil) -> [IOSCrashEvent] {
        lock.lock()
        if cancelled {
            lock.unlock()
            return []
        }
        if let pid, pid > 0 {
            observedTargetPID = pid
        }
        let effectivePid = (pid ?? 0) > 0 ? pid : observedTargetPID
        let seenSnapshot = seenReportPaths
        lock.unlock()

        var newlySeen: [String] = []
        var crashes: [IOSCrashEvent] = []
        let fm = FileManager.default
        let now = Date()

        for dir in crashReportDirs {
            guard let urls = try? fm.contentsOfDirectory(
                at: dir,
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

                guard Self.splitIpsDocuments(data) != nil else {
                    // ReportCrash may still be flushing a brand-new file; retry on the next check
                    // if it was just modified, otherwise mark seen so corrupt files aren't re-parsed.
                    if let mtime = values?.contentModificationDate,
                       now.timeIntervalSince(mtime) >= Self.incompleteIpsGraceSeconds
                    {
                        newlySeen.append(canonicalPath)
                    }
                    continue
                }

                newlySeen.append(canonicalPath)
                if let crash = Self.parseIpsReport(data: data, bundleIdentifier: bundleIdentifier, pid: effectivePid) {
                    crashes.append(crash)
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

    func sampleProcess(pid: Int) -> String? {
        #if os(macOS)
        guard pid > 0 else { return nil }
        lock.lock()
        let blocked = cancelled || closing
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
        if cancelled || closing {
            lock.unlock()
            Self.terminateProcess(proc, graceMs: 100)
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
                let n = Self.posixRead(fd: fd, buffer: &buf, count: buf.count)
                if n > 0 {
                    if totalRead < Self.maxSampleReadBytes {
                        let take = min(n, Self.maxSampleReadBytes - totalRead)
                        buffer.append(buf, count: take)
                        totalRead += take
                    }
                } else if n == 0 {
                    break
                } else if Self.posixErrno() == EINTR {
                    continue
                } else {
                    break
                }
            }
        }
        readerThread.name = "bombadil-ios.sample-reader"
        readerThread.start()

        let finished = procDone.wait(timeout: .now() + 3.5) == .success
        if !finished {
            Self.terminateProcess(proc, graceMs: 200)
        }

        lock.lock()
        if activeSampleProcess === proc {
            activeSampleProcess = nil
        }
        lock.unlock()

        _ = readerDone.wait(timeout: .now() + 0.5)
        let rawText = buffer.string()
        return Self.extractSampleExcerpt(from: rawText, maxChars: Self.maxExcerptChars)
        #else
        _ = pid
        return nil
        #endif
    }

    func cancel() {
        #if os(macOS)
        lock.lock()
        cancelled = true
        let proc = logProcess
        logProcess = nil
        let sampleProc = activeSampleProcess
        activeSampleProcess = nil
        lock.unlock()

        if let sampleProc {
            Self.killProcessImmediately(sampleProc)
        }
        if let proc {
            // `simctl spawn` launches `log stream` under `launchd_sim`; SIGTERM lets `simctl`
            // tear down the simulator-side child cleanly instead of orphaning it on SIGKILL.
            Self.terminateProcess(proc, graceMs: 150)
        }
        #else
        lock.lock()
        cancelled = true
        lock.unlock()
        #endif
    }

    func stop() {
        #if os(macOS)
        lock.lock()
        closing = true
        let proc = logProcess
        logProcess = nil
        let readerDone = logReaderDone
        logReaderDone = nil
        let sampleProc = activeSampleProcess
        activeSampleProcess = nil
        logQueue.removeAll(keepingCapacity: false)
        fatalLogObserved = false
        seenReportPaths.removeAll(keepingCapacity: false)
        observedTargetPID = nil
        lock.unlock()

        if let sampleProc {
            Self.killProcessImmediately(sampleProc)
        }
        if let proc {
            Self.terminateProcess(proc, graceMs: 500)
        }
        _ = readerDone?.wait(timeout: .now() + 0.5)
        #else
        lock.lock()
        closing = true
        logQueue.removeAll(keepingCapacity: false)
        fatalLogObserved = false
        seenReportPaths.removeAll(keepingCapacity: false)
        observedTargetPID = nil
        lock.unlock()
        #endif
    }

    // MARK: - Log Stream Ingestion

    func ingestLogStreamLine(_ rawLine: String) {
        let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("{"), let data = trimmed.data(using: .utf8) else { return }
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return }

        guard let rawMessage = obj["eventMessage"] as? String else { return }
        let message = rawMessage.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !message.isEmpty else { return }

        let messageType = ((obj["messageType"] as? String) ?? "default").lowercased()
        let processPath = (obj["processImagePath"] as? String) ?? ""
        let processName = processPath.isEmpty
            ? ((obj["process"] as? String) ?? "")
            : URL(fileURLWithPath: processPath).lastPathComponent
        let processID = (obj["processID"] as? NSNumber)?.intValue
        let subsystem = (obj["subsystem"] as? String) ?? ""

        lock.lock()
        let knownPID = observedTargetPID
        lock.unlock()

        let classification = Self.classifyLogEntry(
            bundleIdentifier: bundleIdentifier,
            knownTargetPID: knownPID,
            processName: processName,
            processPath: processPath,
            processID: processID,
            subsystem: subsystem,
            messageType: messageType,
            message: message
        )
        guard classification.record || classification.fatal else { return }

        let singleLineMessage = message
            .replacingOccurrences(of: "\r\n", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\r", with: " ")
        let procTag: String
        if let processID, !processName.isEmpty {
            procTag = "\(processName)(\(processID))"
        } else if !processName.isEmpty {
            procTag = processName
        } else {
            procTag = "unknown"
        }
        let formatted = "[\(messageType) \(procTag)] \(singleLineMessage)"
        let bounded = formatted.count > Self.maxLogLineLength
            ? String(formatted.prefix(Self.maxLogLineLength))
            : formatted

        lock.lock()
        if classification.fatal {
            fatalLogObserved = true
        }
        if !closing && !cancelled && logQueue.count < Self.maxLogLinesPerStep {
            logQueue.append(bounded)
        }
        lock.unlock()
    }

    static func buildLogStreamPredicate(bundleIdentifier: String) -> String {
        let escaped = bundleIdentifier
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\"", with: "\\\"")
        return [
            "messageType == fault",
            "subsystem == \"\(escaped)\"",
            "subsystem BEGINSWITH \"\(escaped).\"",
            "eventMessage CONTAINS \"Fatal error:\"",
            "eventMessage CONTAINS \"Precondition failed:\"",
            "eventMessage CONTAINS \"Assertion failed:\"",
            "eventMessage CONTAINS \"Terminating app due to uncaught exception\"",
            "eventMessage CONTAINS \"panicked at\"",
            "eventMessage CONTAINS \"Main Thread Checker:\"",
            "(process IN {\"runningboardd\", \"SpringBoard\", \"ReportCrash\", \"assertiond\"} AND eventMessage CONTAINS \"\(escaped)\")",
        ].joined(separator: " OR ")
    }

    private struct LogClassification {
        let record: Bool
        let fatal: Bool
    }

    private static let lifecycleDaemons: Set<String> = [
        "runningboardd", "SpringBoard", "ReportCrash", "assertiond", "backboardd",
    ]

    private static let fatalMessageMarkers: [String] = [
        "Fatal error:",
        "Precondition failed:",
        "Assertion failed:",
        "Terminating app due to uncaught exception",
        "panicked at",
        "EXC_BAD_ACCESS",
        "EXC_CRASH",
        "SIGABRT",
        "SIGSEGV",
        "SIGTRAP",
        "SIGBUS",
        "0x8badf00d",
    ]

    private static let runtimeWarningMarkers: [String] = [
        "Main Thread Checker:",
        "Thread Performance Checker:",
        "AttributeGraph:",
        "Publishing changes from within view updates",
    ]

    private static let daemonCrashKeywords: [String] = [
        "crash", "terminat", "jetsam", "watchdog", "0x8badf00d",
        "signal", "abort", "killed", "saved crash", "formulating fatal", ".ips",
    ]

    private static func classifyLogEntry(
        bundleIdentifier: String,
        knownTargetPID: Int?,
        processName: String,
        processPath: String,
        processID: Int?,
        subsystem: String,
        messageType: String,
        message: String
    ) -> LogClassification {
        let isDaemon = lifecycleDaemons.contains(processName)
        let mentionsBundle = !bundleIdentifier.isEmpty && message.contains(bundleIdentifier)
        let isTargetProcess: Bool = {
            if let knownTargetPID, let processID {
                if processID == knownTargetPID { return true }
            }
            if !bundleIdentifier.isEmpty {
                if subsystem == bundleIdentifier || subsystem.hasPrefix("\(bundleIdentifier).") {
                    return true
                }
                if processPath.contains(bundleIdentifier) {
                    return true
                }
            }
            if knownTargetPID == nil
                && processPath.contains("/Containers/Bundle/Application/")
                && !processPath.contains("WebDriverAgent")
                && !processName.contains("WebDriverAgent")
            {
                return true
            }
            return false
        }()

        let hasFatalMarker = fatalMessageMarkers.contains { message.contains($0) }
        let hasRuntimeWarning = runtimeWarningMarkers.contains { message.contains($0) }

        if isDaemon {
            guard mentionsBundle else { return LogClassification(record: false, fatal: false) }
            let lower = message.lowercased()
            let isCrashDaemonEvent = processName == "ReportCrash"
                || hasFatalMarker
                || daemonCrashKeywords.contains { lower.contains($0) }
            if isCrashDaemonEvent {
                return LogClassification(record: true, fatal: true)
            }
            if messageType == "fault" || messageType == "error" {
                return LogClassification(record: true, fatal: false)
            }
            return LogClassification(record: false, fatal: false)
        }

        if hasFatalMarker && (isTargetProcess || mentionsBundle) {
            return LogClassification(record: true, fatal: true)
        }
        if hasRuntimeWarning && (isTargetProcess || mentionsBundle) {
            return LogClassification(record: true, fatal: false)
        }
        if isTargetProcess && (messageType == "fault" || messageType == "error") {
            return LogClassification(record: true, fatal: false)
        }
        if mentionsBundle && messageType == "fault" {
            return LogClassification(record: true, fatal: false)
        }
        return LogClassification(record: false, fatal: false)
    }

    // MARK: - .ips DiagnosticReports Parsing

    /// Parses an Apple `.ips` v2 crash or Jetsam report if it belongs to `bundleIdentifier` (or `pid`).
    static func parseIpsReport(data: Data, bundleIdentifier: String, pid: Int? = nil) -> IOSCrashEvent? {
        guard let (header, payload) = splitIpsDocuments(data) else { return nil }

        let bugType = (payload["bug_type"] as? String)
            ?? (header["bug_type"] as? String)
            ?? (payload["bug_type"] as? NSNumber)?.stringValue
            ?? (header["bug_type"] as? NSNumber)?.stringValue

        let bundleInfo = payload["bundleInfo"] as? [String: Any]
        let payloadBundleID = bundleInfo?["CFBundleIdentifier"] as? String
        let headerBundleID = header["bundleID"] as? String
        let reportBundleID = payloadBundleID ?? headerBundleID
        let reportPid = (payload["pid"] as? NSNumber)?.intValue
        let timestamp = (payload["captureTime"] as? String) ?? (header["timestamp"] as? String)

        // Handle JetsamEvent reports (`bug_type == "298"` or `processes` array without standard `procName`).
        if bugType == "298" || (payload["procName"] == nil && payload["processes"] is [[String: Any]]) {
            return parseJetsamReport(
                header: header,
                payload: payload,
                bundleIdentifier: bundleIdentifier,
                pid: pid,
                timestamp: timestamp
            )
        }

        // Match strictly on bundleIdentifier when the report carries one; fall back to PID only when
        // no conflicting bundle identifier is present.
        if let reportBundleID, !reportBundleID.isEmpty {
            guard reportBundleID == bundleIdentifier else { return nil }
        } else if let expectedPid = pid, let actualPid = reportPid {
            guard actualPid == expectedPid else { return nil }
        } else {
            return nil
        }

        let procName = (payload["procName"] as? String)
            ?? (header["app_name"] as? String)
            ?? (header["name"] as? String)
            ?? bundleIdentifier

        let exceptionDict = payload["exception"] as? [String: Any]
        let terminationDict = payload["termination"] as? [String: Any]

        let signal = (exceptionDict?["signal"] as? String)
            ?? (terminationDict?["signal"] as? String)
            ?? (terminationDict?["indicator"] as? String)
            ?? (terminationDict?["namespace"] as? String)

        let exceptionSummary: String? = {
            if let type = exceptionDict?["type"] as? String, !type.isEmpty {
                if let subtype = exceptionDict?["subtype"] as? String, !subtype.isEmpty {
                    return "\(type): \(subtype)"
                }
                if let codes = exceptionDict?["codes"] as? String, !codes.isEmpty {
                    return "\(type) (\(codes))"
                }
                return type
            }
            if let reasons = terminationDict?["reasons"] as? [String], !reasons.isEmpty {
                return reasons.joined(separator: "; ")
            }
            if let indicator = terminationDict?["indicator"] as? String, !indicator.isEmpty {
                return indicator
            }
            return nil
        }()

        let excerpt = buildCrashExcerpt(payload: payload, terminationDict: terminationDict)
        return IOSCrashEvent(
            source: "ips",
            process: procName,
            pid: reportPid,
            signal: signal,
            exception: exceptionSummary,
            timestamp: timestamp,
            excerpt: excerpt
        )
    }

    private static func parseJetsamReport(
        header: [String: Any],
        payload: [String: Any],
        bundleIdentifier: String,
        pid: Int?,
        timestamp: String?
    ) -> IOSCrashEvent? {
        guard let processes = payload["processes"] as? [[String: Any]] else { return nil }
        for entry in processes {
            let entryBundle = (entry["bundleIdentifier"] as? String) ?? (entry["bundleID"] as? String)
            let entryPid = (entry["pid"] as? NSNumber)?.intValue
            let entryName = (entry["name"] as? String) ?? bundleIdentifier
            let reason = (entry["reason"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)

            let matches: Bool
            if let entryBundle, !entryBundle.isEmpty {
                matches = (entryBundle == bundleIdentifier)
            } else if let pid, let entryPid {
                matches = (entryPid == pid)
            } else {
                matches = false
            }
            guard matches else { continue }
            guard let reason, !reason.isEmpty else { continue }

            var lines = ["Jetsam termination: \(reason)"]
            if let rpages = (entry["rpages"] as? NSNumber)?.intValue {
                lines.append("rpages: \(rpages)")
            }
            if let states = entry["states"] as? [String], !states.isEmpty {
                lines.append("states: \(states.joined(separator: ", "))")
            }
            let excerpt = capString(lines.joined(separator: "\n"), maxChars: maxExcerptChars)
            return IOSCrashEvent(
                source: "ips",
                process: entryName,
                pid: entryPid,
                signal: "JETSAM",
                exception: "JetsamEvent: \(reason)",
                timestamp: timestamp ?? (header["timestamp"] as? String),
                excerpt: excerpt
            )
        }
        return nil
    }

    private static func buildCrashExcerpt(
        payload: [String: Any],
        terminationDict: [String: Any]?
    ) -> String? {
        var sections: [String] = []

        if let reasons = terminationDict?["reasons"] as? [String], !reasons.isEmpty {
            sections.append("Termination: " + reasons.joined(separator: "; "))
        } else if let indicator = terminationDict?["indicator"] as? String, !indicator.isEmpty {
            let ns = (terminationDict?["namespace"] as? String) ?? ""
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
        } else if let asiList = payload["asi"] as? [String], !asiList.isEmpty {
            sections.append("ASI:\n" + asiList.joined(separator: "\n"))
        }

        if let asiBacktrace = payload["asiBacktrace"] as? [String], !asiBacktrace.isEmpty {
            sections.append("ASI Backtrace:\n" + asiBacktrace.prefix(15).joined(separator: "\n"))
        }

        let usedImages = payload["usedImages"] as? [[String: Any]] ?? []
        let imageNames: [String] = usedImages.map { image in
            if let name = image["name"] as? String, !name.isEmpty { return name }
            if let path = image["path"] as? String, !path.isEmpty {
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
                if let idx = (payload["faultingThread"] as? NSNumber)?.intValue,
                   threads.indices.contains(idx)
                {
                    return threads[idx]
                }
                return threads.first { ($0["triggered"] as? Bool) == true }
            }()
            if let crashedThread, let rawFrames = crashedThread["frames"] as? [[String: Any]], !rawFrames.isEmpty {
                let queue = (crashedThread["queue"] as? String)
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
                if let imageIdx = (frame["imageIndex"] as? NSNumber)?.intValue,
                   imageNames.indices.contains(imageIdx)
                {
                    return imageNames[imageIdx]
                }
                return "???"
            }()
            if let symbol = frame["symbol"] as? String, !symbol.isEmpty {
                var detail = "\(idx) \(imageName) \(symbol)"
                if let loc = (frame["symbolLocation"] as? NSNumber)?.intValue {
                    detail += " + \(loc)"
                }
                if let file = frame["sourceFile"] as? String, !file.isEmpty {
                    if let line = (frame["sourceLine"] as? NSNumber)?.intValue {
                        detail += " (\(file):\(line))"
                    } else {
                        detail += " (\(file))"
                    }
                }
                return detail
            }
            if let offset = (frame["imageOffset"] as? NSNumber)?.intValue {
                return "\(idx) \(imageName) + 0x\(String(offset, radix: 16))"
            }
            return "\(idx) \(imageName)"
        }
    }

    /// Splits a standard 2-document `.ips` file (`{header}\n{payload}`) or parses a single JSON payload.
    private static func splitIpsDocuments(_ data: Data) -> (header: [String: Any], payload: [String: Any])? {
        guard !data.isEmpty else { return nil }
        // Trim leading whitespace/newlines.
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

    // MARK: - Sample Excerpt Extraction

    static func extractSampleExcerpt(from rawOutput: String, maxChars: Int = maxExcerptChars) -> String? {
        let trimmed = rawOutput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        if let callGraphRange = trimmed.range(of: "Call graph:") {
            let prefixLines = trimmed[..<callGraphRange.lowerBound]
                .split(separator: "\n", omittingEmptySubsequences: true)
                .filter { line in
                    line.hasPrefix("Process:") || line.hasPrefix("Path:") || line.hasPrefix("Date/Time:")
                }
                .prefix(3)
                .map(String.init)
            let callGraph = String(trimmed[callGraphRange.lowerBound...])
            let combined = prefixLines.isEmpty
                ? callGraph
                : prefixLines.joined(separator: "\n") + "\n\n" + callGraph
            return capString(combined, maxChars: maxChars)
        }
        return capString(trimmed, maxChars: maxChars)
    }

    private static func capString(_ text: String, maxChars: Int) -> String {
        guard text.count > maxChars else { return text }
        guard maxChars > 3 else { return String(text.prefix(maxChars)) }
        return String(text.prefix(maxChars - 3)) + "..."
    }

    // MARK: - Baseline & Subprocess Management

    private func baselineExistingReports() {
        var baseline: Set<String> = []
        let fm = FileManager.default
        for dir in crashReportDirs {
            guard let urls = try? fm.contentsOfDirectory(
                at: dir,
                includingPropertiesForKeys: nil,
                options: [.skipsHiddenFiles]
            ) else { continue }
            for url in urls where Self.isIpsFilename(url.lastPathComponent) {
                baseline.insert(url.standardizedFileURL.path)
            }
        }
        lock.lock()
        seenReportPaths = baseline
        lock.unlock()
    }

    #if os(macOS)
    private func startLogStream(udid: String) {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/xcrun")
        proc.arguments = [
            "simctl", "spawn", udid, "log", "stream",
            "--style", "ndjson",
            "--level", "default",
            "--predicate", Self.buildLogStreamPredicate(bundleIdentifier: bundleIdentifier),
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
        // Close the parent's write end immediately so EOF is delivered as soon as the child exits.
        try? stdoutPipe.fileHandleForWriting.close()

        let readerDone = DispatchSemaphore(value: 0)
        lock.lock()
        if closing || cancelled {
            lock.unlock()
            Self.terminateProcess(proc, graceMs: 100)
            try? stdoutPipe.fileHandleForReading.close()
            return
        }
        logProcess = proc
        logReaderDone = readerDone
        lock.unlock()

        let readHandle = stdoutPipe.fileHandleForReading
        let thread = Thread { [weak self] in
            defer {
                try? readHandle.close()
                readerDone.signal()
            }
            let fd = readHandle.fileDescriptor
            var chunk = [UInt8](repeating: 0, count: 4096)
            var lineBuf = Data()
            lineBuf.reserveCapacity(4096)
            var discardingOversized = false

            while true {
                let n = Self.posixRead(fd: fd, buffer: &chunk, count: chunk.count)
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
                                        self?.ingestLogStreamLine(line)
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
                        self?.ingestLogStreamLine(line)
                    }
                    break
                } else if Self.posixErrno() == EINTR {
                    continue
                } else {
                    break
                }
            }
        }
        thread.name = "bombadil-ios.log-stream"
        thread.start()
    }

    private static func terminateProcess(_ proc: Process, graceMs: Int) {
        guard proc.isRunning else { return }
        proc.terminate()
        let deadline = Date().addingTimeInterval(Double(graceMs) / 1000.0)
        while proc.isRunning && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.02)
        }
        if proc.isRunning {
            killProcessImmediately(proc)
        }
    }

    private static func killProcessImmediately(_ proc: Process) {
        let pid = proc.processIdentifier
        if pid > 0 && proc.isRunning {
            posixKill(pid: pid, sig: SIGKILL)
        }
    }
    #endif

    private static func posixRead(fd: Int32, buffer: UnsafeMutablePointer<UInt8>, count: Int) -> Int {
        #if canImport(Darwin)
        return Darwin.read(fd, buffer, count)
        #elseif canImport(Glibc)
        return Glibc.read(fd, buffer, count)
        #else
        return 0
        #endif
    }

    private static func posixErrno() -> Int32 {
        #if canImport(Darwin)
        return Darwin.errno
        #elseif canImport(Glibc)
        return Glibc.errno
        #else
        return 0
        #endif
    }

    private static func posixKill(pid: Int32, sig: Int32) {
        #if canImport(Darwin)
        _ = Darwin.kill(pid, sig)
        #elseif canImport(Glibc)
        _ = Glibc.kill(pid, sig)
        #endif
    }
}
