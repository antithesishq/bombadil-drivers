import BombadilDriver
@testable import BombadilIOS
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest

final class IOSDriverTests: XCTestCase {
    func testSessionDistinguishesRejectedAndUncertainActions() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var count = 0
        var matches = 1
        var failAfterTap = false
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
                count += 1
                return failAfterTap ? (500, ["error": "unknown error", "message": "reply failed after tapping"]) : (200, .null)
            case ("POST", "/session/test/wda/apps/state"): return (200, .int(appState))
            case ("POST", "/session/test/wda/apps/activate"):
                appState = 4
                return (200, .null)
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.counter")
        options.settleInterval = 0.001
        let driver = IOSDriver(options, session: session)
        defer { driver.stop() }
        func state(_ value: Int, error: String? = nil, app: String = "runningForeground") -> JSONValue {
            ["tree": ["type": "Application", "isVisible": "1", "children": [["type": "StaticText", "value": .int(value)]]],
             "actionError": error.map(JSONValue.string) ?? .null,
             "appState": .string(app)]
        }
        XCTAssertEqual(try driver.start(), state(0))
        XCTAssertTrue(driver.stateMetadata.settled)
        XCTAssertEqual(try driver.apply(["Tap": ["name": "increment"]]), state(1))
        matches = 2
        let ambiguous = "selector matched 2 elements; expected exactly one"
        XCTAssertEqual(try driver.apply(["Tap": ["name": "increment"]]), state(1, error: ambiguous))
        XCTAssertEqual(driver.stateMetadata.notApplied, ambiguous)
        matches = 1
        failAfterTap = true
        XCTAssertEqual(try driver.apply(["Tap": ["name": "increment"]]), state(2, error: "reply failed after tapping"))
        XCTAssertNil(driver.stateMetadata.notApplied)
        failAfterTap = false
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
        let singleSnapshot = IOSDriver(options, session: session)
        defer { singleSnapshot.stop() }
        XCTAssertEqual(try singleSnapshot.start(), state(3))
        XCTAssertFalse(singleSnapshot.stateMetadata.settled)

        options.excludedAttributes = ["visible", "accessible", "nativeAccessibilityElement"]
        let reduced = IOSDriver(options, session: session)
        defer { reduced.stop() }
        XCTAssertEqual(try reduced.start(), [
            "tree": ["type": "Application", "children": [["type": "StaticText", "value": 3]]],
            "actionError": .null,
            "appState": "runningForeground",
        ])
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
        let driver = IOSDriver(options, session: session)
        defer { driver.stop() }
        XCTAssertEqual(try driver.start(), ["tree": ["type": "Application"], "actionError": .null, "appState": "runningForeground"])
        XCTAssertFalse(driver.stateMetadata.settled)
    }

    func testSourceReadRetriesWhileAppAccessibilityReturns() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var failures = 2
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                guard failures == 0 else {
                    failures -= 1
                    return (404, ["error": "stale element reference", "message": "Error getting main window kAXErrorServerNotFound"])
                }
                return (200, ["type": "Application"])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session)
        defer { driver.stop() }
        XCTAssertEqual(try driver.start(), ["tree": ["type": "Application"], "actionError": .null, "appState": "runningForeground"])
        XCTAssertEqual(failures, 0)
    }

    func testCoordinateGesturesUseW3CActionsAndSkipRedundantTypeClick() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var requests: [(String, String)] = []
        WebDriverProtocol.respond = { request in
            let method = request.httpMethod ?? ""
            let path = request.url!.path
            requests.append((method, path))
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
        let driver = IOSDriver(options, session: session)
        defer { driver.stop() }
        _ = try driver.start()
        _ = try driver.apply(["Tap": ["x": 100, "y": 200]])
        _ = try driver.apply(["Swipe": ["direction": "up"]])
        _ = try driver.apply(["Drag": ["fromX": 10, "fromY": 20, "toX": 30, "toY": 40, "duration": 0.1]])
        _ = try driver.apply(["TypeText": ["name": "List Name", "text": "Groceries"]])

        let actionCalls = requests.filter { $0.0 == "POST" && $0.1 == "/session/test/actions" }
        XCTAssertEqual(actionCalls.count, 2)
        XCTAssertTrue(requests.contains { $0.0 == "POST" && $0.1 == "/session/test/wda/swipe" })
        // TypeText sends value directly without an extra click round-trip.
        XCTAssertFalse(requests.contains { $0.1.hasSuffix("/click") })
        XCTAssertTrue(requests.contains { $0.0 == "POST" && $0.1 == "/session/test/element/field/value" })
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
        let driver = IOSDriver(options, session: session)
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

    func testCustomActionsExcludedByDefaultAndOptInRestoresIt() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var seenSourceQueries: [String] = []
        var seenIncludeCustomActions: [Bool] = []
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"):
                let bodyData: Data? = {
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
                }()
                if let body = bodyData,
                   case .object(let obj) = try JSONValue.decode(from: body),
                   case .object(let settings)? = obj["settings"],
                   case .bool(let flag)? = settings["includeCustomActionsInPageSource"]
                {
                    seenIncludeCustomActions.append(flag)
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
        let defaultDriver = IOSDriver(defaults, session: session)
        defer { defaultDriver.stop() }
        _ = try defaultDriver.start()
        XCTAssertEqual(seenIncludeCustomActions.last, false)
        XCTAssertEqual(seenSourceQueries.last, "customActions")

        var optIn = defaults
        optIn.includeCustomActions = true
        let optInDriver = IOSDriver(optIn, session: session)
        defer { optInDriver.stop() }
        _ = try optInDriver.start()
        XCTAssertEqual(seenIncludeCustomActions.last, true)
        XCTAssertEqual(seenSourceQueries.last, "")
    }

    func testNotAppliedMissingElementReReadsFreshStateWhileMalformedReusesLastTree() throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [WebDriverProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel(); WebDriverProtocol.respond = nil }
        var version = 0
        var sourceReads = 0
        var elementsError: (Int, JSONValue)? = nil
        WebDriverProtocol.respond = { request in
            switch (request.httpMethod, request.url!.path) {
            case ("POST", "/session"): return (200, ["sessionId": "test"])
            case ("POST", "/session/test/appium/settings"), ("DELETE", "/session/test"): return (200, .null)
            case ("GET", "/session/test/source"):
                sourceReads += 1
                return (200, ["type": "Application", "version": .int(version)])
            case ("POST", "/session/test/wda/apps/state"): return (200, 4)
            case ("POST", "/session/test/elements"):
                if let elementsError { return elementsError }
                return (200, [])
            default: throw URLError(.badURL)
            }
        }
        var options = IOSConfiguration(serverURL: URL(string: "http://wda.test")!, bundleIdentifier: "example.app")
        options.settleTimeout = 0
        let driver = IOSDriver(options, session: session)
        defer { driver.stop() }
        XCTAssertEqual(try driver.start(), ["tree": ["type": "Application", "version": 0], "actionError": .null, "appState": "runningForeground"])
        XCTAssertEqual(sourceReads, 1)

        // Malformed/unknown action reuses lastTree without an extra GET /source.
        version = 1
        let malformedState = try driver.apply(["UnknownAction": [:]])
        XCTAssertEqual(malformedState, ["tree": ["type": "Application", "version": 0], "actionError": "unknown action UnknownAction", "appState": "runningForeground"])
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        XCTAssertEqual(sourceReads, 1)

        // Missing selector (0 matches) sets notApplied AND re-reads fresh state (version 1).
        let missState = try driver.apply(["Tap": ["name": "gone"]])
        XCTAssertEqual(missState, ["tree": ["type": "Application", "version": 1], "actionError": "selector matched 0 elements; expected exactly one", "appState": "runningForeground"])
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        XCTAssertEqual(sourceReads, 2)

        // WDA `no such element` error also sets notApplied AND re-reads fresh state (version 2).
        version = 2
        elementsError = (404, ["error": "no such element", "message": "element disappeared"])
        let wdaMissState = try driver.apply(["Tap": ["name": "gone"]])
        XCTAssertEqual(wdaMissState, ["tree": ["type": "Application", "version": 2], "actionError": "element disappeared", "appState": "runningForeground"])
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
