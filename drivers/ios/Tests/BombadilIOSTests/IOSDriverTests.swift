import BombadilDriver
@testable import BombadilIOS
import Foundation
#if canImport(CoreGraphics)
import CoreGraphics
#endif
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest

final class IOSDriverTests: XCTestCase {
    private func makeExpectedState(
        tree: JSONValue,
        error: String? = nil,
        app: String = "runningForeground",
        responsive: Bool = true,
        crashes: [JSONValue] = [],
        hangs: [JSONValue] = [],
        logErrors: [JSONValue] = [],
        foregroundBundleId: String? = nil,
        pid: Int? = nil,
        alert: JSONValue = .null
    ) -> JSONValue {
        [
            "tree": tree,
            "actionError": error.map(JSONValue.string) ?? .null,
            "appState": .string(app),
            "responsive": .bool(responsive),
            "crashes": .array(crashes),
            "hangs": .array(hangs),
            "logErrors": .array(logErrors),
            "foregroundBundleId": foregroundBundleId.map(JSONValue.string) ?? .null,
            "pid": pid.map(JSONValue.int) ?? .null,
            "alert": alert,
        ]
    }

    private func assertJSONNumber(
        _ actual: JSONValue?,
        equals expected: Double,
        accuracy: Double = 1e-6,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        switch actual {
        case .int(let v)?:
            XCTAssertEqual(Double(v), expected, accuracy: accuracy, file: file, line: line)
        case .double(let v)?:
            XCTAssertEqual(v, expected, accuracy: accuracy, file: file, line: line)
        default:
            XCTFail("expected numeric JSONValue equal to \(expected), got \(String(describing: actual))", file: file, line: line)
        }
    }

    private func readRequestBody(_ request: URLRequest) -> Data? {
        if let d = request.httpBody { return d }
        guard let stream = request.httpBodyStream else { return nil }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buf = [UInt8](repeating: 0, count: 4096)
        while stream.hasBytesAvailable {
            let n = stream.read(&buf, maxLength: buf.count)
            if n <= 0 { break }
            data.append(buf, count: n)
        }
        return data
    }

    func testSessionDistinguishesRejectedUncertainAndFatalUnknownErrors() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var count = 0
        var matches = 1
        var clickFailure: (Int, JSONValue)? = nil
        var appState = 4
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)!.queryItems ?? []
                let excluded = query.first { $0.name == "excluded_attributes" }?.value?.split(separator: ",") ?? []
                var tree: [String: JSONValue] = ["type": "Application", "children": [["type": "StaticText", "value": .int(count)]]]
                if !excluded.contains("visible") { tree["isVisible"] = "1" }
                return (200, .object(tree))
            case ("POST", "/session/test/elements"):
                return (200, .array(Array(repeating: ["element-6066-11e4-a52e-4f735466cecf": "button"], count: matches)))
            case ("POST", "/session/test/element/button/click"):
                if let failure = clickFailure { return failure }
                count += 1
                return (200, .null)
            case ("POST", "/session/test/wda/apps/state"): return (200, .int(appState))
            case ("POST", "/session/test/wda/apps/activate"):
                appState = 4
                return (200, .null)
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.counter")
        options.settleInterval = 0.001
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        func state(_ value: Int, error: String? = nil, app: String = "runningForeground") -> JSONValue {
            makeExpectedState(
                tree: ["type": "Application", "isVisible": "1", "children": [["type": "StaticText", "value": .int(value)]]],
                error: error,
                app: app
            )
        }
        XCTAssertEqual(try driver.start(), state(0))
        XCTAssertTrue(driver.stateMetadata.settled)
        XCTAssertEqual(try driver.apply(["Tap": ["name": "increment"]]), state(1))

        // Ambiguous selector sets notApplied.
        matches = 2
        let ambiguous = "selector matched 2 elements; expected exactly one"
        XCTAssertEqual(try driver.apply(["Tap": ["name": "increment"]]), state(1, error: ambiguous))
        XCTAssertEqual(driver.stateMetadata.notApplied, ambiguous)

        // Pre-tap WDA rejection (element not interactable / stale element reference) sets notApplied.
        matches = 1
        clickFailure = (400, ["error": "element not interactable", "message": "button covered by sheet"])
        XCTAssertEqual(try driver.apply(["Tap": ["name": "increment"]]), state(1, error: "button covered by sheet"))
        XCTAssertEqual(driver.stateMetadata.notApplied, "button covered by sheet")

        clickFailure = (404, ["error": "stale element reference", "message": "element vanished"])
        XCTAssertEqual(try driver.apply(["Tap": ["name": "increment"]]), state(1, error: "element vanished"))
        XCTAssertEqual(driver.stateMetadata.notApplied, "element vanished")

        // Generic WDA "unknown error" is NOT swallowed; it propagates as a fatal driver error.
        clickFailure = (500, ["error": "unknown error", "message": "unexpected XCTest failure"])
        XCTAssertThrowsError(try driver.apply(["Tap": ["name": "increment"]]))

        clickFailure = nil
        count = 3
        XCTAssertEqual(try driver.apply(["Wait": ["ms": 0]]), state(3))
        XCTAssertNil(driver.stateMetadata.notApplied)

        // A crash reads as notRunning, and leaving the foreground as background;
        // Activate brings the app back.
        appState = 1
        XCTAssertEqual(try driver.apply(["Wait": ["ms": 0]]), state(3, app: "notRunning"))
        appState = 3
        XCTAssertEqual(try driver.apply(["Wait": ["ms": 0]]), state(3, app: "runningBackground"))
        XCTAssertEqual(try driver.apply(["Activate": [:]]), state(3))
        XCTAssertNil(driver.stateMetadata.notApplied)

        options.settleTimeout = 0
        let singleSnapshot = IOSDriver(options, session: session, crashReportDirs: [])
        defer { singleSnapshot.stop() }
        XCTAssertEqual(try singleSnapshot.start(), state(3))
        XCTAssertFalse(singleSnapshot.stateMetadata.settled)

        options.excludedAttributes = ["visible", "accessible", "nativeAccessibilityElement"]
        let reduced = IOSDriver(options, session: session, crashReportDirs: [])
        defer { reduced.stop() }
        XCTAssertEqual(
            try reduced.start(),
            makeExpectedState(tree: ["type": "Application", "children": [["type": "StaticText", "value": 3]]])
        )
    }

    func testLateSnapshotDoesNotClaimSettled() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var snapshots = 0
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                snapshots += 1
                if snapshots > 1 { Thread.sleep(forTimeInterval: 0.3) }
                return (200, ["type": "Application"])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0.2
        options.settleInterval = 0.001
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        XCTAssertEqual(try driver.start(), makeExpectedState(tree: ["type": "Application"]))
        XCTAssertFalse(driver.stateMetadata.settled)
    }

    func testSourceReadRetriesOnlyTransientAXServerNotFound() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var transientFailures = 2
        var otherAttempts = 0
        var returnOtherError = false
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                if returnOtherError {
                    otherAttempts += 1
                    return (500, ["error": "invalid session id", "message": "Session does not exist"])
                }
                guard transientFailures == 0 else {
                    transientFailures -= 1
                    return (404, ["error": "stale element reference", "message": "Error getting main window kAXErrorServerNotFound"])
                }
                return (200, ["type": "Application"])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        XCTAssertEqual(try driver.start(), makeExpectedState(tree: ["type": "Application"]))
        XCTAssertEqual(transientFailures, 0)

        // Non-kAXErrorServerNotFound errors must NOT be retried.
        returnOtherError = true
        XCTAssertThrowsError(try driver.apply(["Wait": ["ms": 0]]))
        XCTAssertEqual(otherAttempts, 1)
    }

    func testCoordinateGesturesUseW3CActionsWithPauseAndSkipRedundantTypeClick() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var requests: [(String, String)] = []
        var actionPayloads: [JSONValue] = []
        WebDriverProtocol.respond = { [self] request in
            let method = request.httpMethod ?? ""
            let path = request.url!.path
            requests.append((method, path))
            if path == "/session/test/actions", let body = readRequestBody(request),
                let decoded = try? JSONValue.decode(from: body)
            {
                actionPayloads.append(decoded)
            }
            switch (method, path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"): return (200, ["type": "Application"])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            case ("POST", "/session/test/actions"), ("POST", "/session/test/wda/swipe"): return (200, .null)
            case ("POST", "/session/test/elements"):
                return (200, [["element-6066-11e4-a52e-4f735466cecf": "field"]])
            case ("POST", "/session/test/element/field/value"): return (200, .null)
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0
        options.excludedAttributes = ["visible", "accessible", "nativeAccessibilityElement", "customActions"]
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        _ = try driver.start()
        _ = try driver.apply(["Tap": ["x": 100, "y": 200]])
        _ = try driver.apply(["Swipe": ["direction": "up"]])
        _ = try driver.apply(["Drag": ["fromX": 10, "fromY": 20, "toX": 30, "toY": 40, "duration": 0.1]])
        _ = try driver.apply(["TypeText": ["name": "List Name", "text": "Groceries"]])

        let actionCalls = requests.filter { $0.0 == "POST" && $0.1 == "/session/test/actions" }
        XCTAssertEqual(actionCalls.count, 2)
        // Verify WDA coordinate Tap includes a 40ms pause between pointerDown and pointerUp.
        if case .object(let tapRoot) = actionPayloads.first,
            case .array(let pointers)? = tapRoot["actions"],
            case .object(let pointer)? = pointers.first,
            case .array(let steps)? = pointer["actions"]
        {
            XCTAssertEqual(steps.count, 4)
            XCTAssertEqual(steps[1], ["type": "pointerDown", "button": 0])
            XCTAssertEqual(steps[2], ["type": "pause", "duration": 40])
            XCTAssertEqual(steps[3], ["type": "pointerUp", "button": 0])
        } else {
            XCTFail("expected W3C pointer actions payload for coordinate Tap")
        }
        XCTAssertTrue(requests.contains { $0.0 == "POST" && $0.1 == "/session/test/wda/swipe" })
        // TypeText sends value directly without an extra click round-trip.
        XCTAssertFalse(requests.contains { $0.1.hasSuffix("/click") })
        XCTAssertTrue(requests.contains { $0.0 == "POST" && $0.1 == "/session/test/element/field/value" })
    }

    func testLongPressAndPressButtonActions() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var seenCalls: [(String, JSONValue?)] = []
        WebDriverProtocol.respond = { [self] request in
            let path = request.url!.path
            let decoded = readRequestBody(request).flatMap { try? JSONValue.decode(from: $0) }
            seenCalls.append((path, decoded))
            switch (request.httpMethod, path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"): return (200, ["type": "Application"])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            case ("POST", "/session/test/elements"):
                return (200, [["element-6066-11e4-a52e-4f735466cecf": "qr-node"]])
            case ("POST", "/session/test/wda/touchAndHold"),
                 ("POST", "/session/test/wda/element/qr-node/touchAndHold"),
                 ("POST", "/session/test/wda/pressButton"):
                return (200, .null)
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.wallet")
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        _ = try driver.start()

        // Coordinate LongPress with default 1000ms duration.
        _ = try driver.apply(["LongPress": ["x": 150, "y": 300]])
        // Coordinate LongPress with explicit durationMs.
        _ = try driver.apply(["LongPress": ["x": 150, "y": 300, "durationMs": 750]])
        // Selector LongPress.
        _ = try driver.apply(["LongPress": ["name": "receive_qr", "durationMs": 1200]])
        // PressButton.
        _ = try driver.apply(["PressButton": ["name": "home"]])
        // Invalid PressButton -> malformed / notApplied.
        let badBtn = try driver.apply(["PressButton": ["name": "power"]])
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        if case .object(let obj) = badBtn, case .string(let err)? = obj["actionError"] {
            XCTAssertTrue(err.contains("invalid button name"))
        } else {
            XCTFail("expected actionError for invalid PressButton")
        }

        let coordHold = seenCalls.filter { $0.0 == "/session/test/wda/touchAndHold" }
        XCTAssertEqual(coordHold.count, 2)
        if case .object(let first)? = coordHold[0].1 {
            assertJSONNumber(first["x"], equals: 150.0)
            assertJSONNumber(first["y"], equals: 300.0)
            assertJSONNumber(first["duration"], equals: 1.0)
        } else {
            XCTFail("expected first coordinate LongPress payload")
        }
        if case .object(let second)? = coordHold[1].1 {
            assertJSONNumber(second["x"], equals: 150.0)
            assertJSONNumber(second["y"], equals: 300.0)
            assertJSONNumber(second["duration"], equals: 0.75)
        } else {
            XCTFail("expected second coordinate LongPress payload")
        }

        let elemHold = seenCalls.filter { $0.0 == "/session/test/wda/element/qr-node/touchAndHold" }
        XCTAssertEqual(elemHold.count, 1)
        if case .object(let elemPayload)? = elemHold[0].1 {
            assertJSONNumber(elemPayload["duration"], equals: 1.2)
        } else {
            XCTFail("expected element LongPress payload")
        }

        let pressCalls = seenCalls.filter { $0.0 == "/session/test/wda/pressButton" }
        XCTAssertEqual(pressCalls.count, 1)
        XCTAssertEqual(pressCalls[0].1, ["name": "home"])
    }

    func testXMLSourceFormatParsesTreeWithIsHittableAndBundleId() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }

        let xmlPayload = """
        <?xml version="1.0" encoding="UTF-8"?>
        <AppiumAUT>
          <XCUIElementTypeApplication type="XCUIElementTypeApplication" name="Wallet" label="Wallet" bundleId="com.example.wallet" enabled="true" visible="true" accessible="false" hittable="true" x="0" y="0" width="402" height="874">
            <XCUIElementTypeButton type="XCUIElementTypeButton" name="send_btn" label="Send" enabled="true" visible="true" accessible="true" hittable="true" x="20" y="700" width="362" height="50"/>
            <XCUIElementTypeButton type="XCUIElementTypeButton" name="hidden_btn" label="Hidden" enabled="true" visible="true" accessible="true" hittable="false" x="20" y="760" width="362" height="50"/>
          </XCUIElementTypeApplication>
        </AppiumAUT>
        """

        var seenSettings: [String: JSONValue] = [:]
        var seenFormat: String?
        WebDriverProtocol.respond = { [self] request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"):
                if let body = readRequestBody(request),
                    case .object(let obj) = try JSONValue.decode(from: body),
                    case .object(let settings)? = obj["settings"]
                {
                    seenSettings = settings
                }
                return (200, .null)
            case ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)!.queryItems ?? []
                seenFormat = query.first { $0.name == "format" }?.value
                return (200, .string(xmlPayload))
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            default: throw URLError(.badURL)
            }
        }

        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "com.example.wallet")
        options.sourceFormat = .xml
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }

        let initial = try driver.start()
        XCTAssertEqual(seenFormat, "xml")
        XCTAssertEqual(seenSettings["includeHittableInPageSource"], .bool(true))

        guard case .object(let stateObj) = initial,
            case .object(let tree)? = stateObj["tree"],
            case .array(let children)? = tree["children"],
            children.count == 2,
            case .object(let sendBtn) = children[0],
            case .object(let hiddenBtn) = children[1]
        else {
            return XCTFail("expected parsed XML tree with 2 button children")
        }
        XCTAssertEqual(tree["type"], "Application")
        XCTAssertEqual(tree["bundleId"], "com.example.wallet")
        XCTAssertEqual(tree["isHittable"], "1")
        XCTAssertEqual(tree["rect"], ["x": 0, "y": 0, "width": 402, "height": 874])
        XCTAssertEqual(sendBtn["type"], "Button")
        XCTAssertEqual(sendBtn["name"], "send_btn")
        XCTAssertEqual(sendBtn["isHittable"], "1")
        XCTAssertEqual(sendBtn["isVisible"], "1")
        XCTAssertEqual(sendBtn["isEnabled"], "1")
        XCTAssertEqual(sendBtn["rect"], ["x": 20, "y": 700, "width": 362, "height": 50])
        XCTAssertEqual(hiddenBtn["isHittable"], "0")

        // Also verify IOSXMLSource rejects empty and malformed XML cleanly.
        XCTAssertThrowsError(try IOSXMLSource.parse(""))
        XCTAssertThrowsError(try IOSXMLSource.parse("<XCUIElementTypeApplication>"))
    }

    func testCLIFlagsParseAndForwardArgEnvMaxDepthHangThreshold() throws {
        let parsed = try IOSConfiguration.parseCLIArguments([
            "--bundle-id", "com.example.wallet",
            "--wda-url", "http://127.0.0.1:8101",
            "--arg", "-UITesting",
            "--arg", "--regtest",
            "--arg", "-h",
            "--arg", "--help",
            "--env", "MINT_URL=http://127.0.0.1:3338",
            "--env", "TOKEN=abc=123",
            "--max-depth", "24",
            "--hang-threshold-ms", "4000",
            "--source-format", "xml",
            "--exclude-attributes", "frame,placeholderValue,minValue,maxValue",
            "--settle-timeout-ms", "0",
        ])
        XCTAssertEqual(parsed.bundleIdentifier, "com.example.wallet")
        XCTAssertEqual(parsed.arguments, ["-UITesting", "--regtest", "-h", "--help"])
        XCTAssertEqual(parsed.environment, ["MINT_URL": "http://127.0.0.1:3338", "TOKEN": "abc=123"])
        XCTAssertEqual(parsed.maxDepth, 24)
        XCTAssertEqual(parsed.hangThresholdMs, 4000)
        XCTAssertEqual(parsed.sourceFormat, .xml)
        XCTAssertEqual(parsed.excludedAttributes, ["frame", "placeholderValue", "minValue", "maxValue"])

        XCTAssertThrowsError(try IOSConfiguration.parseCLIArguments(["--help"])) { error in
            XCTAssertEqual(error as? IOSCLIParseError, .helpRequested)
        }
        XCTAssertThrowsError(try IOSConfiguration.parseCLIArguments(["--bundle-id", "a", "-h"])) { error in
            XCTAssertEqual(error as? IOSCLIParseError, .helpRequested)
        }
        XCTAssertThrowsError(try IOSConfiguration.parseCLIArguments(["--bundle-id", "a", "--env", "NO_EQUALS"]))
        XCTAssertThrowsError(try IOSConfiguration.parseCLIArguments(["--bundle-id", "a", "--env", "=VAL"]))
        XCTAssertThrowsError(try IOSConfiguration.parseCLIArguments(["--bundle-id", "a", "--max-depth", "0"]))
        XCTAssertThrowsError(try IOSConfiguration.parseCLIArguments(["--bundle-id", "a", "--source-format", "yaml"]))

        // Verify start() forwards arguments, environment, snapshotMaxDepth, and accessibilityDeadline.
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var sessionBody: JSONValue?
        var settingsBody: JSONValue?
        WebDriverProtocol.respond = { [self] request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"):
                sessionBody = readRequestBody(request).flatMap { try? JSONValue.decode(from: $0) }
                return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"):
                settingsBody = readRequestBody(request).flatMap { try? JSONValue.decode(from: $0) }
                return (200, .null)
            case ("GET", "/session/test/source"):
                return (200, .string("<XCUIElementTypeApplication type=\"XCUIElementTypeApplication\"/>"))
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            case ("DELETE", "/session/test"): return (200, .null)
            default: throw URLError(.badURL)
            }
        }
        let driver = IOSDriver(parsed, session: session, crashReportDirs: [])
        defer { driver.stop() }
        _ = try driver.start()

        if case .object(let sObj)? = sessionBody,
            case .object(let caps)? = sObj["capabilities"],
            case .object(let always)? = caps["alwaysMatch"]
        {
            XCTAssertEqual(always["arguments"], ["-UITesting", "--regtest", "-h", "--help"])
            XCTAssertEqual(always["environment"], ["MINT_URL": "http://127.0.0.1:3338", "TOKEN": "abc=123"])
        } else {
            XCTFail("expected session capabilities body")
        }
        if case .object(let stObj)? = settingsBody,
            case .object(let settings)? = stObj["settings"]
        {
            XCTAssertEqual(settings["snapshotMaxDepth"], 24)
            assertJSONNumber(settings["accessibilityDeadline"], equals: 4.0)
        } else {
            XCTFail("expected appium/settings body")
        }
    }

    func testCrashAndDeadlockInvalidElementStateTriggerOracles() throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("bombadil-ios-crash-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }

        enum Mode { case normal, crashed, deadlocked }
        var mode: Mode = .normal
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/status"): return (200, ["ready": true])
            case ("GET", "/session/test/wda/activeAppInfo"):
                return (200, ["bundleId": "com.example.wallet", "pid": 4242, "name": "Wallet"])
            case ("GET", "/session/test/source"):
                switch mode {
                case .normal: return (200, ["type": "Application", "name": "Wallet"])
                case .crashed:
                    return (400, ["error": "invalid element state", "message": "The application under test with bundle id 'com.example.wallet' is not running, possibly crashed"])
                case .deadlocked:
                    return (400, ["error": "invalid element state", "message": "Application deadlock detected"])
                }
            case ("POST", "/session/test/wda/apps/state"):
                return (200, mode == .crashed ? 1 : 4)
            case ("POST", "/session/test/actions"):
                switch mode {
                case .normal: return (200, .null)
                case .crashed:
                    return (400, ["error": "invalid element state", "message": "The application under test with bundle id 'com.example.wallet' is not running, possibly crashed"])
                case .deadlocked:
                    return (400, ["error": "invalid element state", "message": "Application deadlock detected"])
                }
            default: throw URLError(.badURL)
            }
        }

        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "com.example.wallet")
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session, crashReportDirs: [tempDir])
        defer { driver.stop() }
        _ = try driver.start()

        // 1. Deadlock "invalid element state" during action -> responsive: false + hangs[] (NOT silent actionError).
        mode = .deadlocked
        let hangState = try driver.apply(["Tap": ["x": 50, "y": 50]])
        guard case .object(let hObj) = hangState,
            case .bool(let responsive)? = hObj["responsive"],
            case .array(let hangs)? = hObj["hangs"]
        else { return XCTFail("expected hang state object") }
        XCTAssertFalse(responsive)
        XCTAssertEqual(hangs.count, 1)
        if case .object(let firstHang) = hangs[0] {
            XCTAssertEqual(firstHang["source"], "wda_action")
            XCTAssertEqual(firstHang["recovered"], false)
        } else {
            XCTFail("expected hang event dict")
        }

        // 2. Crash "invalid element state" during action -> appState: "notRunning" + collected .ips crash!
        let ipsContent = """
        {"app_name":"Wallet","bundleID":"com.example.wallet","timestamp":"2026-12-11 19:00:00 +0000","bug_type":"309"}
        {"procName":"Wallet","pid":4242,"exception":{"type":"EXC_CRASH","signal":"SIGABRT","subtype":"SIGABRT"},"termination":{"indicator":"Fatal error"},"asi":{"libsystem_c.dylib":["Fatal error: force unwrap nil"]}}
        """
        try ipsContent.write(
            to: tempDir.appendingPathComponent("Wallet-2026-12-11.ips"),
            atomically: true,
            encoding: .utf8
        )
        mode = .crashed
        let crashState = try driver.apply(["Tap": ["x": 50, "y": 50]])
        guard case .object(let cObj) = crashState,
            case .string(let appState)? = cObj["appState"],
            case .array(let crashes)? = cObj["crashes"]
        else { return XCTFail("expected crash state object") }
        XCTAssertEqual(appState, "notRunning")
        XCTAssertEqual(crashes.count, 1)
        if case .object(let firstCrash) = crashes[0] {
            XCTAssertEqual(firstCrash["process"], "Wallet")
            XCTAssertEqual(firstCrash["signal"], "SIGABRT")
        } else {
            XCTFail("expected crash event dict")
        }
    }

    func testSourceHangDetectionEmitsUnresponsiveStateInsteadOfDriverError() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }

        enum SourceBehavior { case fast, slowRecover, unresponsiveError }
        var behavior: SourceBehavior = .fast
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/status"): return (200, ["ready": true])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            case ("GET", "/session/test/source"):
                switch behavior {
                case .fast:
                    return (200, ["type": "Application"])
                case .slowRecover:
                    Thread.sleep(forTimeInterval: 0.12)
                    return (200, ["type": "Application"])
                case .unresponsiveError:
                    return (500, ["error": "unknown error", "message": "The application with process identifier 123 did not confirm its main run loop is responsive within 5.0 second(s) and is likely in an unresponsive state."])
                }
            default: throw URLError(.badURL)
            }
        }

        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0
        options.hangThresholdMs = 80
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        _ = try driver.start()

        // 1. Slow recovery >= hangThresholdMs -> responsive: false, recovered: true.
        behavior = .slowRecover
        let slowState = try driver.apply(["Wait": ["ms": 0]])
        if case .object(let obj) = slowState,
            case .bool(let resp)? = obj["responsive"],
            case .array(let hangs)? = obj["hangs"],
            case .object(let first)? = hangs.first
        {
            XCTAssertFalse(resp)
            XCTAssertEqual(first["source"], "wda_source")
            XCTAssertEqual(first["recovered"], true)
        } else {
            XCTFail("expected slow-recovery hang state")
        }

        // 2. WDA accessibilityDeadline unresponsive error while WDA /status is alive -> responsive: false, recovered: false (no driver error!).
        behavior = .unresponsiveError
        let hungState = try driver.apply(["Wait": ["ms": 0]])
        XCTAssertFalse(driver.stateMetadata.settled)
        if case .object(let obj) = hungState,
            case .bool(let resp)? = obj["responsive"],
            case .array(let hangs)? = obj["hangs"],
            case .object(let first)? = hangs.first
        {
            XCTAssertFalse(resp)
            XCTAssertEqual(first["source"], "wda_source")
            XCTAssertEqual(first["recovered"], false)
        } else {
            XCTFail("expected unresponsive hang state")
        }
    }

    func testActiveAppPidChangeAlertAndSteadyStateAppStateSkip() throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("bombadil-ios-pid-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }

        var appStateCalls = 0
        var activeBundle = "com.example.wallet"
        var activePid = 1001
        var rootName = "Wallet"
        var hasAlert = false
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                return (200, ["type": "Application", "name": .string(rootName), "rect": ["x": 0, "y": 0, "width": 402, "height": 874]])
            case ("POST", "/session/test/wda/apps/state"):
                appStateCalls += 1
                return (200, 4)
            case ("GET", "/session/test/wda/activeAppInfo"):
                return (200, ["bundleId": .string(activeBundle), "pid": .int(activePid), "name": .string(rootName)])
            case ("GET", "/session/test/alert/text"):
                return hasAlert ? (200, "Allow Notifications?") : (404, ["error": "no such alert", "message": "no alert"])
            case ("GET", "/session/test/wda/alert/buttons"):
                return hasAlert ? (200, ["Don't Allow", "Allow"]) : (404, ["error": "no such alert", "message": "no alert"])
            case ("POST", "/session/test/actions"), ("POST", "/session/test/wda/apps/activate"):
                return (200, .null)
            default: throw URLError(.badURL)
            }
        }

        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "com.example.wallet")
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session, crashReportDirs: [tempDir])
        defer { driver.stop() }

        // Start learns targetAppRootName ("Wallet") and trackedPid (1001), calling apps/state once.
        let initial = try driver.start()
        XCTAssertEqual(appStateCalls, 1)
        if case .object(let obj) = initial {
            XCTAssertEqual(obj["foregroundBundleId"], "com.example.wallet")
            XCTAssertEqual(obj["pid"], 1001)
            XCTAssertEqual(obj["alert"], .null)
        }

        // Steady-state step with matching root Application SKIPS redundant POST /wda/apps/state!
        _ = try driver.apply(["Tap": ["x": 100, "y": 200]])
        XCTAssertEqual(appStateCalls, 1)

        // Switching to SpringBoard with an alert triggers apps/state, activeAppInfo, and alert read.
        rootName = "SpringBoard"
        activeBundle = "com.apple.springboard"
        activePid = 55
        hasAlert = true
        let alertState = try driver.apply(["Tap": ["x": 100, "y": 200]])
        XCTAssertEqual(appStateCalls, 2)
        if case .object(let obj) = alertState {
            XCTAssertEqual(obj["foregroundBundleId"], "com.apple.springboard")
            XCTAssertEqual(obj["alert"], ["text": "Allow Notifications?", "buttons": ["Don't Allow", "Allow"]])
        } else {
            XCTFail("expected alert state")
        }

        // Silent crash + relaunch: app returns to foreground with a NEW PID (2002) and .ips from PID 1001.
        let ipsContent = """
        {"app_name":"Wallet","bundleID":"com.example.wallet","timestamp":"2026-12-11 19:05:00 +0000","bug_type":"309"}
        {"procName":"Wallet","pid":1001,"termination":{"signal":"SIGSEGV"},"exception":{"type":"EXC_BAD_ACCESS"}}
        """
        try ipsContent.write(
            to: tempDir.appendingPathComponent("Wallet-relaunch.ips"),
            atomically: true,
            encoding: .utf8
        )
        rootName = "Wallet"
        activeBundle = "com.example.wallet"
        activePid = 2002
        hasAlert = false
        let relaunchState = try driver.apply(["Activate": [:]])
        if case .object(let obj) = relaunchState, case .array(let crashes)? = obj["crashes"] {
            XCTAssertEqual(obj["pid"], 2002)
            XCTAssertEqual(crashes.count, 1)
        } else {
            XCTFail("expected crash collection on silent PID change")
        }
    }

    func testMJPEGScreencastParsesChunkedAndMultipartFrames() {
        let stream = MJPEGScreencast(url: URL(string: "http://127.0.0.1:9100")!)
        let frame1 = Data([0xff, 0xd8, 0xff, 0xe0, 0x01, 0x02, 0xff, 0xd9])
        let frame2 = Data([0xff, 0xd8, 0xff, 0xe1, 0x03, 0x04, 0x05, 0xff, 0xd9])

        var payload = Data("preamble-without-length\r\n\r\n".utf8)
        payload.append(Data("--BoundaryString\r\nContent-Type: image/jpeg\r\nContent-Length: \(frame1.count)\r\n\r\n".utf8))
        payload.append(frame1)
        payload.append(Data("\r\n--BoundaryString\r\nContent-Type: image/jpeg\r\nContent-Length: \(frame2.count)\r\n\r\n".utf8))
        payload.append(frame2)

        // Feed in small chunks to verify reassembly across TCP packets.
        for start in stride(from: 0, to: payload.count, by: 7) {
            let end = min(start + 7, payload.count)
            stream.ingest(Data(payload[start..<end]))
        }
        XCTAssertEqual(stream.latestJPEG(since: 0), frame2)

        // Also verify Darwin CFNetwork demuxed part mode (`image/jpeg` per part).
        let partStream = MJPEGScreencast(url: URL(string: "http://127.0.0.1:9100")!)
        partStream.beginPart(expectedLength: frame1.count)
        partStream.ingestPart(Data(frame1.prefix(4)))
        partStream.ingestPart(Data(frame1.dropFirst(4)))
        XCTAssertEqual(partStream.latestJPEG(since: 0), frame1)
        partStream.beginPart(expectedLength: nil)
        partStream.ingestPart(frame2)
        partStream.beginPart(expectedLength: nil)
        XCTAssertEqual(partStream.latestJPEG(since: 0), frame2)
    }

    func testMJPEGScreencastStaleSessionInvalidationDoesNotPoisonActiveStream() {
        let stream = MJPEGScreencast(url: URL(string: "http://127.0.0.1:1")!)
        stream.start()
        defer { stream.stop() }
        let frame = Data([0xff, 0xd8, 0xff, 0xe0, 0x01, 0x02, 0xff, 0xd9])
        stream.beginPart(expectedLength: frame.count)
        stream.ingestPart(frame)
        XCTAssertTrue(stream.isHealthy)

        // Simulate a stale prior URLSession finishing invalidation after reconnect.
        let staleSession = URLSession(configuration: .ephemeral)
        defer { staleSession.invalidateAndCancel() }
        stream.urlSession(staleSession, didBecomeInvalidWithError: nil)
        XCTAssertTrue(stream.isHealthy, "stale URLSession invalidation must not poison active MJPEG stream")

        // Stale task data/response callbacks from an old session must also be ignored.
        let staleTask = staleSession.dataTask(with: URL(string: "http://127.0.0.1:1")!)
        let staleFrame = Data([0xff, 0xd8, 0xff, 0xe1, 0x09, 0x09, 0xff, 0xd9])
        let stalePayload = Data("--BoundaryString\r\nContent-Type: image/jpeg\r\nContent-Length: \(staleFrame.count)\r\n\r\n".utf8) + staleFrame
        stream.urlSession(staleSession, dataTask: staleTask, didReceive: stalePayload)
        XCTAssertEqual(stream.latestJPEG(since: 0), frame, "stale task bytes must not overwrite active frame")
    }

    func testSimulatorHIDEdgeDetectionAndViewportResolution() {
        let portrait = CGSize(width: 402, height: 874)
        let landscape = CGSize(width: 874, height: 402)

        // Inward drags starting within 15pt of each edge map to the expected IndigoHIDEdge.
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 5, y: 400), to: CGPoint(x: 200, y: 400), viewportSize: portrait),
            SimulatorHIDClient.edgeLeft
        )
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 395, y: 400), to: CGPoint(x: 200, y: 400), viewportSize: portrait),
            SimulatorHIDClient.edgeRight
        )
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 200, y: 8), to: CGPoint(x: 200, y: 250), viewportSize: portrait),
            SimulatorHIDClient.edgeTop
        )
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 200, y: 865), to: CGPoint(x: 200, y: 500), viewportSize: portrait),
            SimulatorHIDClient.edgeBottom
        )

        // Interior drags and outward drags stay edgeNone.
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 100, y: 400), to: CGPoint(x: 300, y: 400), viewportSize: portrait),
            SimulatorHIDClient.edgeNone
        )
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 10, y: 400), to: CGPoint(x: 2, y: 400), viewportSize: portrait),
            SimulatorHIDClient.edgeNone
        )
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 5, y: 5), to: CGPoint(x: 20, y: 200), viewportSize: portrait),
            SimulatorHIDClient.edgeTop
        )
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 5, y: 5), to: CGPoint(x: 200, y: 20), viewportSize: portrait),
            SimulatorHIDClient.edgeLeft
        )
        XCTAssertEqual(
            SimulatorHIDClient.edgeForDrag(from: CGPoint(x: 5, y: 400), to: CGPoint(x: 200, y: 400), viewportSize: .zero),
            SimulatorHIDClient.edgeNone
        )

        // Viewport resolution prefers valid landscape override over portrait fallback.
        XCTAssertEqual(SimulatorHIDClient.resolveViewportSize(landscape, fallback: portrait), landscape)
        XCTAssertEqual(SimulatorHIDClient.resolveViewportSize(nil, fallback: portrait), portrait)
        XCTAssertEqual(SimulatorHIDClient.resolveViewportSize(.zero, fallback: portrait), portrait)
        XCTAssertEqual(
            SimulatorHIDClient.resolveViewportSize(CGSize(width: -10, height: 400), fallback: portrait),
            portrait
        )
    }

    func testScreenshotBlobFallsBackToHTTPPNGWhenMJPEGUnavailable() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        let fakePNG = Data([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x01, 0x02])
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"): return (200, ["type": "Application"])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            case ("GET", "/session/test/screenshot"): return (200, .string(fakePNG.base64EncodedString()))
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0
        options.screenshots = true
        // Point MJPEG at an unreachable closed local port so fallback triggers cleanly.
        options.mjpegURL = URL(string: "http://127.0.0.1:1")
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        _ = try driver.start()
        guard let blob = driver.screenshotBlob() else {
            return XCTFail("expected HTTP PNG fallback screenshot")
        }
        XCTAssertEqual(blob.mediaType, "image/png")
        XCTAssertEqual(blob.data, fakePNG)

        // Subsequent fallback calls must fail fast (0 ms MJPEG wait) rather than
        // blocking 250 ms per step on the dead socket.
        let t0 = ContinuousClock.now
        for _ in 0..<5 {
            let nextBlob = driver.screenshotBlob()
            XCTAssertEqual(nextBlob?.data, fakePNG)
        }
        let elapsed = t0.duration(to: ContinuousClock.now)
        XCTAssertLessThan(elapsed, .milliseconds(200), "dead MJPEG stream should fail fast without 250ms per-step waits")
    }

    func testCustomActionsExcludedByDefaultAndJSONSettingsTuned() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var seenSourceQueries: [String] = []
        var seenSettingsList: [[String: JSONValue]] = []
        WebDriverProtocol.respond = { [self] request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"):
                if let body = readRequestBody(request),
                    case .object(let obj) = try JSONValue.decode(from: body),
                    case .object(let settings)? = obj["settings"]
                {
                    seenSettingsList.append(settings)
                }
                return (200, .null)
            case ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)!.queryItems ?? []
                seenSourceQueries.append(query.first { $0.name == "excluded_attributes" }?.value ?? "")
                return (200, ["type": "Application"])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            default: throw URLError(.badURL)
            }
        }
        var defaults = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        defaults.settleTimeout = 0
        XCTAssertFalse(defaults.simulatorHID, "SimulatorHID must be opt-in (default off)")
        let defaultDriver = IOSDriver(defaults, session: session, crashReportDirs: [])
        defer { defaultDriver.stop() }
        _ = try defaultDriver.start()
        XCTAssertEqual(seenSettingsList.last?["includeCustomActionsInPageSource"], .bool(false))
        XCTAssertEqual(seenSettingsList.last?["includeHittableInPageSource"], .bool(false))
        assertJSONNumber(seenSettingsList.last?["accessibilityDeadline"], equals: 5.0)
        XCTAssertNil(seenSettingsList.last?["mjpegServerFramerate"])
        XCTAssertEqual(seenSourceQueries.last, "customActions")

        // When settling is enabled (even without --screenshots), MJPEG is configured at 15 FPS & 50% scale.
        var settlingNoShots = defaults
        settlingNoShots.settleTimeout = 1.0
        settlingNoShots.screenshots = false
        let settleDriver = IOSDriver(settlingNoShots, session: session, crashReportDirs: [])
        defer { settleDriver.stop() }
        _ = try settleDriver.start()
        XCTAssertEqual(seenSettingsList.last?["mjpegServerFramerate"], .int(15))
        XCTAssertEqual(seenSettingsList.last?["mjpegScalingFactor"], .int(50))

        // When --screenshots is enabled with --settle-timeout-ms 0, MJPEG is capped at 5 FPS.
        var shotsNoSettle = defaults
        shotsNoSettle.settleTimeout = 0
        shotsNoSettle.screenshots = true
        shotsNoSettle.mjpegURL = URL(string: "http://127.0.0.1:1")
        let shotsDriver = IOSDriver(shotsNoSettle, session: session, crashReportDirs: [])
        defer { shotsDriver.stop() }
        _ = try shotsDriver.start()
        XCTAssertEqual(seenSettingsList.last?["mjpegServerFramerate"], .int(5))
        XCTAssertEqual(seenSettingsList.last?["mjpegScalingFactor"], .int(50))

        var optIn = defaults
        optIn.includeCustomActions = true
        let optInDriver = IOSDriver(optIn, session: session, crashReportDirs: [])
        defer { optInDriver.stop() }
        _ = try optInDriver.start()
        XCTAssertEqual(seenSettingsList.last?["includeCustomActionsInPageSource"], .bool(true))
        XCTAssertEqual(seenSourceQueries.last, "")
    }

    func testNotAppliedMissingElementReReadsFreshStateWhileMalformedRefreshesAppState() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var version = 0
        var sourceReads = 0
        var appStateCode = 4
        var elementsError: (Int, JSONValue)? = nil
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                sourceReads += 1
                return (200, ["type": "Application", "version": .int(version)])
            case ("POST", "/session/test/wda/apps/state"): return (200, .int(appStateCode))
            case ("POST", "/session/test/elements"):
                if let elementsError { return elementsError }
                return (200, [])
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session, crashReportDirs: [])
        defer { driver.stop() }
        XCTAssertEqual(try driver.start(), makeExpectedState(tree: ["type": "Application", "version": 0]))
        XCTAssertEqual(sourceReads, 1)

        // Malformed/unknown action reuses lastTree without an extra GET /source,
        // BUT still refreshes appState so an asynchronous crash is never hidden!
        version = 1
        appStateCode = 1
        let malformedState = try driver.apply(["UnknownAction": [:]])
        XCTAssertEqual(
            malformedState,
            makeExpectedState(
                tree: ["type": "Application", "version": 0],
                error: "unknown action UnknownAction",
                app: "notRunning"
            )
        )
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        XCTAssertEqual(sourceReads, 1)
        appStateCode = 4

        // Missing selector (0 matches) sets notApplied AND re-reads fresh state (version 1).
        let missState = try driver.apply(["Tap": ["name": "gone"]])
        XCTAssertEqual(
            missState,
            makeExpectedState(
                tree: ["type": "Application", "version": 1],
                error: "selector matched 0 elements; expected exactly one"
            )
        )
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        XCTAssertEqual(sourceReads, 2)

        // WDA `no such element` error also sets notApplied AND re-reads fresh state (version 2).
        version = 2
        elementsError = (404, ["error": "no such element", "message": "element disappeared"])
        let wdaMissState = try driver.apply(["Tap": ["name": "gone"]])
        XCTAssertEqual(
            wdaMissState,
            makeExpectedState(
                tree: ["type": "Application", "version": 2],
                error: "element disappeared"
            )
        )
        XCTAssertEqual(driver.stateMetadata.notApplied, "element disappeared")
        XCTAssertEqual(sourceReads, 3)
    }

    func testMJPEGScreencastVisualQuietDetectsDamageAndSettles() {
        let stream = MJPEGScreencast(url: URL(string: "http://127.0.0.1:9100")!)
        let frameA = Data([0xff, 0xd8, 0xff, 0xe0, 0x01, 0x02, 0xff, 0xd9])
        let frameB = Data([0xff, 0xd8, 0xff, 0xe0, 0x03, 0x04, 0xff, 0xd9])

        func feed(_ frame: Data) {
            stream.beginPart(expectedLength: frame.count)
            stream.ingestPart(frame)
        }

        feed(frameA)
        XCTAssertTrue(stream.isHealthy)

        let actionDone = DispatchTime.now().uptimeNanoseconds
        let bg = DispatchQueue.global()
        bg.asyncAfter(deadline: .now() + .milliseconds(10)) { feed(frameB) } // damage
        bg.asyncAfter(deadline: .now() + .milliseconds(25)) { feed(frameB) } // same
        bg.asyncAfter(deadline: .now() + .milliseconds(45)) { feed(frameB) } // quiet >= 25ms

        let result = stream.waitForVisualQuiet(
            since: actionDone,
            quietDuration: 0.025,
            deadline: ContinuousClock.now.advanced(by: .milliseconds(500))
        )
        XCTAssertTrue(result.mjpegHealthy)
        XCTAssertTrue(result.settled)
        XCTAssertEqual(result.damageCount, 1)
    }
}

private final class WebDriverProtocol: URLProtocol {
    static var respond: ((URLRequest) throws -> (Int, JSONValue))?
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        do {
            let (status, value) = try Self.respond!(request)
            let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: try JSONEncoder().encode(JSONValue.object(["value": value])))
            client?.urlProtocolDidFinishLoading(self)
        } catch { client?.urlProtocol(self, didFailWithError: error) }
    }
    override func stopLoading() {}
}
