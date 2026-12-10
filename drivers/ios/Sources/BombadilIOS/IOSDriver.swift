import BombadilDriver
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public struct IOSConfiguration {
    public var serverURL: URL
    public var mjpegURL: URL?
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
    /// Opt-in direct SimulatorKit IndigoHID input for coordinate gestures
    /// (`Tap(x,y)`, `Drag`, `Swipe`) on a local booted iOS Simulator.
    /// Default `false` (pure WDA HTTP).
    public var simulatorHID = false
    public var simulatorUDID: String? = nil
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
    private var screencast: MJPEGScreencast?
    private var simulatorHID: SimulatorHIDClient?
    private var lastTree: JSONValue?
    private var lastTreeChanged = true
    private var lastSettled = false
    private var lastObservationStarted: UInt64 = 0
    private var actionAttempted = false
    private var actionError: String?
    private var lastAppState: JSONValue = .null
    private var stepIndex = 0
    private var lastStepFinishedNs: UInt64 = 0
    private var lastApplyFinishedNs: UInt64 = 0
    private var httpScreenshotFallbacks = 0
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
        httpScreenshotFallbacks = 0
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
        if configuration.screenshots {
            settings["mjpegServerScreenshotQuality"] = 50
            settings["mjpegServerFramerate"] = 60
        }
        if let alertAction = configuration.autoDismissAlerts {
            settings["defaultAlertAction"] = .string(alertAction)
        }
        _ = try request("POST", route("appium/settings"), body: ["settings": .object(settings)])
        if configuration.screenshots, let url = resolvedMJPEGURL() {
            let stream = MJPEGScreencast(url: url)
            stream.start()
            screencast = stream
        }
        if configuration.simulatorHID {
            let hidStart = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            simulatorHID = SimulatorHIDClient(udid: configuration.simulatorUDID)
            simulatorHID?.profileEnabled = configuration.profile
            if let simulatorHID, configuration.profile {
                profile("hid_init", since: hidStart, details: "step=0 udid=\(simulatorHID.udid)")
            }
        }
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
                return ["tree": lastTree, "actionError": .string(actionError), "appState": lastAppState]
            }
        }
        let observeStart = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        let state = try observedState(actionFinishedNs: actionFinishedNs)
        if configuration.profile {
            observeMs = Double(DispatchTime.now().uptimeNanoseconds - observeStart) / 1_000_000
        }
        return state
    }

    public func stop() {
        if configuration.profile, let screencast {
            let s = screencast.summary()
            log(
                "profile phase=mjpeg_summary step=\(stepIndex) frames_rx=\(s.framesReceived) duration_s=\(fmt(s.durationSec)) fps=\(fmt(s.fps)) mean_bytes=\(s.meanBytes) min_bytes=\(s.minBytes) max_bytes=\(s.maxBytes) hits=\(s.hits) cached_hits=\(s.cachedHits) waits=\(s.waits) wait_timeouts=\(s.waitTimeouts) http_fallbacks=\(httpScreenshotFallbacks)"
            )
        }
        screencast?.stop()
        screencast = nil
        simulatorHID = nil
        lastTree = nil
        lastAppState = .null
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
        if let screencast, let result = screencast.latestJPEGWithStats(
            since: lastTreeChanged ? lastObservationStarted : 0,
            maxWaitMs: lastTreeChanged ? 20.0 : 0.0
        ) {
            if configuration.profile {
                profile(
                    "screenshot",
                    since: started,
                    details: "step=\(stepIndex) source=mjpeg bytes=\(result.data.count) cached=\(!lastTreeChanged) waited=\(result.waited) wait_ms=\(fmt(result.waitMs)) timed_out=\(result.timedOut) frame_age_ms=\(fmt(result.frameAgeMs)) frames_rx=\(result.framesReceived) mjpeg_fps=\(fmt(result.fps)) apply_to_shot_ms=\(fmt(applyToShotMs))"
                )
            }
            return .jpeg(result.data)
        }
        httpScreenshotFallbacks += 1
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

    private func resolvedMJPEGURL() -> URL? {
        if let explicit = configuration.mjpegURL { return explicit }
        guard var components = URLComponents(url: configuration.serverURL, resolvingAgainstBaseURL: false),
            components.host != nil
        else { return nil }
        components.port = 9100
        components.path = ""
        components.query = nil
        return components.url
    }

    private func observedState(actionFinishedNs: UInt64 = 0) throws -> JSONValue {
        let started = DispatchTime.now().uptimeNanoseconds
        lastObservationStarted = started
        let deadline = ContinuousClock.now.advanced(by: .seconds(configuration.settleTimeout))
        var reads = 0
        var readNs: UInt64 = 0
        var sleepNs: UInt64 = 0
        var cmpNs: UInt64 = 0
        var mjpegWaitMs: Double = 0
        var mjpegDamageFrames = 0
        var settleMode = configuration.settleTimeout > 0 ? "source_diff" : "single_snapshot"
        var changed = true
        defer {
            if configuration.profile {
                let readMs = Double(readNs) / 1_000_000
                let sleepMs = Double(sleepNs) / 1_000_000
                let cmpMs = Double(cmpNs) / 1_000_000
                profile(
                    "settle",
                    since: started,
                    details: "step=\(stepIndex) mode=\(settleMode) reads=\(reads) read_ms=\(fmt(readMs)) sleep_ms=\(fmt(sleepMs)) mjpeg_wait_ms=\(fmt(mjpegWaitMs)) mjpeg_damage=\(mjpegDamageFrames) cmp_ms=\(fmt(cmpMs)) changed=\(changed) settled=\(stateMetadata.settled)"
                )
            }
        }
        stateMetadata.settled = false

        // Single-read settling via MJPEG frame-damage quietness (parity with
        // bombadil-browser's screencast quiescence): wait until pixels have
        // been visually unchanged for `settleInterval`, then take 1 GET /source.
        if configuration.settleTimeout > 0, stepIndex > 0, let screencast, screencast.isHealthy {
            let quietSince = actionFinishedNs > 0 ? actionFinishedNs : started
            let quietResult = screencast.waitForVisualQuiet(
                since: quietSince,
                quietDuration: configuration.settleInterval,
                deadline: deadline
            )
            mjpegWaitMs = quietResult.waitMs
            mjpegDamageFrames = quietResult.damageCount
            if quietResult.mjpegHealthy {
                settleMode = "mjpeg_single"
                lastObservationStarted = DispatchTime.now().uptimeNanoseconds
                let r0 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
                let tree = try readTree()
                if configuration.profile { readNs += DispatchTime.now().uptimeNanoseconds - r0 }
                reads = 1
                stateMetadata.settled = quietResult.settled && ContinuousClock.now < deadline
                lastSettled = stateMetadata.settled
                let cLast = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
                changed = (lastTree != tree)
                if configuration.profile { cmpNs += DispatchTime.now().uptimeNanoseconds - cLast }
                lastTreeChanged = changed
                lastTree = tree
                return ["tree": tree, "actionError": actionError.map(JSONValue.string) ?? .null, "appState": try readAppState()]
            }
        }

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
        return ["tree": tree, "actionError": actionError.map(JSONValue.string) ?? .null, "appState": try readAppState()]
    }

    /// The target app's XCUIApplication state, which tells a crash
    /// (`notRunning`) apart from the app merely leaving the foreground.
    private func readAppState() throws -> JSONValue {
        let reply = try request("POST", route("wda/apps/state"), body: ["bundleId": .string(configuration.bundleIdentifier)])
        let names = [0: "unknown", 1: "notRunning", 2: "runningBackgroundSuspended", 3: "runningBackground", 4: "runningForeground"]
        guard case .int(let code) = reply, let name = names[code] else {
            throw Failure.backend("WebDriverAgent returned no app state")
        }
        lastAppState = .string(name)
        return lastAppState
    }

    private func readTree() throws -> JSONValue {
        // Right after the app returns to the foreground, its accessibility
        // server can briefly be missing (kAXErrorServerNotFound). Reads are
        // safe to repeat, so retry WDA errors a few times; transport errors
        // still end the session.
        var attempt = 0
        let tree: JSONValue
        while true {
            do {
                tree = try request("GET", route("source"), query: sourceQuery)
                break
            } catch let error as WebDriverError where attempt < 3 {
                attempt += 1
                log("source read failed, retrying (\(attempt)/3): \(error)")
                Thread.sleep(forTimeInterval: 0.25)
            }
        }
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
                if let simulatorHID {
                    try performHID("tap") { try simulatorHID.tap(x: x, y: y) }
                } else {
                    try performTouchActions([
                        ["type": "pointerMove", "duration": 0, "x": .int(Int(x.rounded())), "y": .int(Int(y.rounded()))],
                        ["type": "pointerDown", "button": 0],
                        ["type": "pointerUp", "button": 0],
                    ])
                }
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
            if let simulatorHID {
                try performHID("swipe") { try simulatorHID.swipe(direction: direction) }
            } else {
                try mutate("wda/swipe", ["direction": .string(direction)])
            }
        case "Drag":
            let fromX = try number("fromX")
            let fromY = try number("fromY")
            let toX = try number("toX")
            let toY = try number("toY")
            let duration = try number("duration")
            guard (0...10).contains(duration) else {
                throw Failure.malformed("drag press duration must be between 0 and 10 seconds")
            }
            if let simulatorHID {
                try performHID("drag") {
                    try simulatorHID.drag(fromX: fromX, fromY: fromY, toX: toX, toY: toY, duration: duration)
                }
            } else {
                try performTouchActions([
                    ["type": "pointerMove", "duration": 0, "x": .int(Int(fromX.rounded())), "y": .int(Int(fromY.rounded()))],
                    ["type": "pointerDown", "button": 0],
                    ["type": "pointerMove", "duration": .int(Int((duration * 1000).rounded())), "x": .int(Int(toX.rounded())), "y": .int(Int(toY.rounded()))],
                    ["type": "pointerUp", "button": 0],
                ])
            }
        case "Activate":
            // Brings the app to the foreground, launching it if it isn't running.
            try mutate("wda/apps/activate", ["bundleId": .string(configuration.bundleIdentifier)])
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

    private func performHID(_ kind: String, _ body: () throws -> Void) throws {
        let started = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        if configuration.profile { simulatorHID?.resetStats() }
        defer {
            if configuration.profile {
                let s = simulatorHID?.stats ?? HIDProfileStats()
                let buildMs = Double(s.buildNs) / 1_000_000
                let sendMs = Double(s.sendNs) / 1_000_000
                let sleepMs = Double(s.sleepNs) / 1_000_000
                profile(
                    "hid",
                    since: started,
                    details: "step=\(stepIndex) kind=\(kind) build_ms=\(fmt(buildMs)) send_ms=\(fmt(sendMs)) sleep_ms=\(fmt(sleepMs)) msgs=\(s.msgCount) skipped=\(s.skippedCount)"
                )
            }
        }
        actionAttempted = true
        try body()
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

/// Persistent background client for WebDriverAgent's MJPEG screencast stream
/// (port 9100), modeled on Bombadil's browser screencast. Delivers the newest
/// JPEG frame in sub-millisecond memory reads instead of blocking ~90ms on
/// `GET /screenshot`.
final class MJPEGScreencast: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private static let headerTerminator = Data("\r\n\r\n".utf8)
    private static let jpegPrefix = Data([0xff, 0xd8, 0xff])

    private let url: URL
    private let lock = NSLock()
    private let delegateQueue: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "bombadil-ios.mjpeg"
        queue.maxConcurrentOperationCount = 1
        return queue
    }()
    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var buffer = Data()
    private var partMode = false
    private var expectedPartLength: Int?
    private var partBuffer = Data()
    private var latestFrame: Data?
    private var latestFrameTime: UInt64 = 0
    private var lastDamageTime: UInt64 = 0
    private var damageFramesTotal = 0
    private var frameWaiter: DispatchSemaphore?
    private var quietWaiter: DispatchSemaphore?
    private var streamFailed = false
    private var stopped = false
    private var consecutiveFailures = 0
    private var nextReconnectTime: UInt64 = 0
    private var totalFramesReceived = 0
    private var totalBytesReceived = 0
    private var minFrameBytes = Int.max
    private var maxFrameBytes = 0
    private var firstFrameTime: UInt64 = 0
    private var hitsCount = 0
    private var cachedHitsCount = 0
    private var waitsCount = 0
    private var waitTimeoutsCount = 0

    var isHealthy: Bool {
        lock.lock()
        let ok = !stopped && !streamFailed && totalFramesReceived > 0
        lock.unlock()
        return ok
    }

    struct VisualQuietResult {
        let settled: Bool
        let mjpegHealthy: Bool
        let waitMs: Double
        let damageCount: Int
    }

    struct FrameResult {
        let data: Data
        let waitMs: Double
        let waited: Bool
        let timedOut: Bool
        let frameAgeMs: Double
        let framesReceived: Int
        let fps: Double
    }

    struct Summary {
        let framesReceived: Int
        let durationSec: Double
        let fps: Double
        let meanBytes: Int
        let minBytes: Int
        let maxBytes: Int
        let hits: Int
        let cachedHits: Int
        let waits: Int
        let waitTimeouts: Int
    }

    init(url: URL) {
        self.url = url
        super.init()
    }

    func summary() -> Summary {
        lock.lock()
        let frames = totalFramesReceived
        let bytes = totalBytesReceived
        let minB = frames > 0 ? minFrameBytes : 0
        let maxB = maxFrameBytes
        let firstT = firstFrameTime
        let lastT = latestFrameTime
        let hits = hitsCount
        let cached = cachedHitsCount
        let waits = waitsCount
        let timeouts = waitTimeoutsCount
        lock.unlock()
        let durationSec = (frames > 1 && lastT > firstT) ? Double(lastT - firstT) / 1_000_000_000 : 0
        let fps = durationSec > 0 ? Double(frames - 1) / durationSec : 0
        let meanB = frames > 0 ? bytes / frames : 0
        return Summary(
            framesReceived: frames,
            durationSec: durationSec,
            fps: fps,
            meanBytes: meanB,
            minBytes: minB,
            maxBytes: maxB,
            hits: hits,
            cachedHits: cached,
            waits: waits,
            waitTimeouts: timeouts
        )
    }

    func start() {
        lock.lock()
        stopped = false
        streamFailed = false
        nextReconnectTime = 0
        let taskToStart = makeTaskLocked()
        lock.unlock()
        taskToStart?.resume()
    }

    private func makeTaskLocked() -> URLSessionDataTask? {
        guard !stopped else { return nil }
        let oldTask = task
        let oldSession = session
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = .infinity
        let urlSession = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)
        let dataTask = urlSession.dataTask(with: URLRequest(url: url))
        session = urlSession
        task = dataTask
        oldTask?.cancel()
        oldSession?.invalidateAndCancel()
        return dataTask
    }

    func stop() {
        lock.lock()
        stopped = true
        let activeTask = task
        let activeSession = session
        task = nil
        session = nil
        latestFrame = nil
        let fWaiter = frameWaiter
        frameWaiter = nil
        let qWaiter = quietWaiter
        quietWaiter = nil
        lock.unlock()
        fWaiter?.signal()
        qWaiter?.signal()
        activeTask?.cancel()
        activeSession?.invalidateAndCancel()
    }

    func latestJPEG(since observationStarted: UInt64, maxWaitMs: Double = 20.0) -> Data? {
        latestJPEGWithStats(since: observationStarted, maxWaitMs: maxWaitMs)?.data
    }

    func latestJPEGWithStats(since observationStarted: UInt64, maxWaitMs: Double = 20.0) -> FrameResult? {
        var waited = false
        var timedOut = false
        var waitMs: Double = 0
        let nowStart = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        let hasAnyFrame = latestFrame != nil
        let failed = streamFailed
        var reconnectTask: URLSessionDataTask? = nil
        if failed && !hasAnyFrame && !stopped && nowStart >= nextReconnectTime {
            streamFailed = false
            reconnectTask = makeTaskLocked()
        }
        lock.unlock()
        if let reconnectTask {
            reconnectTask.resume()
            return nil
        }
        if failed && !hasAnyFrame {
            // Stream is known-failed and in backoff: fail fast in 0 ms instead of blocking 250 ms.
            return nil
        }
        if !hasAnyFrame {
            // Allow the initial MJPEG connection time to deliver its first frame
            // (wakes immediately if the socket errors out).
            let w0 = DispatchTime.now().uptimeNanoseconds
            let (didWait, ok) = waitForFrameDetailed(newerThan: 0, timeout: 0.25)
            waited = didWait
            timedOut = didWait && !ok
            if didWait { waitMs = Double(DispatchTime.now().uptimeNanoseconds - w0) / 1_000_000 }
        } else if observationStarted > 0 && maxWaitMs > 0 {
            let now = DispatchTime.now().uptimeNanoseconds
            let elapsedMs = now > observationStarted ? Double(now - observationStarted) / 1_000_000 : 0
            let remainingSec = max(0, (maxWaitMs - elapsedMs) / 1000.0)
            if remainingSec > 0 {
                let w0 = DispatchTime.now().uptimeNanoseconds
                let (didWait, ok) = waitForFrameDetailed(newerThan: observationStarted, timeout: remainingSec)
                waited = didWait
                timedOut = didWait && !ok
                if didWait { waitMs = Double(DispatchTime.now().uptimeNanoseconds - w0) / 1_000_000 }
            }
        }
        let now = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        let frame = latestFrame
        let frameTime = latestFrameTime
        let frames = totalFramesReceived
        let firstT = firstFrameTime
        if frame != nil {
            hitsCount += 1
            if observationStarted == 0 { cachedHitsCount += 1 }
            if waited { waitsCount += 1 }
            if timedOut { waitTimeoutsCount += 1 }
        }
        lock.unlock()
        guard let frame else { return nil }
        let frameAgeMs = (frameTime > 0 && now >= frameTime) ? Double(now - frameTime) / 1_000_000 : 0
        let durationSec = (frames > 1 && frameTime > firstT) ? Double(frameTime - firstT) / 1_000_000_000 : 0
        let fps = durationSec > 0 ? Double(frames - 1) / durationSec : 0
        return FrameResult(
            data: frame,
            waitMs: waitMs,
            waited: waited,
            timedOut: timedOut,
            frameAgeMs: frameAgeMs,
            framesReceived: frames,
            fps: fps
        )
    }

    /// Wait for the MJPEG stream to observe at least `quietDuration` of visually
    /// identical frames after `actionDoneNs`. Returns `mjpegHealthy: false` if
    /// the stream fails or stops delivering frames so the caller can fall back
    /// to two-read `GET /source` diffing.
    func waitForVisualQuiet(
        since actionDoneNs: UInt64,
        quietDuration: TimeInterval,
        deadline: ContinuousClock.Instant
    ) -> VisualQuietResult {
        let startNs = DispatchTime.now().uptimeNanoseconds
        let quietNs = UInt64(max(0.005, quietDuration) * 1_000_000_000)
        let stallTimeoutSec = max(0.12, quietDuration * 4.0)
        lock.lock()
        let initialDamageCount = damageFramesTotal
        lock.unlock()

        while true {
            let nowClock = ContinuousClock.now
            let remaining = nowClock.duration(to: deadline)
            let remainingSec = Double(remaining.components.seconds)
                + Double(remaining.components.attoseconds) / 1_000_000_000_000_000_000.0
            if remainingSec <= 0 {
                lock.lock()
                let healthy = !stopped && !streamFailed && totalFramesReceived > 0
                let dmg = damageFramesTotal - initialDamageCount
                lock.unlock()
                let waitMs = Double(DispatchTime.now().uptimeNanoseconds - startNs) / 1_000_000
                return VisualQuietResult(settled: false, mjpegHealthy: healthy, waitMs: waitMs, damageCount: dmg)
            }

            let waiter = DispatchSemaphore(value: 0)
            lock.lock()
            if stopped || streamFailed || totalFramesReceived == 0 {
                let dmg = damageFramesTotal - initialDamageCount
                lock.unlock()
                let waitMs = Double(DispatchTime.now().uptimeNanoseconds - startNs) / 1_000_000
                return VisualQuietResult(settled: false, mjpegHealthy: false, waitMs: waitMs, damageCount: dmg)
            }
            let lastFrame = latestFrameTime
            let lastDamage = lastDamageTime
            let postActionReady = lastFrame >= actionDoneNs &+ quietNs
            let damageQuiet = lastFrame >= lastDamage &+ quietNs
            if postActionReady && damageQuiet {
                let dmg = damageFramesTotal - initialDamageCount
                lock.unlock()
                let waitMs = Double(DispatchTime.now().uptimeNanoseconds - startNs) / 1_000_000
                return VisualQuietResult(settled: true, mjpegHealthy: true, waitMs: waitMs, damageCount: dmg)
            }
            quietWaiter = waiter
            lock.unlock()

            let waitSec = min(remainingSec, stallTimeoutSec)
            let signaled = waiter.wait(timeout: .now() + waitSec) == .success
            lock.lock()
            if quietWaiter === waiter { quietWaiter = nil }
            let failedNow = stopped || streamFailed
            let frameTimeAfter = latestFrameTime
            let dmg = damageFramesTotal - initialDamageCount
            lock.unlock()

            if failedNow {
                let waitMs = Double(DispatchTime.now().uptimeNanoseconds - startNs) / 1_000_000
                return VisualQuietResult(settled: false, mjpegHealthy: false, waitMs: waitMs, damageCount: dmg)
            }
            if !signaled && frameTimeAfter == lastFrame && waitSec >= stallTimeoutSec {
                // Stream stalled with no frames for an extended window: fall back to source diff.
                let waitMs = Double(DispatchTime.now().uptimeNanoseconds - startNs) / 1_000_000
                return VisualQuietResult(settled: false, mjpegHealthy: false, waitMs: waitMs, damageCount: dmg)
            }
        }
    }

    private func waitForFrameDetailed(newerThan threshold: UInt64, timeout: TimeInterval) -> (waited: Bool, signaled: Bool) {
        let waiter = DispatchSemaphore(value: 0)
        lock.lock()
        if streamFailed || stopped {
            lock.unlock()
            return (false, false)
        }
        if latestFrame != nil && latestFrameTime >= threshold {
            lock.unlock()
            return (false, true)
        }
        frameWaiter = waiter
        lock.unlock()
        let ok = waiter.wait(timeout: .now() + timeout) == .success
        lock.lock()
        if frameWaiter === waiter { frameWaiter = nil }
        let succeeded = ok && latestFrame != nil && latestFrameTime >= threshold
        lock.unlock()
        return (true, succeeded)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        markStreamFailed(for: task)
    }

    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        markStreamFailed(for: nil)
    }

    private func markStreamFailed(for completedTask: URLSessionTask?) {
        let now = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        if let completedTask, let currentTask = task, completedTask !== currentTask {
            lock.unlock()
            return
        }
        guard !stopped else {
            lock.unlock()
            return
        }
        streamFailed = true
        consecutiveFailures += 1
        let shift = min(3, max(0, consecutiveFailures - 1))
        let backoffSec = UInt64(2 << shift) // 2s, 4s, 8s, 16s cap
        nextReconnectTime = now &+ backoffSec * 1_000_000_000
        let fWaiter = frameWaiter
        frameWaiter = nil
        let qWaiter = quietWaiter
        quietWaiter = nil
        lock.unlock()
        fWaiter?.signal()
        qWaiter?.signal()
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        // On Darwin, CFNetwork demuxes `multipart/x-mixed-replace` into a
        // separate `didReceive response:` + raw JPEG payload per part.
        if response.mimeType?.lowercased() == "image/jpeg" {
            beginPart(expectedLength: response.expectedContentLength > 0 ? Int(response.expectedContentLength) : nil)
        } else {
            partMode = false
            expectedPartLength = nil
            partBuffer.removeAll(keepingCapacity: true)
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        if partMode {
            ingestPart(data)
        } else {
            ingest(data)
        }
    }

    func beginPart(expectedLength: Int?) {
        if partMode && !partBuffer.isEmpty && partBuffer.starts(with: Self.jpegPrefix) {
            publish(partBuffer)
        }
        partMode = true
        expectedPartLength = expectedLength
        partBuffer.removeAll(keepingCapacity: true)
        if let expectedLength, expectedLength > 0 && expectedLength <= 8 * 1024 * 1024 {
            partBuffer.reserveCapacity(expectedLength)
        }
    }

    func ingestPart(_ data: Data) {
        partBuffer.append(data)
        if let expected = expectedPartLength, partBuffer.count >= expected {
            let frame = Data(partBuffer.prefix(expected))
            partBuffer.removeAll(keepingCapacity: true)
            if frame.starts(with: Self.jpegPrefix) {
                publish(frame)
            }
        } else if partBuffer.count > 8 * 1024 * 1024 {
            partBuffer.removeAll(keepingCapacity: true)
        }
    }

    func ingest(_ data: Data) {
        buffer.append(data)
        while true {
            switch extractNextFrame() {
            case .frame(let frame):
                publish(frame)
            case .skipped:
                continue
            case .needMoreData:
                // Cap unbounded growth if stream is malformed.
                if buffer.count > 8 * 1024 * 1024 {
                    buffer.removeAll(keepingCapacity: true)
                }
                return
            }
        }
    }

    private func publish(_ frame: Data) {
        let now = DispatchTime.now().uptimeNanoseconds
        let byteCount = frame.count
        lock.lock()
        if totalFramesReceived == 0 {
            firstFrameTime = now
        }
        streamFailed = false
        consecutiveFailures = 0
        let pixelChanged: Bool
        if let prev = latestFrame {
            pixelChanged = (prev.count != byteCount) || (prev != frame)
        } else {
            pixelChanged = true
        }
        if pixelChanged {
            lastDamageTime = now
            damageFramesTotal += 1
        }
        totalFramesReceived += 1
        totalBytesReceived += byteCount
        if byteCount < minFrameBytes { minFrameBytes = byteCount }
        if byteCount > maxFrameBytes { maxFrameBytes = byteCount }
        latestFrame = frame
        latestFrameTime = now
        let fWaiter = frameWaiter
        frameWaiter = nil
        let qWaiter = quietWaiter
        quietWaiter = nil
        lock.unlock()
        fWaiter?.signal()
        qWaiter?.signal()
    }

    private enum ExtractResult {
        case frame(Data)
        case skipped
        case needMoreData
    }

    private func extractNextFrame() -> ExtractResult {
        guard let headerEnd = buffer.range(of: Self.headerTerminator) else { return .needMoreData }
        let headerData = buffer[buffer.startIndex..<headerEnd.lowerBound]
        let headerString = String(decoding: headerData, as: UTF8.self)
        var contentLength: Int?
        for line in headerString.split(separator: "\r\n") {
            let lower = line.lowercased()
            if lower.hasPrefix("content-length:") {
                let value = line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)
                contentLength = Int(value)
                break
            }
        }
        guard let length = contentLength, length > 3 else {
            // Discard unrecognized preamble up through this header terminator.
            buffer.removeSubrange(buffer.startIndex..<headerEnd.upperBound)
            return .skipped
        }
        let bodyStart = headerEnd.upperBound
        let bodyEnd = bodyStart + length
        guard bodyEnd <= buffer.endIndex else { return .needMoreData }
        let frame = Data(buffer[bodyStart..<bodyEnd])
        buffer.removeSubrange(buffer.startIndex..<bodyEnd)
        guard frame.starts(with: Self.jpegPrefix) else { return .skipped }
        return .frame(frame)
    }
}
