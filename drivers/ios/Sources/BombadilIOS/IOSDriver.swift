import BombadilDriver
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public struct IOSConfiguration {
    public var serverURL: URL
    public var bundleIdentifier: String
    public var arguments: [String] = []
    public var environment: [String: String] = [:]
    public var requestTimeout: TimeInterval = 30
    public var settleTimeout: TimeInterval = 3
    public var settleInterval: TimeInterval = 0.03
    public var maxDepth = 50
    /// Omit selected WDA attributes from state and stability comparisons.
    /// `customActions` is also excluded by default unless `includeCustomActions`
    /// is set to `true`.
    public var excludedAttributes: [String] = []
    /// Include WDA `customActions` in page source snapshots (off by default
    /// because querying custom actions adds ~80 ms per snapshot).
    public var includeCustomActions = false
    public var screenshots = false
    /// Optional WDA `defaultAlertAction` (`"accept"` or `"dismiss"`) to
    /// automatically clear blocking OS permission sheets / system alerts.
    public var autoDismissAlerts: String? = nil
    public var profile = false
    public var stallTimeoutMs = 90_000

    public init(serverURL: URL, bundleIdentifier: String) {
        self.serverURL = serverURL
        self.bundleIdentifier = bundleIdentifier
    }
}

/// Black-box iOS driver. WebDriverAgent runs in a separate XCTest runner,
/// not in the application under test. Its HTTP endpoint must be dedicated
/// to this driver: creating a WDA session replaces the previous session.
public final class IOSDriver: BombadilDriver {
    public let name = "bombadil-ios"
    public var stallTimeoutMs: Int? { configuration.stallTimeoutMs }
    public var profilingEnabled: Bool { configuration.profile }
    public private(set) var stateMetadata = StateMetadata(settled: false)

    private let configuration: IOSConfiguration
    private let session: URLSession
    private let ownsSession: Bool
    private let jsonEncoder = JSONEncoder()
    private let effectiveExcludedAttributes: [String]
    private let sourceQuery: [URLQueryItem]
    private var sessionID: String?
    private var lastTree: JSONValue?
    private var lastTreeChanged = true
    private var lastSettled = false
    private var lastObservationStarted: UInt64 = 0
    private var actionAttempted = false
    private var actionError: String?
    private var stepIndex = 0
    private var lastStepFinishedNs: UInt64 = 0
    private var lastApplyFinishedNs: UInt64 = 0
    private var lastBase64DecodeNs: UInt64 = 0

    private final class HTTPMetricsCollector: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        private let lock = NSLock()
        private var connectMs: Double = -1
        private var ttfbMs: Double = -1
        private var downloadMs: Double = -1
        private var reused: Bool = false
        private var collected: Bool = false

        func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
            guard let tx = metrics.transactionMetrics.last else { return }
            lock.lock()
            reused = tx.isReusedConnection
            if let c0 = tx.connectStartDate, let c1 = tx.connectEndDate {
                connectMs = max(0, c1.timeIntervalSince(c0) * 1000)
            } else {
                connectMs = 0
            }
            if let r1 = tx.requestEndDate, let s0 = tx.responseStartDate {
                ttfbMs = max(0, s0.timeIntervalSince(r1) * 1000)
            }
            if let s0 = tx.responseStartDate, let s1 = tx.responseEndDate {
                downloadMs = max(0, s1.timeIntervalSince(s0) * 1000)
            }
            collected = true
            lock.unlock()
        }

        func snapshot() -> (collected: Bool, connectMs: Double, ttfbMs: Double, downloadMs: Double, reused: Bool) {
            lock.lock()
            let result = (collected, connectMs, ttfbMs, downloadMs, reused)
            lock.unlock()
            return result
        }
    }

    private enum Failure: Error, CustomStringConvertible {
        /// Syntactic/static action error where the UI was not queried or mutated
        /// and reusing `lastTree` is sound.
        case malformed(String)
        /// Runtime selector miss/ambiguity where the UI may have changed since
        /// `lastTree`; must re-read a fresh state snapshot.
        case rejected(String)
        case backend(String)
        var description: String {
            switch self {
            case .malformed(let message), .rejected(let message), .backend(let message): return message
            }
        }
    }

    private struct WebDriverError: Error, CustomStringConvertible {
        let code: String
        let description: String
    }

    // The completion writes once, then signals. The caller reads only after
    // the signal; on timeout it never reads the result. The task retains it.
    private final class PendingResponse: @unchecked Sendable {
        let completed = DispatchSemaphore(value: 0)
        var result: Result<(Data, HTTPURLResponse), Error>?
    }

    public init(_ configuration: IOSConfiguration, session: URLSession? = nil) {
        self.configuration = configuration
        if let session {
            self.session = session
            self.ownsSession = false
        } else {
            let config = URLSessionConfiguration.ephemeral
            config.urlCache = nil
            config.requestCachePolicy = .reloadIgnoringLocalCacheData
            config.httpCookieStorage = nil
            config.httpShouldSetCookies = false
            config.timeoutIntervalForRequest = configuration.requestTimeout
            self.session = URLSession(configuration: config)
            self.ownsSession = true
        }
        var excluded = configuration.excludedAttributes
        if !configuration.includeCustomActions && !excluded.contains("customActions") {
            excluded.append("customActions")
        }
        self.effectiveExcludedAttributes = excluded
        var query = [URLQueryItem(name: "format", value: "json")]
        if !excluded.isEmpty {
            query.append(URLQueryItem(name: "excluded_attributes", value: excluded.joined(separator: ",")))
        }
        sourceQuery = query
    }

    public func start() throws -> JSONValue {
        stepIndex = 0
        lastStepFinishedNs = 0
        lastApplyFinishedNs = 0
        let started = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        defer {
            if configuration.profile {
                let now = DispatchTime.now().uptimeNanoseconds
                lastApplyFinishedNs = now
                lastStepFinishedNs = now
                profile("start", since: started, details: "step=0")
            }
        }
        let response = try request("POST", "session", body: [
            "capabilities": ["alwaysMatch": [
                "bundleId": .string(configuration.bundleIdentifier),
                "arguments": .array(configuration.arguments.map(JSONValue.string)),
                "environment": .object(configuration.environment.mapValues(JSONValue.string)),
                "forceAppLaunch": true,
                "shouldTerminateApp": true,
                "waitForIdleTimeout": 0,
            ]],
        ])
        guard case .object(let fields) = response,
            case .string(let identifier)? = fields["sessionId"], !identifier.isEmpty
        else { throw Failure.backend("WebDriverAgent returned no session ID") }
        sessionID = identifier
        let excluded = Set(effectiveExcludedAttributes)
        var settings: [String: JSONValue] = [
            "waitForIdleTimeout": 0,
            "animationCoolOffTimeout": 0,
            "reduceMotion": true,
            "shouldUseCompactResponses": true,
            "maxTypingFrequency": 300,
            "keyboardAutocorrection": false,
            "keyboardPrediction": false,
            "keyboardWaitTimeout": 0,
            "includeCustomActionsInPageSource": .bool(!excluded.contains("customActions")),
            "includeNativeAccessibilityElementInPageSource": .bool(!excluded.contains("nativeAccessibilityElement")),
            "includeHittableInPageSource": .bool(!excluded.contains("hittable")),
            "includeNativeFrameInPageSource": .bool(!excluded.contains("nativeFrame")),
            "snapshotMaxDepth": .int(configuration.maxDepth),
            "defaultActiveApplication": .string(configuration.bundleIdentifier),
            "screenshotQuality": 0,
        ]
        if let alertAction = configuration.autoDismissAlerts {
            settings["defaultAlertAction"] = .string(alertAction)
        }
        _ = try request("POST", route("appium/settings"), body: ["settings": .object(settings)])
        return try observedState()
    }

    public func apply(_ action: JSONValue) throws -> JSONValue {
        stepIndex += 1
        let started = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        let hostGapMs: Double = (configuration.profile && lastStepFinishedNs > 0)
            ? Double(started - lastStepFinishedNs) / 1_000_000
            : 0
        let actionTag: String = {
            if case .object(let obj) = action, obj.count == 1, let tag = obj.keys.first {
                return tag
            }
            return "Unknown"
        }()
        var performMs: Double = 0
        var observeMs: Double = 0
        defer {
            if configuration.profile {
                let now = DispatchTime.now().uptimeNanoseconds
                lastApplyFinishedNs = now
                lastStepFinishedNs = now
                let totalMs = Double(now - started) / 1_000_000
                log(
                    "profile phase=apply step=\(stepIndex) duration_ms=\(fmt(totalMs)) action=\(actionTag) not_applied=\(stateMetadata.notApplied != nil) perform_ms=\(fmt(performMs)) observe_ms=\(fmt(observeMs)) host_gap_ms=\(fmt(hostGapMs))"
                )
            }
        }
        actionAttempted = false
        actionError = nil
        stateMetadata = StateMetadata(settled: false)
        var canReuseLastTree = false
        let performStart = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        do {
            try perform(action)
        } catch Failure.malformed(let message) {
            actionError = message
            canReuseLastTree = true
        } catch Failure.rejected(let message) {
            actionError = message
        } catch let error as WebDriverError
            where ["no such element", "stale element reference", "element not interactable",
                   "invalid element state", "invalid argument", "unknown error"].contains(error.code)
        {
            // These are action failures. Transport errors, malformed replies,
            // and lost sessions are fatal; never retry an uncertain action.
            actionError = error.description
        }
        let actionFinishedNs = DispatchTime.now().uptimeNanoseconds
        if configuration.profile {
            performMs = Double(actionFinishedNs - performStart) / 1_000_000
        }
        if !actionAttempted, let actionError {
            stateMetadata.notApplied = actionError
            if canReuseLastTree, let lastTree {
                lastTreeChanged = false
                stateMetadata.settled = lastSettled
                return ["tree": lastTree, "actionError": .string(actionError)]
            }
        }
        let observeStart = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        let state = try observedState()
        if configuration.profile {
            observeMs = Double(DispatchTime.now().uptimeNanoseconds - observeStart) / 1_000_000
        }
        return state
    }

    public func stop() {
        lastTree = nil
        lastTreeChanged = true
        lastSettled = false
        defer {
            if ownsSession {
                session.finishTasksAndInvalidate()
            }
        }
        guard sessionID != nil else { return }
        defer { sessionID = nil }
        do { _ = try request("DELETE", route("")) }
        catch { log("session cleanup failed: \(error)") }
    }

    public func screenshotBlob() -> ScreenshotBlob? {
        guard configuration.screenshots else {
            if configuration.profile {
                lastStepFinishedNs = DispatchTime.now().uptimeNanoseconds
            }
            return nil
        }
        let started = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        let applyToShotMs: Double = (configuration.profile && lastApplyFinishedNs > 0 && started >= lastApplyFinishedNs)
            ? Double(started - lastApplyFinishedNs) / 1_000_000
            : 0
        defer {
            if configuration.profile {
                lastStepFinishedNs = DispatchTime.now().uptimeNanoseconds
            }
        }
        if let png = screenshotPNG() {
            if configuration.profile {
                let b64Ms = Double(lastBase64DecodeNs) / 1_000_000
                profile(
                    "screenshot",
                    since: started,
                    details: "step=\(stepIndex) source=http bytes=\(png.count) base64_ms=\(fmt(b64Ms)) apply_to_shot_ms=\(fmt(applyToShotMs))"
                )
            }
            return .png(png)
        }
        return nil
    }

    public func screenshotPNG() -> Data? {
        guard configuration.screenshots else { return nil }
        do {
            let value = try request("GET", route("screenshot"))
            let b64Start = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            guard case .string(let encoded) = value,
                let data = Data(base64Encoded: encoded),
                data.starts(with: [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
            else { throw Failure.backend("WebDriverAgent returned no PNG screenshot") }
            if configuration.profile {
                lastBase64DecodeNs = DispatchTime.now().uptimeNanoseconds - b64Start
            }
            return data
        } catch {
            log("screenshot omitted: \(error)")
            return nil
        }
    }

    private func observedState() throws -> JSONValue {
        let started = DispatchTime.now().uptimeNanoseconds
        lastObservationStarted = started
        let deadline = ContinuousClock.now.advanced(by: .seconds(configuration.settleTimeout))
        var reads = 0
        var readNs: UInt64 = 0
        var sleepNs: UInt64 = 0
        var cmpNs: UInt64 = 0
        let settleMode = configuration.settleTimeout > 0 ? "source_diff" : "single_snapshot"
        var changed = true
        defer {
            if configuration.profile {
                let readMs = Double(readNs) / 1_000_000
                let sleepMs = Double(sleepNs) / 1_000_000
                let cmpMs = Double(cmpNs) / 1_000_000
                profile(
                    "settle",
                    since: started,
                    details: "step=\(stepIndex) mode=\(settleMode) reads=\(reads) read_ms=\(fmt(readMs)) sleep_ms=\(fmt(sleepMs)) cmp_ms=\(fmt(cmpMs)) changed=\(changed) settled=\(stateMetadata.settled)"
                )
            }
        }
        stateMetadata.settled = false
        let r0 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        var tree = try readTree()
        if configuration.profile { readNs += DispatchTime.now().uptimeNanoseconds - r0 }
        reads = 1
        while ContinuousClock.now < deadline {
            let s0 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            Thread.sleep(forTimeInterval: configuration.settleInterval)
            if configuration.profile { sleepNs += DispatchTime.now().uptimeNanoseconds - s0 }
            guard ContinuousClock.now < deadline else { break }
            let r1 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            let current = try readTree()
            if configuration.profile { readNs += DispatchTime.now().uptimeNanoseconds - r1 }
            reads += 1
            let c0 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            let same = (current == tree)
            if configuration.profile { cmpNs += DispatchTime.now().uptimeNanoseconds - c0 }
            if same {
                stateMetadata.settled = ContinuousClock.now < deadline
                break
            }
            tree = current
        }
        lastSettled = stateMetadata.settled
        let cLast = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        changed = (lastTree != tree)
        if configuration.profile { cmpNs += DispatchTime.now().uptimeNanoseconds - cLast }
        lastTreeChanged = changed
        lastTree = tree
        return ["tree": tree, "actionError": actionError.map(JSONValue.string) ?? .null]
    }

    private func readTree() throws -> JSONValue {
        let tree = try request("GET", route("source"), query: sourceQuery)
        guard case .object = tree else { throw Failure.backend("WebDriverAgent returned no JSON hierarchy") }
        return tree
    }

    private func perform(_ action: JSONValue) throws {
        guard case .object(let object) = action, object.count == 1,
            let (tag, value) = object.first, case .object(let fields) = value
        else { throw Failure.malformed("expected an action such as {\"Tap\":{\"name\":\"save\"}}") }
        func string(_ key: String) throws -> String {
            guard case .string(let value)? = fields[key] else { throw Failure.malformed("\(tag) requires a string \(key)") }
            return value
        }
        func number(_ key: String) throws -> Double {
            let result: Double
            switch fields[key] {
            case .int(let value)?: result = Double(value)
            case .double(let value)?: result = value
            default: throw Failure.malformed("\(tag) requires a number \(key)")
            }
            guard result.isFinite else { throw Failure.malformed("\(key) must be finite") }
            return result
        }
        switch tag {
        case "Tap":
            if fields["x"] != nil || fields["y"] != nil {
                let x = try number("x")
                let y = try number("y")
                try performTouchActions([
                    ["type": "pointerMove", "duration": 0, "x": .int(Int(x.rounded())), "y": .int(Int(y.rounded()))],
                    ["type": "pointerDown", "button": 0],
                    ["type": "pointerUp", "button": 0],
                ])
            } else {
                try mutate("element/\(find(fields))/click", [:])
            }
        case "TypeText":
            let text = try string("text")
            if fields["name"] != nil || fields["label"] != nil || fields["type"] != nil {
                let element = try find(fields)
                try mutate("element/\(element)/value", ["text": .string(text)])
            } else {
                try mutate("wda/keys", ["value": [.string(text)]])
            }
        case "Swipe":
            let direction = try string("direction")
            guard ["up", "down", "left", "right"].contains(direction) else { throw Failure.malformed("invalid swipe direction") }
            try mutate("wda/swipe", ["direction": .string(direction)])
        case "Drag":
            let fromX = try number("fromX")
            let fromY = try number("fromY")
            let toX = try number("toX")
            let toY = try number("toY")
            let duration = try number("duration")
            guard (0...10).contains(duration) else {
                throw Failure.malformed("drag press duration must be between 0 and 10 seconds")
            }
            try performTouchActions([
                ["type": "pointerMove", "duration": 0, "x": .int(Int(fromX.rounded())), "y": .int(Int(fromY.rounded()))],
                ["type": "pointerDown", "button": 0],
                ["type": "pointerMove", "duration": .int(Int((duration * 1000).rounded())), "x": .int(Int(toX.rounded())), "y": .int(Int(toY.rounded()))],
                ["type": "pointerUp", "button": 0],
            ])
        case "Wait":
            let milliseconds = try number("ms")
            guard (0...10_000).contains(milliseconds) else { throw Failure.malformed("wait must be between 0 and 10000 ms") }
            Thread.sleep(forTimeInterval: milliseconds / 1000)
        default: throw Failure.malformed("unknown action \(tag)")
        }
    }

    private func performTouchActions(_ steps: [JSONValue]) throws {
        try mutate("actions", ["actions": [[
            "type": "pointer",
            "id": "finger1",
            "parameters": ["pointerType": "touch"],
            "actions": .array(steps),
        ]]])
    }

    private func find(_ fields: [String: JSONValue]) throws -> String {
        let locator: JSONValue
        if case .string(let name)? = fields["name"], fields["label"] == nil, fields["type"] == nil {
            // WDA's native name query avoids its per-snapshot predicate callback.
            // Keep the plural endpoint so ambiguous selectors still fail.
            locator = ["using": "accessibility id", "value": .string(name)]
        } else {
            var predicates: [String] = []
            for key in ["name", "label", "type"] where fields[key] != nil {
                guard case .string(let value)? = fields[key] else { throw Failure.malformed("\(key) must be a string") }
                let literal = key == "type" ? "XCUIElementType\(value)" : value
                let quoted = String(decoding: try jsonEncoder.encode(literal), as: UTF8.self)
                predicates.append("\(key) == \(quoted)")
            }
            guard !predicates.isEmpty else { throw Failure.malformed("an element selector requires name, label, or type") }
            locator = ["using": "predicate string", "value": .string(predicates.joined(separator: " AND "))]
        }
        let response = try request("POST", route("elements"), body: locator)
        guard case .array(let matches) = response else { throw Failure.backend("WebDriverAgent returned no element list") }
        guard matches.count == 1 else { throw Failure.rejected("selector matched \(matches.count) elements; expected exactly one") }
        guard case .object(let element) = matches[0],
            case .string(let identifier)? = element["element-6066-11e4-a52e-4f735466cecf"]
        else { throw Failure.backend("WebDriverAgent returned no element reference") }
        return identifier
    }

    private func mutate(_ path: String, _ body: JSONValue) throws {
        actionAttempted = true
        _ = try request("POST", route(path), body: body)
    }

    private func route(_ path: String) throws -> String {
        guard let sessionID else { throw Failure.backend("no active WebDriverAgent session") }
        return path.isEmpty ? "session/\(sessionID)" : "session/\(sessionID)/\(path)"
    }

    private func normalizeEndpoint(_ path: String) -> String {
        var normalized = path
        if let sessionID {
            let prefix = "session/\(sessionID)"
            if normalized == prefix {
                return "/session"
            } else if normalized.hasPrefix(prefix + "/") {
                normalized = String(normalized.dropFirst(prefix.count + 1))
            }
        }
        if normalized.hasPrefix("element/") {
            let parts = normalized.split(separator: "/", omittingEmptySubsequences: false)
            if parts.count >= 3 {
                return "/element/:id/" + parts.dropFirst(2).joined(separator: "/")
            }
        }
        return normalized.hasPrefix("/") ? normalized : "/\(normalized)"
    }

    private func request(_ method: String, _ path: String, body: JSONValue? = nil, query: [URLQueryItem] = []) throws -> JSONValue {
        let profiling = configuration.profile
        let started = profiling ? DispatchTime.now().uptimeNanoseconds : 0
        var encodeMs: Double = 0
        var netMs: Double = 0
        var decodeMs: Double = 0
        var reqBytes = 0
        var respBytes = 0
        var statusCode = 0
        let metricsCollector: HTTPMetricsCollector? = profiling ? HTTPMetricsCollector() : nil
        defer {
            if profiling {
                let endpoint = normalizeEndpoint(path)
                let m = metricsCollector?.snapshot() ?? (collected: false, connectMs: -1, ttfbMs: -1, downloadMs: -1, reused: false)
                let ttfbStr = m.collected && m.ttfbMs >= 0 ? fmt(m.ttfbMs) : "na"
                let dlStr = m.collected && m.downloadMs >= 0 ? fmt(m.downloadMs) : "na"
                let connStr = m.collected && m.connectMs >= 0 ? fmt(m.connectMs) : "na"
                profile(
                    "http",
                    since: started,
                    details: "step=\(stepIndex) method=\(method) endpoint=\(endpoint) encode_ms=\(fmt(encodeMs)) net_ms=\(fmt(netMs)) ttfb_ms=\(ttfbStr) dl_ms=\(dlStr) connect_ms=\(connStr) reused=\(m.reused) decode_ms=\(fmt(decodeMs)) req_bytes=\(reqBytes) resp_bytes=\(respBytes) status=\(statusCode)"
                )
            }
        }
        var components = URLComponents(url: configuration.serverURL.appendingPathComponent(path), resolvingAgainstBaseURL: false)!
        components.queryItems = query.isEmpty ? nil : query
        var request = URLRequest(url: components.url!, timeoutInterval: configuration.requestTimeout)
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let body {
            let e0 = profiling ? DispatchTime.now().uptimeNanoseconds : 0
            let encoded = try jsonEncoder.encode(body)
            if profiling {
                encodeMs = Double(DispatchTime.now().uptimeNanoseconds - e0) / 1_000_000
                reqBytes = encoded.count
            }
            request.httpBody = encoded
        }
        let pending = PendingResponse()
        let netStart = profiling ? DispatchTime.now().uptimeNanoseconds : 0
        let task = session.dataTask(with: request) { data, response, error in
            if let error { pending.result = .failure(error) }
            else if let data, let response = response as? HTTPURLResponse { pending.result = .success((data, response)) }
            else { pending.result = .failure(Failure.backend("WebDriverAgent returned no HTTP response")) }
            pending.completed.signal()
        }
        if let metricsCollector {
            task.delegate = metricsCollector
        }
        task.resume()
        guard pending.completed.wait(timeout: .now() + configuration.requestTimeout) == .success else {
            if profiling { netMs = Double(DispatchTime.now().uptimeNanoseconds - netStart) / 1_000_000 }
            task.cancel()
            throw URLError(.timedOut)
        }
        if profiling { netMs = Double(DispatchTime.now().uptimeNanoseconds - netStart) / 1_000_000 }
        let (data, response) = try pending.result!.get()
        if profiling {
            respBytes = data.count
            statusCode = response.statusCode
        }
        let d0 = profiling ? DispatchTime.now().uptimeNanoseconds : 0
        let decoded = try JSONValue.decode(from: data)
        if profiling { decodeMs = Double(DispatchTime.now().uptimeNanoseconds - d0) / 1_000_000 }
        guard case .object(let envelope) = decoded,
            let value = envelope["value"]
        else { throw Failure.backend("malformed WebDriverAgent response") }
        if case .object(let fields) = value, case .string(let code)? = fields["error"] {
            let message: String
            if case .string(let text)? = fields["message"] { message = text } else { message = code }
            throw WebDriverError(code: code, description: message)
        }
        guard (200..<300).contains(response.statusCode) else { throw Failure.backend("WebDriverAgent HTTP \(response.statusCode)") }
        return value
    }

    private func fmt(_ value: Double) -> String {
        String(format: "%.3f", value)
    }

    private func profile(_ phase: String, since started: UInt64, details: String = "") {
        guard configuration.profile else { return }
        let milliseconds = Double(DispatchTime.now().uptimeNanoseconds - started) / 1_000_000
        log("profile phase=\(phase) duration_ms=\(fmt(milliseconds)) \(details)")
    }

    private func log(_ message: String) {
        FileHandle.standardError.write(Data("[\(name)] \(message)\n".utf8))
    }
}
