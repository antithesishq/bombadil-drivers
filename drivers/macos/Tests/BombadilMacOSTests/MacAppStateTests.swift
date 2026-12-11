#if os(macOS)
import BombadilDriver
import Foundation
import XCTest

@testable import BombadilMacOS

final class MacAppStateTests: XCTestCase {
    func testTimeoutDoesNotClaimSettled() {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleTimeout = 0
        let driver = MacAppDriver(configuration)
        let state = driver.settledState()
        XCTAssertFalse(driver.stateMetadata.settled)
        XCTAssertNil(driver.stateMetadata.notApplied)
        if case .object(let fields) = state {
            XCTAssertEqual(fields["running"], .bool(false))
            XCTAssertEqual(fields["responsive"], .bool(true))
            XCTAssertEqual(fields["depthTruncated"], .bool(false))
            XCTAssertEqual(fields["crashes"], .array([]))
            XCTAssertEqual(fields["hangs"], .array([]))
            XCTAssertEqual(fields["logErrors"], .array([]))
            XCTAssertEqual(fields["systemAlerts"], .array([]))
        } else {
            XCTFail("expected state object")
        }
    }

    func testEqualResponsiveReadsAreSettled() {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleInterval = 0.001
        let driver = MacAppDriver(configuration)
        _ = driver.settledState()
        XCTAssertTrue(driver.stateMetadata.settled)
    }

    func testActionOnStoppedAppIsKnownNotApplied() throws {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleInterval = 0.001
        let driver = MacAppDriver(configuration)
        _ = try driver.apply("Escape")
        XCTAssertEqual(driver.stateMetadata.notApplied, "the app is not running")
        XCTAssertTrue(driver.stateMetadata.settled)
    }

    func testMissingElementDoesNotReuseStaleState() throws {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleInterval = 0.001
        let driver = MacAppDriver(configuration)
        // Seed a synthetic prior settled state with stale windows.
        driver.lastSettledState = [
            "running": true, "pid": 999999, "exit": nil, "actionError": nil,
            "statusItems": [], "windows": [["path": "windows/0", "role": "AXWindow"]],
            "menuBar": [], "truncated": false, "responsive": true,
        ]
        driver.lastSettled = true
        // Without a live running process, `apply` must re-read rather than reuse `lastSettledState`.
        let state = try driver.apply(["Press": ["path": "windows/0/99"]])
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        XCTAssertFalse(driver.canReuseCachedScreenshot)
        if case .object(let fields) = state {
            XCTAssertEqual(fields["running"], .bool(false))
            XCTAssertEqual(fields["windows"], .array([]))
        } else {
            XCTFail("expected state object")
        }
    }

    func testTypeTextWithMissingElementReportsNotApplied() throws {
        // Launch a tiny live helper process (`/bin/sleep 5`) so `process.isRunning` is true,
        // then verify `TypeText` with a missing query fails BEFORE `actionAttempted = true`.
        var configuration = MacAppConfiguration(executable: "/bin/sleep", arguments: ["5"])
        configuration.settleInterval = 0.001
        configuration.useAXObserver = false
        configuration.screenshots = false
        configuration.enableOSLog = false
        let driver = MacAppDriver(configuration)
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/bin/sleep")
        proc.arguments = ["5"]
        try proc.run()
        defer {
            if proc.isRunning { proc.terminate(); proc.waitUntilExit() }
        }
        driver.process = proc
        driver.app = AXUIElementCreateApplication(proc.processIdentifier)

        _ = try driver.apply(["TypeText": ["text": "hello", "identifier": "nonexistent_field"]])
        XCTAssertNotNil(driver.stateMetadata.notApplied, "TypeText with missing target must set notApplied")
        XCTAssertFalse(driver.actionAttempted)
    }

    func testKeyCodesCoverFullUSANSIKeyboard() {
        for letter in "abcdefghijklmnopqrstuvwxyz" {
            XCTAssertNotNil(MacAppDriver.keyCodes[String(letter)], "missing letter \(letter)")
        }
        for digit in "0123456789" {
            XCTAssertNotNil(MacAppDriver.keyCodes[String(digit)], "missing digit \(digit)")
        }
        for fn in 1...12 {
            XCTAssertNotNil(MacAppDriver.keyCodes["f\(fn)"], "missing f\(fn)")
        }
        for key in ["return", "enter", "tab", "space", "delete", "backspace", "escape", "esc",
                    "forwarddelete", "home", "end", "pageup", "pagedown",
                    "left", "right", "up", "down", "-", "=", "[", "]", "\\", ";", "'", ",", ".", "/", "`"]
        {
            XCTAssertNotNil(MacAppDriver.keyCodes[key], "missing key \(key)")
        }
    }

    func testExtractStringHandlesAttributedStringAndCapStringTruncates() {
        let driver = MacAppDriver(MacAppConfiguration(executable: "/unused"))
        let attr = NSAttributedString(string: "Settings…")
        XCTAssertEqual(driver.extractString(attr), "Settings…")
        XCTAssertEqual(driver.extractString("Plain" as NSString), "Plain")
        XCTAssertNil(driver.extractString(NSNumber(value: 7)))

        let long = String(repeating: "a", count: 5000)
        let capped = MacAppDriver.capString(long, maxChars: MacAppDriver.maxValueStringChars)
        XCTAssertEqual(capped.count, MacAppDriver.maxValueStringChars + 1)
        XCTAssertTrue(capped.hasSuffix("…"))
    }

    func testStatesHaveSameUITreeIgnoresVolatileFields() {
        let a: JSONValue = [
            "running": true, "responsive": true, "windows": [["path": "windows/0"]],
            "statusItems": [], "menuBar": [], "alert": nil,
            "actionError": nil, "logErrors": [],
        ]
        let b: JSONValue = [
            "running": true, "responsive": true, "windows": [["path": "windows/0"]],
            "statusItems": [], "menuBar": [], "alert": nil,
            "actionError": "transient", "logErrors": [["level": "warning"]],
        ]
        let c: JSONValue = [
            "running": true, "responsive": true, "windows": [["path": "windows/0"], ["path": "windows/1"]],
            "statusItems": [], "menuBar": [], "alert": nil,
            "actionError": nil, "logErrors": [],
        ]
        XCTAssertTrue(MacAppDriver.statesHaveSameUITree(a, b))
        XCTAssertFalse(MacAppDriver.statesHaveSameUITree(a, c))
    }

    func testCLIArgumentParserSupportsAllFlagsAndOptionPositionHelp() throws {
        let cfg = try MacAppConfiguration.parseCLIArguments([
            "--arg", "-h",
            "--arg", "--help",
            "--env", "FOO=bar=baz",
            "--app-log", "/tmp/app.log",
            "--launch-timeout-ms", "15000",
            "--settle-timeout-ms", "0",
            "--settle-interval-ms", "25",
            "--max-nodes", "1500",
            "--max-depth", "24",
            "--hang-threshold-ms", "2500",
            "--ax-timeout-ms", "4000",
            "--stall-timeout-ms", "60000",
            "--include-main-menu",
            "--no-ax-observer",
            "--cgevent-clicks",
            "--enable-web-accessibility",
            "--no-os-log",
            "--no-screenshots",
            "--screenshot-format", "png",
            "--profile",
            "--",
            "/Applications/Demo.app/Contents/MacOS/Demo",
            "--help",
            "--flag",
        ])
        XCTAssertEqual(cfg.executable, "/Applications/Demo.app/Contents/MacOS/Demo")
        XCTAssertEqual(cfg.arguments, ["-h", "--help", "--help", "--flag"])
        XCTAssertEqual(cfg.environment["FOO"], "bar=baz")
        XCTAssertEqual(cfg.appLogPath, "/tmp/app.log")
        XCTAssertEqual(cfg.launchTimeout, 15.0)
        XCTAssertEqual(cfg.settleTimeout, 0.0)
        XCTAssertEqual(cfg.settleInterval, 0.025)
        XCTAssertEqual(cfg.maxNodes, 1500)
        XCTAssertEqual(cfg.maxDepth, 24)
        XCTAssertEqual(cfg.hangThresholdMs, 2500)
        XCTAssertEqual(cfg.axTimeout, 4.0)
        XCTAssertEqual(cfg.stallTimeoutMs, 60_000)
        XCTAssertTrue(cfg.includeMainMenu)
        XCTAssertFalse(cfg.useAXObserver)
        XCTAssertTrue(cfg.useCGEventClicks)
        XCTAssertTrue(cfg.enableWebAccessibility)
        XCTAssertFalse(cfg.enableOSLog)
        XCTAssertFalse(cfg.screenshots)
        XCTAssertEqual(cfg.screenshotFormat, .png)
        XCTAssertTrue(cfg.profile)
    }

    func testCLIArgumentParserHelpCheckAccessAndErrors() {
        XCTAssertThrowsError(try MacAppConfiguration.parseCLIArguments(["--help"])) { err in
            XCTAssertEqual(err as? MacAppCLIParseError, .helpRequested)
        }
        XCTAssertThrowsError(try MacAppConfiguration.parseCLIArguments(["-h"])) { err in
            XCTAssertEqual(err as? MacAppCLIParseError, .helpRequested)
        }
        XCTAssertThrowsError(try MacAppConfiguration.parseCLIArguments(["--check-access"])) { err in
            XCTAssertEqual(err as? MacAppCLIParseError, .checkAccessRequested)
        }
        for bad in [
            [],
            ["--unknown"],
            ["--max-nodes", "0", "--", "/bin/true"],
            ["--max-depth", "-1", "--", "/bin/true"],
            ["--hang-threshold-ms", "0", "--", "/bin/true"],
            ["--ax-timeout-ms", "0", "--", "/bin/true"],
            ["--screenshot-format", "gif", "--", "/bin/true"],
            ["--env", "NOEQUALS", "--", "/bin/true"],
        ] {
            XCTAssertThrowsError(try MacAppConfiguration.parseCLIArguments(bad), "\(bad)")
        }
    }

    func testStopClearsLaunchedPIDAndIsIdempotent() {
        let driver = MacAppDriver(MacAppConfiguration(executable: "/unused"))
        driver.stop()
        driver.stop()
        XCTAssertEqual(MacAppDriver.launchedPID, 0)
        XCTAssertNil(driver.process)
        XCTAssertNil(driver.app)
        XCTAssertTrue(driver.elementsByPath.isEmpty)
    }

    func testReadStateReportsSignaledExitWithSymbolicSignal() throws {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/bin/sleep")
        proc.arguments = ["10"]
        try proc.run()
        _ = kill(proc.processIdentifier, SIGKILL)
        proc.waitUntilExit()

        var cfg = MacAppConfiguration(executable: "/bin/sleep")
        cfg.enableOSLog = false
        let driver = MacAppDriver(cfg)
        driver.process = proc

        let state = driver.readState()
        guard case .object(let fields) = state,
              case .object(let exitObj)? = fields["exit"]
        else {
            XCTFail("expected exit object in \(state)")
            return
        }
        XCTAssertEqual(fields["running"], .bool(false))
        XCTAssertEqual(fields["responsive"], .bool(true))
        XCTAssertEqual(exitObj["signaled"], .bool(true))
        XCTAssertEqual(exitObj["signal"], .string("SIGKILL"))
    }

    func testSettledStatePreservesLogErrorsAcrossMultiReadSettle() throws {
        let oracles = MacOSOracles(executablePath: "/bin/sh", diagnosticDirs: [], enableOSLog: false)
        let pipe = oracles.prepareOutputPipe(appLogPath: nil)
        defer { oracles.stop() }
        let msg = "Fatal error: unexpectedly found nil while unwrapping an Optional value\n"
        pipe.fileHandleForWriting.write(Data(msg.utf8))
        try? pipe.fileHandleForWriting.close()
        // Allow background pipe reader to classify the line.
        let waitDeadline = Date().addingTimeInterval(1.0)
        while !oracles.hasPendingFatalOrLogErrors() && Date() < waitDeadline {
            Thread.sleep(forTimeInterval: 0.01)
        }
        XCTAssertTrue(oracles.hasPendingFatalOrLogErrors())

        var cfg = MacAppConfiguration(executable: "/unused")
        cfg.settleInterval = 0.005
        cfg.useAXObserver = false
        cfg.enableOSLog = false
        let driver = MacAppDriver(cfg)
        driver.oracles = oracles

        // Multi-read settle (no AXObserver -> >= 2 readState calls) must attach
        // buffered logErrors once on the final state rather than losing them on read #1.
        let state = driver.settledState()
        guard case .object(let fields) = state,
              case .array(let logErrors)? = fields["logErrors"]
        else {
            XCTFail("expected logErrors array in \(state)")
            return
        }
        XCTAssertEqual(logErrors.count, 1)
    }

    func testApplyFastReusePreservesPendingLogErrors() throws {
        let oracles = MacOSOracles(executablePath: "/bin/sleep", diagnosticDirs: [], enableOSLog: false)
        let pipe = oracles.prepareOutputPipe(appLogPath: nil)
        defer { oracles.stop() }

        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/bin/sleep")
        proc.arguments = ["5"]
        try proc.run()
        defer {
            if proc.isRunning { proc.terminate(); proc.waitUntilExit() }
        }

        let msg = "Main Thread Checker: UI API called on a background thread\n"
        pipe.fileHandleForWriting.write(Data(msg.utf8))
        try? pipe.fileHandleForWriting.close()
        let waitDeadline = Date().addingTimeInterval(1.0)
        while !oracles.hasPendingFatalOrLogErrors() && Date() < waitDeadline {
            Thread.sleep(forTimeInterval: 0.01)
        }
        XCTAssertTrue(oracles.hasPendingFatalOrLogErrors())

        var cfg = MacAppConfiguration(executable: "/bin/sleep", arguments: ["5"])
        cfg.settleInterval = 0.005
        cfg.useAXObserver = false
        cfg.screenshots = false
        cfg.enableOSLog = false
        let driver = MacAppDriver(cfg)
        driver.process = proc
        driver.app = AXUIElementCreateApplication(proc.processIdentifier)
        driver.oracles = oracles
        driver.lastSettledState = [
            "running": true, "pid": .int(Int(proc.processIdentifier)), "exit": nil,
            "actionError": nil, "statusItems": [], "windows": [], "menuBar": [],
            "truncated": false, "responsive": true,
        ]
        driver.lastSettled = true

        // Malformed action triggers `canFastReusePreviousState = true`, but pending
        // logErrors must NOT be dropped and must appear on the returned state.
        let state = try driver.apply("UnknownAction")
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        guard case .object(let fields) = state,
              case .array(let logErrors)? = fields["logErrors"]
        else {
            XCTFail("expected logErrors array in \(state)")
            return
        }
        XCTAssertEqual(logErrors.count, 1)
    }
}
#endif
