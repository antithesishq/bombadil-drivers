#if os(macOS)
import ApplicationServices
import BombadilDriver
import Darwin
import Foundation
import XCTest

@testable import BombadilMacOS

final class MacOSOraclesTests: XCTestCase {
    private func makeTempDir() throws -> URL {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("bombadil-macos-oracles-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    private func sampleCrashIpsData(
        bundleID: String? = "com.example.demo",
        procName: String = "DemoApp",
        pid: Int = 4242,
        includeHeader: Bool = true,
        exceptionSignal: String? = "SIGABRT",
        terminationSignal: String? = nil,
        terminationNamespace: String = "SIGNAL",
        terminationCode: Int = 6,
        asiMessage: String = "MainView.swift:42: Fatal error: Unexpectedly found nil",
        extraFrames: Int = 0
    ) -> Data {
        var frames: [[String: Any]] = [
            [
                "imageIndex": 0,
                "symbol": "MainView.submit()",
                "symbolLocation": 128,
                "sourceFile": "MainView.swift",
                "sourceLine": 42,
            ],
            [
                "imageIndex": 1,
                "symbol": "abort",
                "symbolLocation": 16,
            ],
        ]
        for i in 0..<extraFrames {
            frames.append([
                "imageIndex": 0,
                "symbol": "deepFrame_\(i)_\(String(repeating: "x", count: 80))",
                "symbolLocation": i * 4,
            ])
        }

        var exceptionDict: [String: Any] = [
            "type": "EXC_CRASH",
            "subtype": "KERN_INVALID_ADDRESS at 0x0",
        ]
        if let exceptionSignal {
            exceptionDict["signal"] = exceptionSignal
        }

        var terminationDict: [String: Any] = [
            "namespace": terminationNamespace,
            "code": terminationCode,
            "indicator": "Abort trap: 6",
            "reasons": ["Namespace SIGNAL, Code 6 Abort trap: 6"],
        ]
        if let terminationSignal {
            terminationDict["signal"] = terminationSignal
        }

        var payload: [String: Any] = [
            "procName": procName,
            "pid": pid,
            "captureTime": "2026-12-11 19:00:00.1234 +0000",
            "bug_type": "309",
            "exception": exceptionDict,
            "termination": terminationDict,
            "asi": [
                "libswiftCore.dylib": [asiMessage],
            ],
            "lastExceptionBacktrace": [
                ["imageIndex": 1, "symbol": "__exceptionPreprocess", "symbolLocation": 164],
            ],
            "faultingThread": 0,
            "threads": [
                [
                    "triggered": true,
                    "queue": "com.apple.main-thread",
                    "frames": frames,
                ],
            ],
            "usedImages": [
                ["name": procName, "path": "/Applications/\(procName).app/Contents/MacOS/\(procName)"],
                ["name": "libsystem_c.dylib", "path": "/usr/lib/system/libsystem_c.dylib"],
            ],
        ]
        if let bundleID {
            payload["bundleInfo"] = ["CFBundleIdentifier": bundleID]
        }

        let payloadData = try! JSONSerialization.data(withJSONObject: payload, options: [.prettyPrinted])
        guard includeHeader else {
            return payloadData
        }

        var headerDict: [String: Any] = [
            "app_name": procName,
            "timestamp": "2026-12-11 19:00:00.00 +0000",
            "bug_type": "309",
        ]
        if let bundleID {
            headerDict["bundleID"] = bundleID
        }
        let headerData = try! JSONSerialization.data(withJSONObject: headerDict, options: [])
        var combined = Data()
        combined.append(headerData)
        combined.append(0x0a)
        combined.append(payloadData)
        return combined
    }

    // MARK: - .ips Parsing

    func testParseIpsV2CrashWithExceptionSignal() {
        let data = sampleCrashIpsData()
        guard let event = MacOSOracles.parseIpsData(
            data,
            path: "/tmp/DemoApp-2026-12-11.ips",
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        ) else {
            return XCTFail("expected parsed MacOSCrashEvent")
        }

        XCTAssertEqual(event.source, "ips")
        XCTAssertEqual(event.processName, "DemoApp")
        XCTAssertEqual(event.pid, 4242)
        XCTAssertEqual(event.signal, "SIGABRT")
        XCTAssertEqual(event.exceptionType, "EXC_CRASH")
        XCTAssertEqual(event.exceptionSubtype, "KERN_INVALID_ADDRESS at 0x0")
        XCTAssertEqual(event.terminationReason, "Namespace SIGNAL, Code 6 Abort trap: 6")
        XCTAssertEqual(event.reportPath, "/tmp/DemoApp-2026-12-11.ips")
        XCTAssertTrue(event.summary.contains("DemoApp"))
        XCTAssertTrue(event.summary.contains("SIGABRT"))

        let excerpt = event.excerpt ?? ""
        XCTAssertTrue(excerpt.contains("Abort trap: 6"))
        XCTAssertTrue(excerpt.contains("Fatal error: Unexpectedly found nil"))
        XCTAssertTrue(excerpt.contains("__exceptionPreprocess"))
        XCTAssertTrue(excerpt.contains("DemoApp MainView.submit() + 128 (MainView.swift:42)"))
    }

    func testParseIpsSingleJSONAndTerminationSignalFallback() {
        let data = sampleCrashIpsData(
            includeHeader: false,
            exceptionSignal: nil,
            terminationSignal: "SIGSEGV"
        )
        guard let event = MacOSOracles.parseIpsData(
            data,
            path: nil,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        ) else {
            return XCTFail("expected parsed MacOSCrashEvent for single-JSON format")
        }
        XCTAssertEqual(event.signal, "SIGSEGV")

        // Also test fallback to termination.namespace == "SIGNAL" + termination.code.
        let codeFallbackData = sampleCrashIpsData(
            includeHeader: true,
            exceptionSignal: nil,
            terminationSignal: nil,
            terminationNamespace: "SIGNAL",
            terminationCode: Int(SIGBUS)
        )
        let codeEvent = MacOSOracles.parseIpsData(
            codeFallbackData,
            path: nil,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        )
        XCTAssertEqual(codeEvent?.signal, "SIGBUS")
    }

    func testParseIpsJetsamReportMatchesKilledTarget() {
        let header = #"{"bug_type":"298","timestamp":"2026-12-11 19:05:00.00 +0000"}"#
        let payload: [String: Any] = [
            "bug_type": "298",
            "processes": [
                ["name": "WindowServer", "pid": 100, "bundleIdentifier": "com.apple.WindowServer"],
                [
                    "name": "DemoApp",
                    "pid": 5150,
                    "bundleIdentifier": "com.example.demo",
                    "reason": "per-process-limit",
                    "rpages": 81920,
                    "states": ["frontmost"],
                ],
            ],
        ]
        let payloadData = try! JSONSerialization.data(withJSONObject: payload)
        var data = Data((header + "\n").utf8)
        data.append(payloadData)

        guard let event = MacOSOracles.parseIpsData(
            data,
            path: "/tmp/JetsamEvent.ips",
            expectedPID: 5150,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        ) else {
            return XCTFail("expected Jetsam MacOSCrashEvent")
        }
        XCTAssertEqual(event.source, "jetsam")
        XCTAssertEqual(event.processName, "DemoApp")
        XCTAssertEqual(event.pid, 5150)
        XCTAssertEqual(event.signal, "JETSAM")
        XCTAssertEqual(event.exceptionType, "JetsamEvent")
        XCTAssertEqual(event.terminationReason, "per-process-limit")
        XCTAssertTrue(event.excerpt?.contains("per-process-limit") == true)

        // Unrelated target must not match the Jetsam report.
        XCTAssertNil(MacOSOracles.parseIpsData(
            data,
            path: nil,
            expectedPID: 100,
            expectedProcessName: "WindowServer",
            expectedBundleId: "com.apple.WindowServer"
        ))
    }

    func testParseIpsMatchesHelperXPCAndFiltersUnrelatedProcesses() {
        // Helper/XPC process with matching bundleId prefix and different PID/name.
        let helperData = sampleCrashIpsData(
            bundleID: "com.example.demo.xpc-helper",
            procName: "DemoXPCHelper",
            pid: 9001
        )
        let matchedHelper = MacOSOracles.parseIpsData(
            helperData,
            path: nil,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        )
        XCTAssertNotNil(matchedHelper)
        XCTAssertEqual(matchedHelper?.processName, "DemoXPCHelper")
        XCTAssertEqual(matchedHelper?.pid, 9001)

        // Renderer process without bundleId matched by processName prefix.
        let rendererData = sampleCrashIpsData(
            bundleID: nil,
            procName: "DemoApp Helper (Renderer)",
            pid: 9002
        )
        let matchedRenderer = MacOSOracles.parseIpsData(
            rendererData,
            path: nil,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        )
        XCTAssertNotNil(matchedRenderer)
        XCTAssertEqual(matchedRenderer?.pid, 9002)

        // Unrelated app with different bundleId must NOT match even if PID collides.
        let safariData = sampleCrashIpsData(
            bundleID: "com.apple.Safari",
            procName: "Safari",
            pid: 4242
        )
        XCTAssertNil(MacOSOracles.parseIpsData(
            safariData,
            path: nil,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        ))

        // Report without bundleId and non-matching PID/processName must NOT match.
        let otherNoBundle = sampleCrashIpsData(
            bundleID: nil,
            procName: "UnrelatedDaemon",
            pid: 7777
        )
        XCTAssertNil(MacOSOracles.parseIpsData(
            otherNoBundle,
            path: nil,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: nil
        ))
    }

    func testParseIpsRejectsMalformedOversizedAndCapsExcerpt() throws {
        // Malformed / empty / truncated inputs.
        XCTAssertNil(MacOSOracles.parseIpsData(Data(), path: nil, expectedPID: 4242, expectedProcessName: "DemoApp", expectedBundleId: "com.example.demo"))
        XCTAssertNil(MacOSOracles.parseIpsData(Data("not json".utf8), path: nil, expectedPID: 4242, expectedProcessName: "DemoApp", expectedBundleId: "com.example.demo"))
        XCTAssertNil(MacOSOracles.parseIpsData(Data("{\"bundleID\":\"com.example.demo\"}\n{truncated".utf8), path: nil, expectedPID: 4242, expectedProcessName: "DemoApp", expectedBundleId: "com.example.demo"))

        // > 16 MiB cap in parseIpsData and parseIpsReport(at:).
        let oversized = Data(repeating: 0x20, count: MacOSOracles.maxIpsFileBytes + 1)
        XCTAssertNil(MacOSOracles.parseIpsData(oversized, path: nil, expectedPID: 4242, expectedProcessName: "DemoApp", expectedBundleId: "com.example.demo"))

        let tempDir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let hugeURL = tempDir.appendingPathComponent("huge.ips")
        FileManager.default.createFile(atPath: hugeURL.path, contents: nil)
        let fh = try FileHandle(forWritingTo: hugeURL)
        try fh.truncate(atOffset: UInt64(MacOSOracles.maxIpsFileBytes + 64))
        try fh.close()
        XCTAssertNil(MacOSOracles.parseIpsReport(
            at: hugeURL.path,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        ))

        // 4096-char excerpt cap.
        let hugeAsi = String(repeating: "A", count: 6000)
        let hugeExcerptData = sampleCrashIpsData(asiMessage: hugeAsi, extraFrames: 30)
        guard let event = MacOSOracles.parseIpsData(
            hugeExcerptData,
            path: nil,
            expectedPID: 4242,
            expectedProcessName: "DemoApp",
            expectedBundleId: "com.example.demo"
        ) else {
            return XCTFail("expected MacOSCrashEvent")
        }
        let excerpt = event.excerpt ?? ""
        XCTAssertLessThanOrEqual(excerpt.count, MacOSOracles.maxExcerptChars)
        XCTAssertTrue(excerpt.hasSuffix("..."))
    }

    func testCollectNewCrashesBaselinesAndDeduplicates() throws {
        let tempDir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: tempDir) }

        // Create a minimal .app bundle so bundleIdentifier derivation is exercised too.
        let appContents = tempDir.appendingPathComponent("DemoApp.app/Contents", isDirectory: true)
        let macosDir = appContents.appendingPathComponent("MacOS", isDirectory: true)
        try FileManager.default.createDirectory(at: macosDir, withIntermediateDirectories: true)
        let plist: [String: Any] = ["CFBundleIdentifier": "com.example.demo"]
        let plistData = try PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0)
        try plistData.write(to: appContents.appendingPathComponent("Info.plist"))
        let execPath = macosDir.appendingPathComponent("DemoApp").path

        let diagDir = tempDir.appendingPathComponent("DiagnosticReports", isDirectory: true)
        try FileManager.default.createDirectory(at: diagDir, withIntermediateDirectories: true)

        // Pre-existing reports before baseline must be ignored.
        let oldIps = diagDir.appendingPathComponent("DemoApp-2026-12-10-000001.ips")
        try sampleCrashIpsData(pid: 1001).write(to: oldIps)
        let oldCrash = diagDir.appendingPathComponent("DemoApp-2026-12-10-000001.crash")
        try Data("legacy crash".utf8).write(to: oldCrash)

        let oracles = MacOSOracles(
            executablePath: execPath,
            diagnosticDirs: [diagDir.path],
            enableOSLog: false
        )
        XCTAssertEqual(oracles.processName, "DemoApp")
        XCTAssertEqual(oracles.bundleIdentifier, "com.example.demo")

        oracles.baselineDiagnosticReports()
        defer { oracles.stop() }

        XCTAssertEqual(oracles.collectNewCrashes(pid: 3003), [])

        // Write one unrelated crash and one target crash after baseline.
        let safariURL = diagDir.appendingPathComponent("Safari-2026-12-11-190001.ips")
        try sampleCrashIpsData(bundleID: "com.apple.Safari", procName: "Safari", pid: 2002).write(to: safariURL)
        let targetURL = diagDir.appendingPathComponent("DemoApp-2026-12-11-190002.ips")
        try sampleCrashIpsData(pid: 3003).write(to: targetURL)

        let first = oracles.collectNewCrashes(pid: 3003)
        XCTAssertEqual(first.count, 1)
        XCTAssertEqual(first.first?.pid, 3003)
        XCTAssertEqual(first.first?.reportPath, targetURL.standardizedFileURL.path)

        // Second call must deduplicate the already-collected file.
        XCTAssertEqual(oracles.collectNewCrashes(pid: 3003), [])
    }

    // MARK: - Stdout/Stderr Classification & Pipe Tee

    func testClassifyOutputLineDetectsFatalsErrorsWarningsAndIgnoresBenign() {
        let fatalLines = [
            "DemoApp/Main.swift:12: Fatal error: Unexpectedly found nil while unwrapping an Optional value",
            "Swift/ContiguousArrayBuffer.swift:600: Precondition failed: Index out of range",
            "App/Model.swift:88: Assertion failed: invalid state",
            "Unexpectedly found nil while implicitly unwrapping an Optional value",
            "*** Terminating app due to uncaught exception 'NSInvalidArgumentException', reason: 'unrecognized selector'",
            "thread 'main' panicked at src/lib.rs:42:9: index out of bounds",
            "libc++abi: terminating due to uncaught exception of type std::out_of_range",
            "abort() called",
            "==4242==ERROR: AddressSanitizer: heap-use-after-free on address 0x602000000010",
        ]
        for line in fatalLines {
            let result = MacOSOracles.classifyOutputLine(line, source: "stderr")
            XCTAssertNotNil(result, "expected fatal classification for: \(line)")
            XCTAssertEqual(result?.error.source, "stderr")
            XCTAssertEqual(result?.error.level, "fatal", "expected fatal level for: \(line)")
            XCTAssertEqual(result?.isFatal, true, "expected isFatal == true for: \(line)")
        }

        // CoreData fault vs error.
        let cdFault = MacOSOracles.classifyOutputLine("CoreData: fault: Serious application error", source: "stderr")
        XCTAssertEqual(cdFault?.error.level, "fault")
        XCTAssertEqual(cdFault?.isFatal, false)

        let cdError = MacOSOracles.classifyOutputLine("CoreData: error: Failed to save context", source: "stderr")
        XCTAssertEqual(cdError?.error.level, "error")
        XCTAssertEqual(cdError?.isFatal, false)

        // Non-terminating NSException log and ThreadSanitizer.
        let nsExc = MacOSOracles.classifyOutputLine("Caught NSException while loading preferences", source: "stdout")
        XCTAssertEqual(nsExc?.error.source, "stdout")
        XCTAssertEqual(nsExc?.error.level, "error")
        XCTAssertEqual(nsExc?.isFatal, false)

        let tsan = MacOSOracles.classifyOutputLine("WARNING: ThreadSanitizer: data race", source: "stderr")
        XCTAssertEqual(tsan?.error.level, "error")
        XCTAssertEqual(tsan?.isFatal, false)

        // Runtime warnings.
        let warningLines = [
            "Publishing changes from within view updates is not allowed, this will cause undefined behavior.",
            "AttributeGraph: cycle detected through attribute 1234",
            "Main Thread Checker: UI API called on a background thread: -[NSWindow orderFront:]",
            "Unable to simultaneously satisfy constraints.",
        ]
        for line in warningLines {
            let result = MacOSOracles.classifyOutputLine(line, source: "stderr")
            XCTAssertNotNil(result, "expected warning classification for: \(line)")
            XCTAssertEqual(result?.error.level, "warning", "expected warning level for: \(line)")
            XCTAssertEqual(result?.isFatal, false, "expected isFatal == false for: \(line)")
        }

        // Benign lines must return nil.
        for benign in ["", "   ", "2026-12-11 [INFO] App initialized in 42ms", "HTTP 200 OK /health"] {
            XCTAssertNil(MacOSOracles.classifyOutputLine(benign, source: "stdout"), "unexpected match for: \(benign)")
        }

        // Message length cap at maxLogMessageChars (1024).
        let hugeFatal = "Fatal error: " + String(repeating: "Z", count: 2000)
        let capped = MacOSOracles.classifyOutputLine(hugeFatal, source: "stderr")
        XCTAssertNotNil(capped)
        XCTAssertLessThanOrEqual(capped!.error.message.count, MacOSOracles.maxLogMessageChars)
        XCTAssertTrue(capped!.error.message.hasSuffix("..."))
    }

    func testPrepareOutputPipeTeesToFileClassifiesAndCapsRingBuffer() throws {
        let tempDir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let logFile = tempDir.appendingPathComponent("app.log")

        let oracles = MacOSOracles(executablePath: "/usr/bin/true", diagnosticDirs: [], enableOSLog: false)
        defer { oracles.stop() }
        XCTAssertFalse(oracles.hasPendingFatalOrLogErrors())

        let pipe = oracles.prepareOutputPipe(appLogPath: logFile.path)
        let writeHandle = pipe.fileHandleForWriting

        var lines: [String] = ["[INFO] benign startup line"]
        for i in 0..<80 {
            lines.append("CoreData: error: burst item #\(i)")
        }
        lines.append("Demo.swift:9: Fatal error: boom")
        let payload = Data((lines.joined(separator: "\n") + "\n").utf8)
        try writeHandle.write(contentsOf: payload)
        try writeHandle.close()

        // Wait for the trailing fatal line to be ingested before draining once so the
        // ring-buffer cap is asserted deterministically without partial mid-burst drains.
        let deadline = Date().addingTimeInterval(2.0)
        var sawFatal = false
        while Date() < deadline {
            if oracles.consumeFatalLogFlag() {
                sawFatal = true
                break
            }
            Thread.sleep(forTimeInterval: 0.01)
        }

        XCTAssertTrue(sawFatal, "expected fatal flag to be set")
        XCTAssertFalse(oracles.consumeFatalLogFlag(), "consumeFatalLogFlag should reset after reading")
        // Non-destructive peek must still report true while logErrors remain buffered.
        XCTAssertTrue(oracles.hasPendingFatalOrLogErrors())
        XCTAssertTrue(oracles.hasPendingFatalOrLogErrors())

        let drained = oracles.drainLogErrors()
        XCTAssertEqual(drained.count, MacOSOracles.maxLogErrorsPerStep)
        XCTAssertEqual(drained.last?.level, "fatal")
        XCTAssertTrue(drained.last?.message.contains("Fatal error: boom") == true)
        XCTAssertFalse(oracles.hasPendingFatalOrLogErrors())
        XCTAssertEqual(oracles.drainLogErrors(), [])

        let teeContents = try String(contentsOf: logFile, encoding: .utf8)
        XCTAssertTrue(teeContents.contains("[INFO] benign startup line"))
        XCTAssertTrue(teeContents.contains("Fatal error: boom"))
    }

    // MARK: - os_log NDJSON Parsing

    func testParseOSLogNDJSONLineFiltersStrictlyByPIDAndClassifiesSeverity() {
        // Banner / non-JSON ignored.
        XCTAssertNil(MacOSOracles.parseOSLogNDJSONLine(
            #"Filtering the log data using "processID == 4242 AND messageType >= 16""#,
            expectedPID: 4242
        ))

        // Stock macOS daemon with different PID must be strictly rejected even on Fault + Fatal text.
        let daemonFault = #"{"processID":50,"messageType":"Fault","subsystem":"com.apple.WindowServer","category":"core","eventMessage":"Fatal error: unrelated daemon"}"#
        XCTAssertNil(MacOSOracles.parseOSLogNDJSONLine(daemonFault, expectedPID: 4242))

        // Missing processID must also be rejected when expectedPID != nil.
        let missingPid = #"{"messageType":"Fault","subsystem":"com.apple.cfprefsd","eventMessage":"Missing PID fault"}"#
        XCTAssertNil(MacOSOracles.parseOSLogNDJSONLine(missingPid, expectedPID: 4242))

        // Target PID Fault (non-fatal).
        let targetFault = #"{"processID":4242,"messageType":"Fault","subsystem":"com.example.demo","category":"ui","eventMessage":"Unexpected layout state"}"#
        let faultRes = MacOSOracles.parseOSLogNDJSONLine(targetFault, expectedPID: 4242)
        XCTAssertEqual(faultRes?.error, MacOSLogError(
            source: "os_log",
            level: "fault",
            subsystem: "com.example.demo",
            category: "ui",
            message: "Unexpected layout state"
        ))
        XCTAssertEqual(faultRes?.isFatal, false)

        // Target PID Error (non-fatal).
        let targetError = #"{"processID":4242,"messageType":"Error","subsystem":"com.example.demo","category":"net","eventMessage":"Request failed with status 500"}"#
        let errorRes = MacOSOracles.parseOSLogNDJSONLine(targetError, expectedPID: 4242)
        XCTAssertEqual(errorRes?.error.level, "error")
        XCTAssertEqual(errorRes?.error.subsystem, "com.example.demo")
        XCTAssertEqual(errorRes?.error.category, "net")
        XCTAssertEqual(errorRes?.isFatal, false)

        // Target PID with fatal text trips isFatal == true and level == "fatal".
        let targetFatal = #"{"processID":4242,"messageType":"Fault","subsystem":"com.example.demo","category":"core","eventMessage":"Fatal error: invariant violated"}"#
        let fatalRes = MacOSOracles.parseOSLogNDJSONLine(targetFatal, expectedPID: 4242)
        XCTAssertEqual(fatalRes?.error.level, "fatal")
        XCTAssertEqual(fatalRes?.isFatal, true)

        // Benign Default/Info message for target PID is ignored.
        let targetInfo = #"{"processID":4242,"messageType":"Default","subsystem":"com.example.demo","eventMessage":"Normal heartbeat"}"#
        XCTAssertNil(MacOSOracles.parseOSLogNDJSONLine(targetInfo, expectedPID: 4242))
    }

    // MARK: - Sample Excerpt Extraction

    func testExtractSampleExcerptIsolatesMainThreadAndCapsAt4096Chars() {
        let raw = """
        Sampling process 4242 for 1 seconds with 1 millisecond of run time between samples
        Analysis of sampling DemoApp (pid 4242) every 1 millisecond
        Process:         DemoApp [4242]
        Path:            /Applications/DemoApp.app/Contents/MacOS/DemoApp
        Date/Time:       2026-12-11 19:00:00.000 +0000

        Call graph:
            1000 Thread_12345   DispatchQueue_1: com.apple.main-thread  (serial)
            + 1000 start  (in dyld)
            +   1000 DemoApp.blockingMainCall()
            1000 Thread_67890   DispatchQueue_2: com.apple.root.default-qos
            + 1000 start_wqthread  (in libsystem_pthread.dylib)
            +   1000 DemoApp.backgroundWorker()

        Total number in stack (recursive counted multiple, when >=5):
            1000 DemoApp.blockingMainCall()
        """

        guard let excerpt = MacOSOracles.extractSampleExcerpt(raw) else {
            return XCTFail("expected sample excerpt")
        }
        XCTAssertTrue(excerpt.contains("Process:         DemoApp [4242]"))
        XCTAssertTrue(excerpt.contains("Call graph:"))
        XCTAssertTrue(excerpt.contains("com.apple.main-thread"))
        XCTAssertTrue(excerpt.contains("DemoApp.blockingMainCall()"))
        XCTAssertFalse(excerpt.contains("DemoApp.backgroundWorker()"))
        XCTAssertFalse(excerpt.contains("Total number in stack"))

        // Empty input returns nil.
        XCTAssertNil(MacOSOracles.extractSampleExcerpt("   \n  "))

        // 4096-char cap.
        let huge = """
        Process:         DemoApp [4242]
        Call graph:
            1000 Thread_12345   DispatchQueue_1: com.apple.main-thread  (serial)
        """ + String(repeating: "\n    + 1000 DemoApp.veryLongSymbolNameFrame()", count: 400)
        guard let capped = MacOSOracles.extractSampleExcerpt(huge) else {
            return XCTFail("expected capped excerpt")
        }
        XCTAssertLessThanOrEqual(capped.count, MacOSOracles.maxExcerptChars)
        XCTAssertTrue(capped.hasSuffix("..."))
    }

    // MARK: - Signal Names & JSON Serialization

    func testMacOSSignalNames() {
        XCTAssertEqual(macOSSignalName(for: SIGHUP), "SIGHUP")
        XCTAssertEqual(macOSSignalName(for: SIGINT), "SIGINT")
        XCTAssertEqual(macOSSignalName(for: SIGQUIT), "SIGQUIT")
        XCTAssertEqual(macOSSignalName(for: SIGILL), "SIGILL")
        XCTAssertEqual(macOSSignalName(for: SIGTRAP), "SIGTRAP")
        XCTAssertEqual(macOSSignalName(for: SIGABRT), "SIGABRT")
        XCTAssertEqual(macOSSignalName(for: SIGEMT), "SIGEMT")
        XCTAssertEqual(macOSSignalName(for: SIGFPE), "SIGFPE")
        XCTAssertEqual(macOSSignalName(for: SIGKILL), "SIGKILL")
        XCTAssertEqual(macOSSignalName(for: SIGBUS), "SIGBUS")
        XCTAssertEqual(macOSSignalName(for: SIGSEGV), "SIGSEGV")
        XCTAssertEqual(macOSSignalName(for: SIGSYS), "SIGSYS")
        XCTAssertEqual(macOSSignalName(for: SIGPIPE), "SIGPIPE")
        XCTAssertEqual(macOSSignalName(for: SIGALRM), "SIGALRM")
        XCTAssertEqual(macOSSignalName(for: SIGTERM), "SIGTERM")
        XCTAssertEqual(macOSSignalName(for: SIGXCPU), "SIGXCPU")
        XCTAssertEqual(macOSSignalName(for: SIGXFSZ), "SIGXFSZ")
        XCTAssertEqual(macOSSignalName(for: 99), "SIG99")
        XCTAssertNil(macOSSignalName(for: 0))
        XCTAssertNil(macOSSignalName(for: -9))
    }

    func testOracleStructToJSONRoundTrip() throws {
        let crash = MacOSCrashEvent(
            source: "ips",
            processName: "DemoApp",
            pid: 4242,
            signal: "SIGABRT",
            exceptionType: "EXC_CRASH",
            exceptionSubtype: "KERN_INVALID_ADDRESS",
            terminationReason: "Abort trap: 6",
            summary: "DemoApp: EXC_CRASH (SIGABRT) - Abort trap: 6",
            reportPath: "/tmp/demo.ips",
            excerpt: "Crashed Thread:"
        )
        let crashJSON = crash.toJSON()
        XCTAssertEqual(try JSONValue.decode(from: try crashJSON.encodeUTF8()), crashJSON)
        XCTAssertEqual(crashJSON, [
            "source": "ips",
            "processName": "DemoApp",
            "pid": 4242,
            "signal": "SIGABRT",
            "exceptionType": "EXC_CRASH",
            "exceptionSubtype": "KERN_INVALID_ADDRESS",
            "terminationReason": "Abort trap: 6",
            "summary": "DemoApp: EXC_CRASH (SIGABRT) - Abort trap: 6",
            "reportPath": "/tmp/demo.ips",
            "excerpt": "Crashed Thread:",
        ])

        let hang = MacOSHangEvent(source: "ax_timeout", durationMs: 3200, recovered: false, sample: "Call graph: ...")
        let hangJSON = hang.toJSON()
        XCTAssertEqual(try JSONValue.decode(from: try hangJSON.encodeUTF8()), hangJSON)
        XCTAssertEqual(hangJSON, [
            "source": "ax_timeout",
            "durationMs": 3200,
            "recovered": false,
            "sample": "Call graph: ...",
        ])

        let logErr = MacOSLogError(
            source: "os_log",
            level: "fault",
            subsystem: "com.example.demo",
            category: "render",
            message: "GPU timeout"
        )
        let logJSON = logErr.toJSON()
        XCTAssertEqual(try JSONValue.decode(from: try logJSON.encodeUTF8()), logJSON)
        XCTAssertEqual(logJSON, [
            "source": "os_log",
            "level": "fault",
            "subsystem": "com.example.demo",
            "category": "render",
            "message": "GPU timeout",
        ])

        let alert = MacOSAlertInfo(
            source: "system_alert",
            ownerName: "UserNotificationCenter",
            ownerBundleId: "com.apple.UserNotificationCenter",
            ownerPid: 555,
            title: "Allow Access?",
            message: "DemoApp wants to access Contacts.",
            buttons: ["Don't Allow", "OK"]
        )
        let alertJSON = alert.toJSON()
        XCTAssertEqual(try JSONValue.decode(from: try alertJSON.encodeUTF8()), alertJSON)
        XCTAssertEqual(alertJSON, [
            "source": "system_alert",
            "ownerName": "UserNotificationCenter",
            "ownerBundleId": "com.apple.UserNotificationCenter",
            "ownerPid": 555,
            "title": "Allow Access?",
            "message": "DemoApp wants to access Contacts.",
            "buttons": ["Don't Allow", "OK"],
        ])

        let fg = MacOSForegroundApp(name: "DemoApp", bundleId: "com.example.demo", pid: 4242, isTarget: true)
        let fgJSON = fg.toJSON()
        XCTAssertEqual(try JSONValue.decode(from: try fgJSON.encodeUTF8()), fgJSON)
        XCTAssertEqual(fgJSON, [
            "name": "DemoApp",
            "bundleId": "com.example.demo",
            "pid": 4242,
            "isTarget": true,
        ])
    }

    // MARK: - Lifecycle, Kqueue Exit Detection & AXMutationObserver Safety

    func testCancelStopIdempotenceAndKqueueWaitForBriefExit() throws {
        let oracles = MacOSOracles(executablePath: "/bin/sleep", diagnosticDirs: [], enableOSLog: false)
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/bin/sleep")
        proc.arguments = ["5"]
        let pipe = oracles.prepareOutputPipe(appLogPath: nil)
        proc.standardOutput = pipe
        proc.standardError = pipe
        try proc.run()
        try? pipe.fileHandleForWriting.close()
        defer { MacOSOracles.terminateProcess(proc, graceMs: 100) }
        let pid = proc.processIdentifier
        oracles.startMonitoring(pid: pid)

        // While sleeping, waitForBriefExit with a short timeout returns false.
        XCTAssertFalse(oracles.waitForBriefExit(process: proc, timeoutSeconds: 0.05))

        // Kill asynchronously while waitForBriefExit is waiting to exercise kqueue NOTE_EXIT.
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.05) {
            _ = Darwin.kill(pid, SIGTERM)
        }
        XCTAssertTrue(oracles.waitForBriefExit(process: proc, timeoutSeconds: 1.5))

        // Idempotent cancel/stop calls must not crash or hang.
        oracles.cancel()
        oracles.cancel()
        oracles.stop()
        oracles.stop()
    }

    func testAXMutationObserverLifecycleAndWatchedNotifications() {
        // Invalid PIDs must fail cleanly and return nil.
        XCTAssertNil(AXMutationObserver(pid: 0))
        XCTAssertNil(AXMutationObserver(pid: -1))
        XCTAssertNil(AXMutationObserver(pid: 999_999_999))

        // Verify all 22 required AX notifications are registered.
        let watched = Set(AXMutationObserver.watchedNotifications)
        let required: [String] = [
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
        for notification in required {
            XCTAssertTrue(watched.contains(notification), "missing notification: \(notification)")
        }

        // If Accessibility allows observing our own PID, verify stop() is safe and idempotent.
        if let observer = AXMutationObserver(pid: getpid()) {
            _ = observer.mutationCount
            _ = observer.lastMutationNs
            observer.stop()
            observer.stop()
        }
    }
}
#endif
