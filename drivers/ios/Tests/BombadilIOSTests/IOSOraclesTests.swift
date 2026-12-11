import BombadilDriver
@testable import BombadilIOS
import Foundation
import XCTest

final class IOSOraclesTests: XCTestCase {
    private func makeTempDir() throws -> URL {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("bombadil-ios-oracles-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    private func sampleCrashIpsData(
        bundleID: String = "me.cashu.wallet",
        procName: String = "CashuWallet",
        pid: Int = 4242,
        includeBundleID: Bool = true,
        asiMessage: String = "SendView.swift:42: Fatal error: Unexpectedly found nil",
        extraFrames: Int = 0
    ) -> Data {
        let headerBundle = includeBundleID ? "\"bundleID\":\"\(bundleID)\"," : ""
        let header = "{\(headerBundle)\"app_name\":\"\(procName)\",\"timestamp\":\"2026-12-11 19:00:00.00 +0000\",\"bug_type\":\"309\"}"

        var frames: [[String: Any]] = [
            [
                "imageIndex": 0,
                "symbol": "SendView.confirm()",
                "symbolLocation": 128,
                "sourceFile": "SendView.swift",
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

        var payload: [String: Any] = [
            "procName": procName,
            "pid": pid,
            "captureTime": "2026-12-11 19:00:00.1234 +0000",
            "bug_type": "309",
            "exception": [
                "type": "EXC_CRASH",
                "signal": "SIGABRT",
                "subtype": "KERN_INVALID_ADDRESS at 0x0",
            ],
            "termination": [
                "namespace": "SIGNAL",
                "code": 6,
                "indicator": "Abort trap: 6",
                "reasons": ["Namespace SIGNAL, Code 6 Abort trap: 6"],
            ],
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
                ["name": procName, "path": "/Applications/\(procName).app/\(procName)"],
                ["name": "libsystem_c.dylib", "path": "/usr/lib/system/libsystem_c.dylib"],
            ],
        ]
        if includeBundleID {
            payload["bundleInfo"] = ["CFBundleIdentifier": bundleID]
        }

        let payloadData = try! JSONSerialization.data(withJSONObject: payload, options: [.prettyPrinted])
        var combined = Data((header + "\n").utf8)
        combined.append(payloadData)
        return combined
    }

    func testParseIpsCrashReportMatchesBundleIdAndExtractsFields() {
        let data = sampleCrashIpsData()
        guard let event = IOSOracles.parseIpsReport(data: data, bundleIdentifier: "me.cashu.wallet", pid: 4242) else {
            return XCTFail("expected parsed IOSCrashEvent")
        }

        XCTAssertEqual(event.source, "ips")
        XCTAssertEqual(event.process, "CashuWallet")
        XCTAssertEqual(event.pid, 4242)
        XCTAssertEqual(event.signal, "SIGABRT")
        XCTAssertEqual(event.exception, "EXC_CRASH: KERN_INVALID_ADDRESS at 0x0")
        XCTAssertEqual(event.timestamp, "2026-12-11 19:00:00.1234 +0000")
        let excerpt = event.excerpt ?? ""
        XCTAssertTrue(excerpt.contains("Abort trap: 6"))
        XCTAssertTrue(excerpt.contains("Fatal error: Unexpectedly found nil"))
        XCTAssertTrue(excerpt.contains("__exceptionPreprocess"))
        XCTAssertTrue(excerpt.contains("CashuWallet SendView.confirm() + 128 (SendView.swift:42)"))

        let json = event.toJSONValue()
        guard case .object(let fields) = json else {
            return XCTFail("expected JSON object")
        }
        XCTAssertEqual(fields["source"], .string("ips"))
        XCTAssertEqual(fields["process"], .string("CashuWallet"))
        XCTAssertEqual(fields["pid"], .int(4242))
        XCTAssertEqual(fields["signal"], .string("SIGABRT"))
        XCTAssertEqual(fields["exception"], .string("EXC_CRASH: KERN_INVALID_ADDRESS at 0x0"))
    }

    func testParseIpsReportFiltersUnrelatedBundleIdAndFallsBackToPid() {
        let otherAppData = sampleCrashIpsData(bundleID: "com.apple.mobilesafari", procName: "MobileSafari", pid: 4242)
        // Must NOT match even when PID collides, because bundleID explicitly belongs to another app.
        XCTAssertNil(IOSOracles.parseIpsReport(data: otherAppData, bundleIdentifier: "me.cashu.wallet", pid: 4242))

        // When bundleID is absent in the report, PID match succeeds.
        let noBundleData = sampleCrashIpsData(includeBundleID: false)
        let matched = IOSOracles.parseIpsReport(data: noBundleData, bundleIdentifier: "me.cashu.wallet", pid: 4242)
        XCTAssertNotNil(matched)
        XCTAssertEqual(matched?.pid, 4242)
        XCTAssertNil(IOSOracles.parseIpsReport(data: noBundleData, bundleIdentifier: "me.cashu.wallet", pid: 9999))
        XCTAssertNil(IOSOracles.parseIpsReport(data: noBundleData, bundleIdentifier: "me.cashu.wallet", pid: nil))
    }

    func testParseIpsJetsamReportMatchesKilledTarget() {
        let header = "{\"bug_type\":\"298\",\"timestamp\":\"2026-12-11 19:05:00.00 +0000\"}"
        let payload: [String: Any] = [
            "bug_type": "298",
            "processes": [
                ["name": "SpringBoard", "pid": 100, "bundleIdentifier": "com.apple.springboard"],
                [
                    "name": "CashuWallet",
                    "pid": 5150,
                    "bundleIdentifier": "me.cashu.wallet",
                    "reason": "per-process-limit",
                    "rpages": 81920,
                    "states": ["frontmost"],
                ],
            ],
        ]
        let payloadData = try! JSONSerialization.data(withJSONObject: payload)
        var data = Data((header + "\n").utf8)
        data.append(payloadData)

        guard let event = IOSOracles.parseIpsReport(data: data, bundleIdentifier: "me.cashu.wallet") else {
            return XCTFail("expected Jetsam IOSCrashEvent")
        }
        XCTAssertEqual(event.source, "ips")
        XCTAssertEqual(event.process, "CashuWallet")
        XCTAssertEqual(event.pid, 5150)
        XCTAssertEqual(event.signal, "JETSAM")
        XCTAssertEqual(event.exception, "JetsamEvent: per-process-limit")
        XCTAssertTrue(event.excerpt?.contains("per-process-limit") == true)
    }

    func testParseIpsReportCapsExcerptAt4096Chars() {
        let hugeAsi = String(repeating: "A", count: 6000)
        let data = sampleCrashIpsData(asiMessage: hugeAsi, extraFrames: 30)
        guard let event = IOSOracles.parseIpsReport(data: data, bundleIdentifier: "me.cashu.wallet") else {
            return XCTFail("expected IOSCrashEvent")
        }
        let excerpt = event.excerpt ?? ""
        XCTAssertLessThanOrEqual(excerpt.count, IOSOracles.maxExcerptChars)
        XCTAssertTrue(excerpt.hasSuffix("..."))
    }

    func testParseIpsReportRejectsMalformedAndEmptyData() {
        XCTAssertNil(IOSOracles.parseIpsReport(data: Data(), bundleIdentifier: "me.cashu.wallet"))
        XCTAssertNil(IOSOracles.parseIpsReport(data: Data("not json at all".utf8), bundleIdentifier: "me.cashu.wallet"))
        XCTAssertNil(IOSOracles.parseIpsReport(data: Data("{\"bundleID\":\"me.cashu.wallet\"}\n{truncated".utf8), bundleIdentifier: "me.cashu.wallet"))
    }

    func testCollectNewCrashesBaselinesExistingAndDeduplicates() throws {
        let tempDir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: tempDir) }

        // Write a pre-existing crash report before `start()`.
        let oldURL = tempDir.appendingPathComponent("CashuWallet-2026-12-10-000001.ips")
        try sampleCrashIpsData(pid: 1001).write(to: oldURL)

        let oracles = IOSOracles(bundleIdentifier: "me.cashu.wallet", simulatorUDID: nil, crashReportDirs: [tempDir])
        oracles.start()
        defer { oracles.stop() }

        // Pre-existing report must be ignored.
        XCTAssertEqual(oracles.collectNewCrashes(), [])

        // Write one unrelated crash and one target crash after `start()`.
        let unrelatedURL = tempDir.appendingPathComponent("Safari-2026-12-11-190001.ips")
        try sampleCrashIpsData(bundleID: "com.apple.mobilesafari", procName: "Safari", pid: 2002).write(to: unrelatedURL)
        let newURL = tempDir.appendingPathComponent("CashuWallet-2026-12-11-190002.ips")
        try sampleCrashIpsData(pid: 3003).write(to: newURL)

        let first = oracles.collectNewCrashes()
        XCTAssertEqual(first.count, 1)
        XCTAssertEqual(first.first?.pid, 3003)

        // Second collection must deduplicate the already-reported file.
        XCTAssertEqual(oracles.collectNewCrashes(), [])

        // Stored target PID from `setTargetPID` is used when `collectNewCrashes(pid: nil)` is called.
        oracles.setTargetPID(7777)
        let pidOnlyURL = tempDir.appendingPathComponent("CashuWallet-2026-12-11-190003.ips")
        try sampleCrashIpsData(pid: 7777, includeBundleID: false).write(to: pidOnlyURL)
        let pidMatched = oracles.collectNewCrashes()
        XCTAssertEqual(pidMatched.count, 1)
        XCTAssertEqual(pidMatched.first?.pid, 7777)
    }

    func testParseIpsFallsBackToTerminationSignal() {
        let header = "{\"bundleID\":\"me.cashu.wallet\",\"app_name\":\"CashuWallet\",\"timestamp\":\"2026-12-11 19:00:00.00 +0000\",\"bug_type\":\"309\"}"
        let payload: [String: Any] = [
            "procName": "CashuWallet",
            "pid": 4242,
            "bundleInfo": ["CFBundleIdentifier": "me.cashu.wallet"],
            "exception": ["type": "EXC_CRASH"],
            "termination": ["signal": "SIGABRT", "indicator": "Abort trap: 6"],
        ]
        let payloadData = try! JSONSerialization.data(withJSONObject: payload)
        var data = Data((header + "\n").utf8)
        data.append(payloadData)
        let event = IOSOracles.parseIpsReport(data: data, bundleIdentifier: "me.cashu.wallet")
        XCTAssertEqual(event?.signal, "SIGABRT")
    }

    func testLogStreamIngestionFiltersBoundsAndSignalsFatal() {
        let oracles = IOSOracles(bundleIdentifier: "me.cashu.wallet", simulatorUDID: nil, crashReportDirs: [])
        oracles.start()
        defer { oracles.stop() }

        // Banner / non-JSON lines are ignored cleanly.
        oracles.ingestLogStreamLine("Filtering the log data using \"messageType == fault\"")
        XCTAssertEqual(oracles.drainLogErrors(), [])
        XCTAssertFalse(oracles.consumeFatalLogSignal())

        // Unrelated daemon noise is ignored.
        oracles.ingestLogStreamLine(#"{"eventMessage":"Acquiring assertion for com.apple.other","messageType":"Default","processImagePath":"/usr/libexec/runningboardd","processID":50}"#)
        XCTAssertEqual(oracles.drainLogErrors(), [])

        // Stock Simulator daemons emitting "Fatal error:" with knownTargetPID == nil must NOT false-positive.
        oracles.ingestLogStreamLine(#"{"eventMessage":"Fatal error: pairing store path was nil for PSDFileManager.","messageType":"Fault","processImagePath":"/Library/Developer/CoreSimulator/Profiles/Runtimes/iOS.simruntime/Contents/Resources/RuntimeRoot/System/Library/PrivateFrameworks/PairedSync.framework/Support/pairedsyncd","processID":88,"subsystem":"com.apple.pairedsync"}"#)
        XCTAssertFalse(oracles.consumeFatalLogSignal())
        XCTAssertEqual(oracles.drainLogErrors(), [])

        // WebDriverAgentRunner-Runner.app faults in /Containers/Bundle/Application/ must NOT match as target app.
        oracles.ingestLogStreamLine(#"{"eventMessage":"Fatal error: WDA internal warning","messageType":"Fault","processImagePath":"/Users/dev/Library/Developer/CoreSimulator/Devices/ABC/data/Containers/Bundle/Application/999/WebDriverAgentRunner-Runner.app/WebDriverAgentRunner-Runner","processID":99,"subsystem":"com.facebook.WebDriverAgentRunner"}"#)
        XCTAssertFalse(oracles.consumeFatalLogSignal())
        XCTAssertEqual(oracles.drainLogErrors(), [])

        // Target app fault is captured without tripping fatal signal.
        oracles.ingestLogStreamLine(#"{"eventMessage":"Main Thread Checker: UI API called on background thread","messageType":"Fault","processImagePath":"/App/CashuWallet","processID":4242,"subsystem":"me.cashu.wallet"}"#)
        XCTAssertFalse(oracles.consumeFatalLogSignal())
        let warnings = oracles.drainLogErrors()
        XCTAssertEqual(warnings.count, 1)
        XCTAssertTrue(warnings[0].contains("Main Thread Checker"))
        XCTAssertEqual(oracles.drainLogErrors(), [])

        // Fatal Swift runtime trap sets fatalLogObserved and bounds long messages to 512 chars.
        let longDetail = String(repeating: "z", count: 700)
        oracles.ingestLogStreamLine("{\"eventMessage\":\"Fatal error: \(longDetail)\",\"messageType\":\"Fault\",\"processImagePath\":\"/App/CashuWallet\",\"processID\":4242,\"subsystem\":\"me.cashu.wallet\"}")
        XCTAssertTrue(oracles.consumeFatalLogSignal())
        XCTAssertFalse(oracles.consumeFatalLogSignal())
        let fatals = oracles.drainLogErrors()
        XCTAssertEqual(fatals.count, 1)
        XCTAssertLessThanOrEqual(fatals[0].count, IOSOracles.maxLogLineLength)

        // runningboardd termination mentioning bundle ID sets fatalLogObserved.
        oracles.ingestLogStreamLine(#"{"eventMessage":"[app<me.cashu.wallet>:4242] termination with context exit status 6 (signal SIGABRT)","messageType":"Default","processImagePath":"/usr/libexec/runningboardd","processID":50}"#)
        XCTAssertTrue(oracles.consumeFatalLogSignal())
        XCTAssertEqual(oracles.drainLogErrors().count, 1)

        // SwiftUI/UIKit framework fault emitted from the Simulator app bundle container (different subsystem).
        oracles.ingestLogStreamLine(#"{"eventMessage":"Publishing changes from within view updates is not allowed","messageType":"Fault","processImagePath":"/Users/dev/Library/Developer/CoreSimulator/Devices/ABC/data/Containers/Bundle/Application/123/CashuWallet.app/CashuWallet","processID":4242,"subsystem":"com.apple.SwiftUI"}"#)
        XCTAssertFalse(oracles.consumeFatalLogSignal())
        let swiftUIFaults = oracles.drainLogErrors()
        XCTAssertEqual(swiftUIFaults.count, 1)
        XCTAssertTrue(swiftUIFaults[0].contains("CashuWallet(4242)"))

        // Per-step ring buffer caps at 20 entries.
        for i in 0..<30 {
            oracles.ingestLogStreamLine("{\"eventMessage\":\"Error #\(i)\",\"messageType\":\"Error\",\"processImagePath\":\"/App/CashuWallet\",\"processID\":4242,\"subsystem\":\"me.cashu.wallet\"}")
        }
        XCTAssertEqual(oracles.drainLogErrors().count, IOSOracles.maxLogLinesPerStep)
    }

    func testExtractSampleExcerptIncludesHeaderCallGraphAndCapsLength() {
        let raw = """
        Sampling process 4242 for 1 seconds with 1 millisecond of run time between samples
        Analysis of sampling CashuWallet (pid 4242) every 1 millisecond
        Process:         CashuWallet [4242]
        Path:            /Users/dev/CashuWallet.app/CashuWallet
        Date/Time:       2026-12-11 19:00:00.000 +0000

        Call graph:
            1000 Thread_12345   DispatchQueue_1: com.apple.main-thread  (serial)
            + 1000 start  (in dyld)
            +   1000 CashuWallet.blockingFFI()
        """
        guard let excerpt = IOSOracles.extractSampleExcerpt(from: raw) else {
            return XCTFail("expected sample excerpt")
        }
        XCTAssertTrue(excerpt.contains("Process:         CashuWallet [4242]"))
        XCTAssertTrue(excerpt.contains("Call graph:"))
        XCTAssertTrue(excerpt.contains("CashuWallet.blockingFFI()"))

        let huge = raw + String(repeating: "\n    + 1000 frame", count: 500)
        let capped = IOSOracles.extractSampleExcerpt(from: huge)
        XCTAssertNotNil(capped)
        XCTAssertLessThanOrEqual(capped!.count, IOSOracles.maxExcerptChars)
    }

    func testHangAndAlertToJSONValueAndLifecycleIdempotence() {
        let hang = IOSHangEvent(source: "wda_source_timeout", durationMs: 5120, recovered: false, sample: "Call graph: ...")
        XCTAssertEqual(hang.toJSONValue(), [
            "source": "wda_source_timeout",
            "durationMs": 5120,
            "recovered": false,
            "sample": "Call graph: ...",
        ])

        let alert = IOSAlertInfo(text: "Allow Paste?", buttons: ["Don't Allow", "Allow Paste"])
        XCTAssertEqual(alert.toJSONValue(), [
            "text": "Allow Paste?",
            "buttons": ["Don't Allow", "Allow Paste"],
        ])

        let oracles = IOSOracles(bundleIdentifier: "me.cashu.wallet", simulatorUDID: nil, crashReportDirs: [])
        oracles.start()
        oracles.cancel()
        oracles.stop()
        oracles.stop()
    }
}
