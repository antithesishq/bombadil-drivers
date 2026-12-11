import BombadilDriver
import Foundation
#if canImport(CoreGraphics)
import CoreGraphics
#endif
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public enum IOSSourceFormat: String, Equatable, Sendable {
    case json
    case xml
}

public enum IOSCLIParseError: Error, CustomStringConvertible, Equatable {
    case helpRequested
    case message(String)

    public var description: String {
        switch self {
        case .helpRequested: return "help requested"
        case .message(let text): return text
        }
    }
}

public struct IOSConfiguration {
    public static let allowedExcludedAttributes: [String] = [
        "visible",
        "accessible",
        "nativeAccessibilityElement",
        "customActions",
        "hittable",
        "focused",
        "traits",
        "nativeFrame",
        "frame",
        "enabled",
        "placeholderValue",
        "minValue",
        "maxValue",
    ]

    public var serverURL: URL
    public var mjpegURL: URL?
    public var bundleIdentifier: String
    public var arguments: [String] = []
    public var environment: [String: String] = [:]
    public var sourceFormat: IOSSourceFormat = .json
    public var requestTimeout: TimeInterval = 30
    /// Main-thread hang threshold (ms) and WDA `accessibilityDeadline`.
    /// `0` disables the hang deadline.
    public var hangThresholdMs: Int = 5_000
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
    /// (`Tap(x,y)`, `LongPress(x,y)`, `Drag`, `Swipe`) on a local booted iOS Simulator.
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

    public static func parseCLIArguments(_ rawArgs: [String]) throws -> IOSConfiguration {
        var configuration = IOSConfiguration(
            serverURL: URL(string: "http://127.0.0.1:8100")!,
            bundleIdentifier: ""
        )
        var arguments = ArraySlice(rawArgs)
        func value(_ option: String) throws -> String {
            guard let next = arguments.popFirst() else {
                throw IOSCLIParseError.message("\(option) needs a value")
            }
            return next
        }
        func integer(_ option: String, allowZero: Bool = false) throws -> Int {
            let raw = try value(option)
            guard let result = Int(raw), result >= (allowZero ? 0 : 1) else {
                throw IOSCLIParseError.message(
                    "\(option) needs \(allowZero ? "a nonnegative" : "a positive") integer"
                )
            }
            return result
        }

        while let argument = arguments.popFirst() {
            switch argument {
            case "--bundle-id":
                configuration.bundleIdentifier = try value(argument)
            case "--wda-url":
                let raw = try value(argument)
                guard let url = URL(string: raw),
                    ["http", "https"].contains(url.scheme),
                    url.host != nil
                else { throw IOSCLIParseError.message("invalid WebDriverAgent URL") }
                configuration.serverURL = url
            case "--mjpeg-url":
                let raw = try value(argument)
                guard let url = URL(string: raw),
                    ["http", "https"].contains(url.scheme),
                    url.host != nil
                else { throw IOSCLIParseError.message("invalid MJPEG URL") }
                configuration.mjpegURL = url
            case "--arg":
                configuration.arguments.append(try value(argument))
            case "--env":
                let entry = try value(argument)
                guard let eq = entry.firstIndex(of: "="), eq > entry.startIndex else {
                    throw IOSCLIParseError.message("--env expects KEY=VALUE")
                }
                let key = String(entry[..<eq])
                let val = String(entry[entry.index(after: eq)...])
                configuration.environment[key] = val
            case "--source-format":
                let raw = try value(argument).lowercased()
                guard let format = IOSSourceFormat(rawValue: raw) else {
                    throw IOSCLIParseError.message("--source-format accepts json or xml")
                }
                configuration.sourceFormat = format
            case "--max-depth":
                configuration.maxDepth = try integer(argument)
            case "--hang-threshold-ms":
                configuration.hangThresholdMs = try integer(argument, allowZero: true)
            case "--settle-timeout-ms":
                configuration.settleTimeout = Double(try integer(argument, allowZero: true)) / 1000
            case "--settle-interval-ms":
                configuration.settleInterval = Double(try integer(argument)) / 1000
            case "--request-timeout-ms":
                configuration.requestTimeout = Double(try integer(argument)) / 1000
            case "--stall-timeout-ms":
                configuration.stallTimeoutMs = try integer(argument)
            case "--exclude-attributes":
                let allowed = Self.allowedExcludedAttributes
                let names = try value(argument)
                    .split(separator: ",", omittingEmptySubsequences: false)
                    .map(String.init)
                guard names.allSatisfy(allowed.contains) else {
                    throw IOSCLIParseError.message(
                        "--exclude-attributes accepts \(allowed.joined(separator: ","))"
                    )
                }
                configuration.excludedAttributes = names
            case "--include-custom-actions":
                configuration.includeCustomActions = true
            case "--simulator-hid":
                configuration.simulatorHID = true
            case "--no-simulator-hid":
                configuration.simulatorHID = false
            case "--simulator-udid":
                configuration.simulatorUDID = try value(argument)
            case "--auto-dismiss-alerts":
                if let next = arguments.first, ["accept", "dismiss"].contains(next) {
                    configuration.autoDismissAlerts = arguments.popFirst()
                } else {
                    configuration.autoDismissAlerts = "accept"
                }
            case "--screenshots":
                configuration.screenshots = true
            case "--profile":
                configuration.profile = true
            case "-h", "--help":
                throw IOSCLIParseError.helpRequested
            default:
                throw IOSCLIParseError.message("unknown option \(argument)")
            }
        }
        guard !configuration.bundleIdentifier.isEmpty else {
            throw IOSCLIParseError.message("missing --bundle-id")
        }
        return configuration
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

    private static let preTapRejectionCodes: Set<String> = [
        "no such element",
        "stale element reference",
        "element not interactable",
        "invalid argument",
    ]

    private let configuration: IOSConfiguration
    private let session: URLSession
    private let ownsSession: Bool
    private let crashReportDirs: [URL]?
    private let jsonEncoder = JSONEncoder()
    private let effectiveExcludedAttributes: [String]
    private let sourceQuery: [URLQueryItem]
    private var sessionID: String?
    private var screencast: MJPEGScreencast?
    private var simulatorHID: SimulatorHIDClient?
    private var oracles: IOSOracles?
    private var lastTree: JSONValue?
    private var lastTreeChanged = true
    private var lastSettled = false
    private var lastObservationStarted: UInt64 = 0
    private var lastViewportSize: CGSize?
    private var actionAttempted = false
    private var actionError: String?
    private var lastAppState: JSONValue = .null
    private var foregroundBundleId: String?
    private var trackedPid: Int?
    private var targetAppRootName: String?
    private var lastAlert: IOSAlertInfo?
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
        /// and reusing `lastTree` is sound (appState is still refreshed).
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

    private struct ActiveAppInfo {
        let bundleId: String?
        let pid: Int?
        let name: String?
    }

    private struct TreeReadOutcome {
        let tree: JSONValue?
        let elapsedMs: Int
        let timedOutOrHung: Bool
        let crashDetected: Bool
        let underlyingError: Error?
    }

    // The completion writes once, then signals. The caller reads only after
    // the signal; on timeout it never reads the result. The task retains it.
    private final class PendingResponse: @unchecked Sendable {
        let completed = DispatchSemaphore(value: 0)
        var result: Result<(Data, HTTPURLResponse), Error>?
    }

    public convenience init(_ configuration: IOSConfiguration, session: URLSession? = nil) {
        self.init(configuration, session: session, crashReportDirs: nil)
    }

    internal init(_ configuration: IOSConfiguration, session: URLSession? = nil, crashReportDirs: [URL]? = nil) {
        self.configuration = configuration
        self.crashReportDirs = crashReportDirs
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
        var query = [URLQueryItem(name: "format", value: configuration.sourceFormat.rawValue)]
        let queryExcluded: [String]
        if configuration.sourceFormat == .json {
            // WDA JSON /source ignores `hittable`; omit it from the query string.
            queryExcluded = excluded.filter { $0 != "hittable" }
        } else {
            queryExcluded = excluded
        }
        if !queryExcluded.isEmpty {
            query.append(URLQueryItem(name: "excluded_attributes", value: queryExcluded.joined(separator: ",")))
        }
        sourceQuery = query
    }

    private func resetSessionState() {
        screencast?.stop()
        screencast = nil
        oracles?.stop()
        oracles = nil
        simulatorHID = nil
        lastTree = nil
        lastTreeChanged = true
        lastSettled = false
        lastObservationStarted = 0
        lastViewportSize = nil
        actionAttempted = false
        actionError = nil
        lastAppState = .null
        foregroundBundleId = nil
        trackedPid = nil
        targetAppRootName = nil
        lastAlert = nil
        stepIndex = 0
        lastStepFinishedNs = 0
        lastApplyFinishedNs = 0
        httpScreenshotFallbacks = 0
        lastBase64DecodeNs = 0
        stateMetadata = StateMetadata(settled: false)
    }

    public func start() throws -> JSONValue {
        resetSessionState()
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
        let isXML = configuration.sourceFormat == .xml
        let needsMJPEG = configuration.screenshots || configuration.settleTimeout > 0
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
            // WDA only honors includeHittableInPageSource in XML mode; never force
            // slow native snapshots when using format=json.
            "includeHittableInPageSource": .bool(isXML && !excluded.contains("hittable")),
            "includeNativeFrameInPageSource": .bool(!excluded.contains("nativeFrame")),
            "snapshotMaxDepth": .int(configuration.maxDepth),
            "defaultActiveApplication": "auto",
            "screenshotQuality": 0,
        ]
        if isXML {
            settings["includeMinMaxValueInPageSource"] = .bool(
                !excluded.contains("minValue") && !excluded.contains("maxValue")
            )
        }
        if configuration.hangThresholdMs > 0 {
            settings["accessibilityDeadline"] = .double(Double(configuration.hangThresholdMs) / 1000.0)
        }
        if needsMJPEG {
            // Keep MJPEG lightweight (50% scale, capped FPS) so testmanagerd is
            // not starved during GET /source snapshots.
            settings["mjpegServerScreenshotQuality"] = 30
            settings["mjpegScalingFactor"] = 50
            settings["mjpegServerFramerate"] = .int(configuration.settleTimeout > 0 ? 15 : 5)
        }
        if let alertAction = configuration.autoDismissAlerts {
            settings["defaultAlertAction"] = .string(alertAction)
        }
        _ = try request("POST", route("appium/settings"), body: ["settings": .object(settings)])

        if needsMJPEG, let url = resolvedMJPEGURL() {
            let stream = MJPEGScreencast(url: url)
            stream.start()
            screencast = stream
        }
        if configuration.simulatorHID {
            let hidStart = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            simulatorHID = SimulatorHIDClient(udid: configuration.simulatorUDID)
            simulatorHID?.profileEnabled = configuration.profile
            if let simulatorHID, configuration.profile {
                profile(
                    "hid_init",
                    since: hidStart,
                    details: "step=0 udid=\(simulatorHID.udid) scale=\(fmt(simulatorHID.screenScale))"
                )
            }
        }

        let effectiveUDID = configuration.simulatorUDID ?? simulatorHID?.udid
        let oracleEngine = IOSOracles(
            bundleIdentifier: configuration.bundleIdentifier,
            simulatorUDID: effectiveUDID,
            crashReportDirs: crashReportDirs
        )
        oracleEngine.start()
        oracles = oracleEngine

        return try observedState(forceAppStateCheck: true, forceActiveAppCheck: true)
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
        var forceAppStateCheck = (actionTag == "Activate" || actionTag == "PressButton")
        var forceActiveAppCheck = (actionTag == "Activate" || actionTag == "PressButton")
        var crashHint = false
        var hangHint = false
        var hangHintError: Error? = nil
        var alertHint = false
        let performStartNs = DispatchTime.now().uptimeNanoseconds

        do {
            try perform(action)
        } catch Failure.malformed(let message) {
            actionError = message
            canReuseLastTree = true
            actionAttempted = false
        } catch Failure.rejected(let message) {
            actionError = message
            actionAttempted = false
            forceAppStateCheck = true
            forceActiveAppCheck = true
        } catch let error as WebDriverError {
            if Self.isCrashError(error) {
                actionError = error.description
                crashHint = true
                forceAppStateCheck = true
                forceActiveAppCheck = true
            } else if Self.isHangOrDeadlockError(error) {
                actionError = error.description
                hangHint = true
                hangHintError = error
                forceAppStateCheck = true
            } else if Self.preTapRejectionCodes.contains(error.code) {
                actionError = error.description
                actionAttempted = false
                forceAppStateCheck = true
                forceActiveAppCheck = true
                if Self.isAlertBlockingError(error) { alertHint = true }
            } else if error.code == "unexpected alert open" || Self.isAlertBlockingError(error) {
                actionError = error.description
                alertHint = true
                forceAppStateCheck = true
                forceActiveAppCheck = true
            } else if error.code == "invalid element state" {
                actionError = error.description
                forceAppStateCheck = true
            } else {
                // Do not swallow WDA "unknown error" or session/transport errors.
                throw error
            }
        }

        let actionFinishedNs = DispatchTime.now().uptimeNanoseconds
        let actionElapsedMs = Int((actionFinishedNs &- performStartNs) / 1_000_000)
        if configuration.profile {
            performMs = Double(actionFinishedNs &- performStartNs) / 1_000_000
        }

        if !actionAttempted, let actionError {
            stateMetadata.notApplied = actionError
            if canReuseLastTree, let lastTree {
                lastTreeChanged = false
                stateMetadata.settled = lastSettled
                // Even for malformed actions, never serve a stale appState;
                // refresh appState and drain OS oracles in case the app crashed.
                let freshAppState = try readAppState()
                let logErrors = oracles?.drainLogErrors() ?? []
                let fatalLog = oracles?.consumeFatalLogSignal() ?? false
                let crashes: [IOSCrashEvent]
                if freshAppState == .string("notRunning") || fatalLog {
                    crashes = oracles?.collectNewCrashes(pid: trackedPid) ?? []
                } else {
                    crashes = []
                }
                return makeStateJSON(
                    tree: lastTree,
                    actionError: actionError,
                    appState: freshAppState,
                    responsive: true,
                    crashes: crashes,
                    hangs: [],
                    logErrors: logErrors,
                    foregroundBundleId: foregroundBundleId,
                    pid: trackedPid,
                    alert: lastAlert
                )
            }
        }

        let observeStart = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        let state = try observedState(
            actionFinishedNs: actionFinishedNs,
            forceAppStateCheck: forceAppStateCheck,
            forceActiveAppCheck: forceActiveAppCheck,
            crashHint: crashHint,
            hangHint: hangHint,
            hangHintError: hangHintError,
            actionHangDurationMs: hangHint ? actionElapsedMs : 0,
            alertHint: alertHint
        )
        if configuration.profile {
            observeMs = Double(DispatchTime.now().uptimeNanoseconds &- observeStart) / 1_000_000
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
        resetSessionState()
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

    private func observedState(
        actionFinishedNs: UInt64 = 0,
        forceAppStateCheck: Bool = false,
        forceActiveAppCheck: Bool = false,
        crashHint: Bool = false,
        hangHint: Bool = false,
        hangHintError: Error? = nil,
        actionHangDurationMs: Int = 0,
        alertHint: Bool = false
    ) throws -> JSONValue {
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

        var observedHangs: [IOSHangEvent] = []
        var responsive = true

        // If the action itself already hit a deadlock/unresponsive error,
        // probe WDA + appState right away instead of blocking on another source read.
        if hangHint {
            if let hangState = try handleUnresponsiveProbe(
                source: "wda_action",
                durationMs: max(actionHangDurationMs, configuration.hangThresholdMs),
                underlyingError: hangHintError
            ) {
                changed = false
                lastTreeChanged = false
                lastSettled = false
                return hangState
            }
        }

        // Single-read settling via MJPEG frame-damage quietness (active even
        // when --screenshots is off so settling doesn't force 2x GET /source).
        if configuration.settleTimeout > 0, stepIndex > 0, !crashHint, !hangHint,
            let screencast, screencast.isHealthy
        {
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
                let outcome = try readTreeWithHangDetection()
                if configuration.profile { readNs += DispatchTime.now().uptimeNanoseconds &- r0 }
                reads = 1
                if let tree = outcome.tree {
                    if configuration.hangThresholdMs > 0 && outcome.elapsedMs >= configuration.hangThresholdMs {
                        responsive = false
                        observedHangs.append(
                            IOSHangEvent(
                                source: "wda_source",
                                durationMs: outcome.elapsedMs,
                                recovered: true,
                                sample: nil
                            )
                        )
                    }
                    stateMetadata.settled = quietResult.settled && ContinuousClock.now < deadline && responsive
                    lastSettled = stateMetadata.settled
                    let cLast = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
                    changed = (lastTree != tree)
                    if configuration.profile { cmpNs += DispatchTime.now().uptimeNanoseconds &- cLast }
                    lastTreeChanged = changed
                    lastTree = tree
                    return try finalizeObservedState(
                        tree: tree,
                        responsive: responsive,
                        hangs: observedHangs,
                        forceAppStateCheck: forceAppStateCheck,
                        forceActiveAppCheck: forceActiveAppCheck,
                        crashHint: crashHint,
                        alertHint: alertHint
                    )
                }
                if outcome.timedOutOrHung,
                    let hangState = try handleUnresponsiveProbe(
                        source: "wda_source",
                        durationMs: max(outcome.elapsedMs, configuration.hangThresholdMs),
                        underlyingError: outcome.underlyingError
                    )
                {
                    changed = false
                    lastTreeChanged = false
                    lastSettled = false
                    return hangState
                }
                if outcome.crashDetected {
                    changed = false
                    lastTreeChanged = false
                    lastSettled = false
                    return try buildCrashedState()
                }
                throw outcome.underlyingError ?? Failure.backend("WebDriverAgent returned no hierarchy")
            }
        }

        let r0 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        let firstOutcome = try readTreeWithHangDetection()
        if configuration.profile { readNs += DispatchTime.now().uptimeNanoseconds &- r0 }
        reads = 1
        guard var tree = firstOutcome.tree else {
            if firstOutcome.timedOutOrHung,
                let hangState = try handleUnresponsiveProbe(
                    source: "wda_source",
                    durationMs: max(firstOutcome.elapsedMs, configuration.hangThresholdMs),
                    underlyingError: firstOutcome.underlyingError
                )
            {
                changed = false
                lastTreeChanged = false
                lastSettled = false
                return hangState
            }
            if firstOutcome.crashDetected {
                changed = false
                lastTreeChanged = false
                lastSettled = false
                return try buildCrashedState()
            }
            throw firstOutcome.underlyingError ?? Failure.backend("WebDriverAgent returned no hierarchy")
        }

        if configuration.hangThresholdMs > 0 && firstOutcome.elapsedMs >= configuration.hangThresholdMs {
            responsive = false
            observedHangs.append(
                IOSHangEvent(
                    source: "wda_source",
                    durationMs: firstOutcome.elapsedMs,
                    recovered: true,
                    sample: nil
                )
            )
        }

        while ContinuousClock.now < deadline && responsive {
            let s0 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            Thread.sleep(forTimeInterval: configuration.settleInterval)
            if configuration.profile { sleepNs += DispatchTime.now().uptimeNanoseconds &- s0 }
            guard ContinuousClock.now < deadline else { break }
            let r1 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            let nextOutcome = try readTreeWithHangDetection()
            if configuration.profile { readNs += DispatchTime.now().uptimeNanoseconds &- r1 }
            reads += 1
            guard let current = nextOutcome.tree else {
                if nextOutcome.timedOutOrHung,
                    let hangState = try handleUnresponsiveProbe(
                        source: "wda_source",
                        durationMs: max(nextOutcome.elapsedMs, configuration.hangThresholdMs),
                        underlyingError: nextOutcome.underlyingError
                    )
                {
                    changed = false
                    lastTreeChanged = false
                    lastSettled = false
                    return hangState
                }
                if nextOutcome.crashDetected {
                    changed = false
                    lastTreeChanged = false
                    lastSettled = false
                    return try buildCrashedState()
                }
                throw nextOutcome.underlyingError ?? Failure.backend("WebDriverAgent returned no hierarchy")
            }
            if configuration.hangThresholdMs > 0 && nextOutcome.elapsedMs >= configuration.hangThresholdMs {
                responsive = false
                observedHangs.append(
                    IOSHangEvent(
                        source: "wda_source",
                        durationMs: nextOutcome.elapsedMs,
                        recovered: true,
                        sample: nil
                    )
                )
                tree = current
                break
            }
            let c0 = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
            let same = (current == tree)
            if configuration.profile { cmpNs += DispatchTime.now().uptimeNanoseconds &- c0 }
            if same {
                stateMetadata.settled = ContinuousClock.now < deadline
                break
            }
            tree = current
        }

        lastSettled = stateMetadata.settled
        let cLast = configuration.profile ? DispatchTime.now().uptimeNanoseconds : 0
        changed = (lastTree != tree)
        if configuration.profile { cmpNs += DispatchTime.now().uptimeNanoseconds &- cLast }
        lastTreeChanged = changed
        lastTree = tree
        return try finalizeObservedState(
            tree: tree,
            responsive: responsive,
            hangs: observedHangs,
            forceAppStateCheck: forceAppStateCheck,
            forceActiveAppCheck: forceActiveAppCheck,
            crashHint: crashHint,
            alertHint: alertHint
        )
    }

    private func finalizeObservedState(
        tree: JSONValue,
        responsive: Bool,
        hangs: [IOSHangEvent],
        forceAppStateCheck: Bool,
        forceActiveAppCheck: Bool,
        crashHint: Bool,
        alertHint: Bool
    ) throws -> JSONValue {
        updateViewportSize(from: tree)

        let logErrors = oracles?.drainLogErrors() ?? []
        let fatalLog = oracles?.consumeFatalLogSignal() ?? false
        let matchesTarget = rootMatchesTarget(tree)

        // Skip redundant sequential POST /wda/apps/state on steady-state steps
        // where GET /source succeeded and its root Application matches our target.
        let appState: JSONValue
        let canSkipAppState = !forceAppStateCheck
            && !crashHint
            && !fatalLog
            && actionError == nil
            && responsive
            && lastAppState == .string("runningForeground")
            && matchesTarget
        if canSkipAppState {
            appState = lastAppState
        } else {
            appState = try readAppState()
        }

        var pidChanged = false
        let previousPid = trackedPid
        let needsActiveAppCheck = forceActiveAppCheck
            || !matchesTarget
            || appState != .string("runningForeground")
            || crashHint
            || fatalLog
            || trackedPid == nil
        if needsActiveAppCheck, let info = readActiveAppInfo() {
            if let bid = info.bundleId {
                foregroundBundleId = bid
            }
            if info.bundleId == configuration.bundleIdentifier, let newPid = info.pid, newPid > 0 {
                if let prev = previousPid, prev != newPid {
                    pidChanged = true
                }
                trackedPid = newPid
                oracles?.setTargetPID(newPid)
            }
        }

        // Learn the target app's root Application name once it is confirmed in the foreground.
        if targetAppRootName == nil,
            appState == .string("runningForeground"),
            (foregroundBundleId == nil || foregroundBundleId == configuration.bundleIdentifier),
            let rootName = extractRootAppName(from: tree)
        {
            targetAppRootName = rootName
        }

        // Check system/app alerts when SpringBoard is frontmost, an alert error
        // occurred, or the root hierarchy switched away from our target app.
        let shouldCheckAlert = alertHint
            || foregroundBundleId == "com.apple.springboard"
            || (appState == .string("runningForeground") && !matchesTarget && targetAppRootName != nil)
        let alert = shouldCheckAlert ? readAlert() : nil
        lastAlert = alert

        let crashes: [IOSCrashEvent]
        if appState == .string("notRunning") || pidChanged || fatalLog || crashHint {
            let crashLookupPid = pidChanged ? previousPid : trackedPid
            crashes = oracles?.collectNewCrashes(pid: crashLookupPid) ?? []
        } else {
            crashes = []
        }

        return makeStateJSON(
            tree: tree,
            actionError: actionError,
            appState: appState,
            responsive: responsive,
            crashes: crashes,
            hangs: hangs,
            logErrors: logErrors,
            foregroundBundleId: foregroundBundleId,
            pid: trackedPid,
            alert: alert
        )
    }

    /// Probes WDA `/status` + `/wda/apps/state` after a slow/timed-out/deadlocked
    /// hierarchy read or action. Returns a valid Bombadil state with
    /// `responsive: false` and `hangs` (or `appState: "notRunning"` + `crashes`)
    /// when WDA itself is still alive; returns `nil` if WDA is unreachable so the
    /// caller rethrows a fatal transport error.
    private func handleUnresponsiveProbe(
        source: String,
        durationMs: Int,
        underlyingError: Error?
    ) throws -> JSONValue? {
        guard isWDAAlive() else {
            if let underlyingError { throw underlyingError }
            return nil
        }
        let appState = (try? readAppState(timeoutOverride: 5.0)) ?? lastAppState
        let logErrors = oracles?.drainLogErrors() ?? []
        let fatalLog = oracles?.consumeFatalLogSignal() ?? false

        if appState == .string("notRunning") {
            let crashes = oracles?.collectNewCrashes(pid: trackedPid) ?? []
            return makeStateJSON(
                tree: lastTree ?? .null,
                actionError: actionError,
                appState: appState,
                responsive: true,
                crashes: crashes,
                hangs: [],
                logErrors: logErrors,
                foregroundBundleId: foregroundBundleId,
                pid: trackedPid,
                alert: lastAlert
            )
        }

        if appState == .string("runningForeground") {
            let sample = trackedPid.flatMap { oracles?.sampleProcess(pid: $0) }
            let hang = IOSHangEvent(
                source: source,
                durationMs: max(1, durationMs),
                recovered: false,
                sample: sample
            )
            let crashes = fatalLog ? (oracles?.collectNewCrashes(pid: trackedPid) ?? []) : []
            return makeStateJSON(
                tree: lastTree ?? .null,
                actionError: actionError,
                appState: appState,
                responsive: false,
                crashes: crashes,
                hangs: [hang],
                logErrors: logErrors,
                foregroundBundleId: foregroundBundleId,
                pid: trackedPid,
                alert: lastAlert
            )
        }

        // App moved to background while request timed out; report current appState.
        if let info = readActiveAppInfo(), let bid = info.bundleId {
            foregroundBundleId = bid
        }
        let crashes = fatalLog ? (oracles?.collectNewCrashes(pid: trackedPid) ?? []) : []
        return makeStateJSON(
            tree: lastTree ?? .null,
            actionError: actionError,
            appState: appState,
            responsive: true,
            crashes: crashes,
            hangs: [],
            logErrors: logErrors,
            foregroundBundleId: foregroundBundleId,
            pid: trackedPid,
            alert: lastAlert
        )
    }

    private func buildCrashedState() throws -> JSONValue {
        let appState = (try? readAppState(timeoutOverride: 5.0)) ?? .string("notRunning")
        if let info = readActiveAppInfo(), let bid = info.bundleId {
            foregroundBundleId = bid
        }
        let logErrors = oracles?.drainLogErrors() ?? []
        _ = oracles?.consumeFatalLogSignal()
        let crashes = oracles?.collectNewCrashes(pid: trackedPid) ?? []
        return makeStateJSON(
            tree: lastTree ?? .null,
            actionError: actionError,
            appState: appState,
            responsive: true,
            crashes: crashes,
            hangs: [],
            logErrors: logErrors,
            foregroundBundleId: foregroundBundleId,
            pid: trackedPid,
            alert: nil
        )
    }

    private func makeStateJSON(
        tree: JSONValue,
        actionError: String?,
        appState: JSONValue,
        responsive: Bool,
        crashes: [IOSCrashEvent],
        hangs: [IOSHangEvent],
        logErrors: [String],
        foregroundBundleId: String?,
        pid: Int?,
        alert: IOSAlertInfo?
    ) -> JSONValue {
        [
            "tree": tree,
            "actionError": actionError.map(JSONValue.string) ?? .null,
            "appState": appState,
            "responsive": .bool(responsive),
            "crashes": .array(crashes.map { $0.toJSONValue() }),
            "hangs": .array(hangs.map { $0.toJSONValue() }),
            "logErrors": .array(logErrors.map(JSONValue.string)),
            "foregroundBundleId": foregroundBundleId.map(JSONValue.string) ?? .null,
            "pid": pid.map(JSONValue.int) ?? .null,
            "alert": alert?.toJSONValue() ?? .null,
        ]
    }

    /// The target app's XCUIApplication state, which tells a crash
    /// (`notRunning`) apart from the app merely leaving the foreground.
    private func readAppState(timeoutOverride: TimeInterval? = nil) throws -> JSONValue {
        let reply = try request(
            "POST",
            route("wda/apps/state"),
            body: ["bundleId": .string(configuration.bundleIdentifier)],
            timeoutOverride: timeoutOverride
        )
        let names = [0: "unknown", 1: "notRunning", 2: "runningBackgroundSuspended", 3: "runningBackground", 4: "runningForeground"]
        guard case .int(let code) = reply, let name = names[code] else {
            throw Failure.backend("WebDriverAgent returned no app state")
        }
        lastAppState = .string(name)
        return lastAppState
    }

    private func isWDAAlive() -> Bool {
        do {
            _ = try request("GET", "status", timeoutOverride: 5.0)
            return true
        } catch {
            return false
        }
    }

    private func readActiveAppInfo() -> ActiveAppInfo? {
        guard let path = try? route("wda/activeAppInfo") else { return nil }
        guard let reply = try? request("GET", path, timeoutOverride: 5.0),
            case .object(let obj) = reply
        else { return nil }
        let bundleId: String? = {
            if case .string(let s)? = obj["bundleId"], !s.isEmpty { return s }
            return nil
        }()
        let pid: Int? = {
            if case .int(let p)? = obj["pid"] { return p }
            return nil
        }()
        let name: String? = {
            if case .string(let s)? = obj["name"], !s.isEmpty { return s }
            return nil
        }()
        return ActiveAppInfo(bundleId: bundleId, pid: pid, name: name)
    }

    private func readAlert() -> IOSAlertInfo? {
        guard let textPath = try? route("alert/text") else { return nil }
        guard let reply = try? request("GET", textPath, timeoutOverride: 3.0),
            case .string(let text) = reply
        else { return nil }
        var buttons: [String] = []
        if let btnPath = try? route("wda/alert/buttons"),
            let btnReply = try? request("GET", btnPath, timeoutOverride: 3.0),
            case .array(let items) = btnReply
        {
            for item in items {
                if case .string(let label) = item {
                    buttons.append(label)
                }
            }
        }
        return IOSAlertInfo(text: text, buttons: buttons)
    }

    private func readTreeWithHangDetection() throws -> TreeReadOutcome {
        let startedNs = DispatchTime.now().uptimeNanoseconds
        let treeTimeout: TimeInterval
        if configuration.hangThresholdMs > 0 {
            let hangSec = Double(configuration.hangThresholdMs) / 1000.0
            treeTimeout = min(configuration.requestTimeout, max(hangSec + 5.0, 10.0))
        } else {
            treeTimeout = configuration.requestTimeout
        }

        // Right after the app returns to the foreground, its accessibility
        // server can briefly be missing (kAXErrorServerNotFound). Restrict
        // retries strictly to that transient error; never retry timeouts,
        // crash/deadlock errors, or lost sessions.
        var attempt = 0
        while true {
            do {
                let raw = try request("GET", route("source"), query: sourceQuery, timeoutOverride: treeTimeout)
                let tree: JSONValue
                switch configuration.sourceFormat {
                case .json:
                    guard case .object = raw else {
                        throw Failure.backend("WebDriverAgent returned no JSON hierarchy")
                    }
                    tree = raw
                case .xml:
                    guard case .string(let xml) = raw else {
                        throw Failure.backend("WebDriverAgent returned no XML hierarchy")
                    }
                    tree = try IOSXMLSource.parse(xml)
                }
                let elapsedMs = Int((DispatchTime.now().uptimeNanoseconds &- startedNs) / 1_000_000)
                return TreeReadOutcome(
                    tree: tree,
                    elapsedMs: elapsedMs,
                    timedOutOrHung: false,
                    crashDetected: false,
                    underlyingError: nil
                )
            } catch let error as WebDriverError where Self.isTransientAXServerError(error) && attempt < 3 {
                attempt += 1
                log("source read failed (transient AX server error), retrying (\(attempt)/3): \(error)")
                Thread.sleep(forTimeInterval: 0.25)
            } catch let error as WebDriverError where Self.isCrashError(error) {
                let elapsedMs = Int((DispatchTime.now().uptimeNanoseconds &- startedNs) / 1_000_000)
                return TreeReadOutcome(
                    tree: nil,
                    elapsedMs: elapsedMs,
                    timedOutOrHung: false,
                    crashDetected: true,
                    underlyingError: error
                )
            } catch let error as WebDriverError where Self.isHangOrDeadlockError(error) {
                let elapsedMs = Int((DispatchTime.now().uptimeNanoseconds &- startedNs) / 1_000_000)
                return TreeReadOutcome(
                    tree: nil,
                    elapsedMs: elapsedMs,
                    timedOutOrHung: true,
                    crashDetected: false,
                    underlyingError: error
                )
            } catch let error as URLError where error.code == .timedOut {
                let elapsedMs = Int((DispatchTime.now().uptimeNanoseconds &- startedNs) / 1_000_000)
                return TreeReadOutcome(
                    tree: nil,
                    elapsedMs: elapsedMs,
                    timedOutOrHung: true,
                    crashDetected: false,
                    underlyingError: error
                )
            }
        }
    }

    private func rootMatchesTarget(_ tree: JSONValue) -> Bool {
        guard case .object(let obj) = tree else { return false }
        if case .string(let bundleId)? = obj["bundleId"], !bundleId.isEmpty {
            return bundleId == configuration.bundleIdentifier
        }
        if case .string(let type)? = obj["type"], type == "Application",
            let expectedName = targetAppRootName, !expectedName.isEmpty,
            case .string(let name)? = obj["name"], name == expectedName
        {
            return true
        }
        return false
    }

    private func extractRootAppName(from tree: JSONValue) -> String? {
        guard case .object(let obj) = tree,
            case .string(let type)? = obj["type"], type == "Application",
            case .string(let name)? = obj["name"], !name.isEmpty
        else { return nil }
        return name
    }

    private func updateViewportSize(from tree: JSONValue) {
        guard case .object(let obj) = tree,
            case .object(let rect)? = obj["rect"]
        else { return }
        func num(_ value: JSONValue?) -> Double? {
            switch value {
            case .int(let v)?: return Double(v)
            case .double(let v)?: return v.isFinite ? v : nil
            default: return nil
            }
        }
        if let w = num(rect["width"]), let h = num(rect["height"]), w > 0, h > 0 {
            lastViewportSize = CGSize(width: w, height: h)
        }
    }

    private static func isTransientAXServerError(_ error: WebDriverError) -> Bool {
        let lower = error.description.lowercased()
        return lower.contains("kaxerrorservernotfound") || lower.contains("server not found")
    }

    private static func isCrashError(_ error: WebDriverError) -> Bool {
        let lower = error.description.lowercased()
        return lower.contains("possibly crashed")
            || lower.contains("is not running")
            || lower.contains("application crashed")
            || lower.contains("fbapplicationcrashed")
    }

    private static func isHangOrDeadlockError(_ error: WebDriverError) -> Bool {
        let lower = error.description.lowercased()
        return lower.contains("deadlock")
            || lower.contains("did not confirm its main run loop")
            || lower.contains("unresponsive")
            || lower.contains("kaxerrorcannotcomplete")
            || lower.contains("timed out")
    }

    private static func isAlertBlockingError(_ error: WebDriverError) -> Bool {
        if error.code == "unexpected alert open" { return true }
        let lower = error.description.lowercased()
        return lower.contains("unexpected alert") || lower.contains("alert is open") || lower.contains("blocking alert")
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
                    try performHIDWithFallback(
                        "tap",
                        hid: { try simulatorHID.tap(x: x, y: y, viewportSize: self.lastViewportSize) },
                        wdaFallback: { try self.performWDATap(x: x, y: y) }
                    )
                } else {
                    try performWDATap(x: x, y: y)
                }
            } else {
                try mutate("element/\(find(fields))/click", [:])
            }
        case "LongPress":
            let durationMs: Double
            if fields["durationMs"] != nil {
                durationMs = try number("durationMs")
                guard (1...10_000).contains(durationMs) else {
                    throw Failure.malformed("LongPress durationMs must be between 1 and 10000 ms")
                }
            } else {
                durationMs = 1_000
            }
            let durationSeconds = durationMs / 1000.0
            if fields["x"] != nil || fields["y"] != nil {
                let x = try number("x")
                let y = try number("y")
                if let simulatorHID {
                    try performHIDWithFallback(
                        "longPress",
                        hid: {
                            try simulatorHID.longPress(
                                x: x,
                                y: y,
                                durationSeconds: durationSeconds,
                                viewportSize: self.lastViewportSize
                            )
                        },
                        wdaFallback: {
                            try self.mutate(
                                "wda/touchAndHold",
                                ["x": .double(x), "y": .double(y), "duration": .double(durationSeconds)]
                            )
                        }
                    )
                } else {
                    try mutate(
                        "wda/touchAndHold",
                        ["x": .double(x), "y": .double(y), "duration": .double(durationSeconds)]
                    )
                }
            } else {
                let element = try find(fields)
                try mutate("wda/element/\(element)/touchAndHold", ["duration": .double(durationSeconds)])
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
            guard ["up", "down", "left", "right"].contains(direction) else {
                throw Failure.malformed("invalid swipe direction")
            }
            if let simulatorHID {
                try performHIDWithFallback(
                    "swipe",
                    hid: { try simulatorHID.swipe(direction: direction, viewportSize: self.lastViewportSize) },
                    wdaFallback: { try self.mutate("wda/swipe", ["direction": .string(direction)]) }
                )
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
                try performHIDWithFallback(
                    "drag",
                    hid: {
                        try simulatorHID.drag(
                            fromX: fromX,
                            fromY: fromY,
                            toX: toX,
                            toY: toY,
                            duration: duration,
                            viewportSize: self.lastViewportSize
                        )
                    },
                    wdaFallback: {
                        try self.performWDADrag(
                            fromX: fromX,
                            fromY: fromY,
                            toX: toX,
                            toY: toY,
                            duration: duration
                        )
                    }
                )
            } else {
                try performWDADrag(fromX: fromX, fromY: fromY, toX: toX, toY: toY, duration: duration)
            }
        case "PressButton":
            let buttonName = try string("name")
            guard ["home", "volumeUp", "volumeDown"].contains(buttonName) else {
                throw Failure.malformed("invalid button name \(buttonName); expected home, volumeUp, or volumeDown")
            }
            try mutate("wda/pressButton", ["name": .string(buttonName)])
        case "Activate":
            // Brings the app to the foreground, launching it if it isn't running.
            try mutate("wda/apps/activate", ["bundleId": .string(configuration.bundleIdentifier)])
        case "Wait":
            let milliseconds = try number("ms")
            guard (0...10_000).contains(milliseconds) else {
                throw Failure.malformed("wait must be between 0 and 10000 ms")
            }
            Thread.sleep(forTimeInterval: milliseconds / 1000)
        default: throw Failure.malformed("unknown action \(tag)")
        }
    }

    private func performWDATap(x: Double, y: Double) throws {
        try performTouchActions([
            ["type": "pointerMove", "duration": 0, "x": .int(Int(x.rounded())), "y": .int(Int(y.rounded()))],
            ["type": "pointerDown", "button": 0],
            ["type": "pause", "duration": 40],
            ["type": "pointerUp", "button": 0],
        ])
    }

    private func performWDADrag(fromX: Double, fromY: Double, toX: Double, toY: Double, duration: Double) throws {
        try performTouchActions([
            ["type": "pointerMove", "duration": 0, "x": .int(Int(fromX.rounded())), "y": .int(Int(fromY.rounded()))],
            ["type": "pointerDown", "button": 0],
            ["type": "pointerMove", "duration": .int(Int((duration * 1000).rounded())), "x": .int(Int(toX.rounded())), "y": .int(Int(toY.rounded()))],
            ["type": "pointerUp", "button": 0],
        ])
    }

    private func performTouchActions(_ steps: [JSONValue]) throws {
        try mutate("actions", ["actions": [[
            "type": "pointer",
            "id": "finger1",
            "parameters": ["pointerType": "touch"],
            "actions": .array(steps),
        ]]])
    }

    private func performHIDWithFallback(
        _ kind: String,
        hid: () throws -> Void,
        wdaFallback: () throws -> Void
    ) throws {
        do {
            try performHID(kind, hid)
        } catch {
            log("simulator-hid \(kind) failed (\(error)); falling back to WDA HTTP")
            try wdaFallback()
        }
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

    private func request(
        _ method: String,
        _ path: String,
        body: JSONValue? = nil,
        query: [URLQueryItem] = [],
        timeoutOverride: TimeInterval? = nil
    ) throws -> JSONValue {
        let timeout = timeoutOverride ?? configuration.requestTimeout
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
        var request = URLRequest(url: components.url!, timeoutInterval: timeout)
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
        guard pending.completed.wait(timeout: .now() + timeout) == .success else {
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
/// `GET /screenshot`, and drives single-read visual-quiet settling even when
/// screenshots are disabled.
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
    private weak var parserTask: URLSessionDataTask?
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
        let (taskToStart, oldTask, oldSession) = makeTaskLocked()
        lock.unlock()
        oldTask?.cancel()
        oldSession?.invalidateAndCancel()
        taskToStart?.resume()
    }

    private func makeTaskLocked() -> (newTask: URLSessionDataTask?, oldTask: URLSessionDataTask?, oldSession: URLSession?) {
        guard !stopped else { return (nil, nil, nil) }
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
        return (dataTask, oldTask, oldSession)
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
        var oldTask: URLSessionDataTask? = nil
        var oldSession: URLSession? = nil
        if failed && !hasAnyFrame && !stopped && nowStart >= nextReconnectTime {
            streamFailed = false
            (reconnectTask, oldTask, oldSession) = makeTaskLocked()
        }
        lock.unlock()
        oldTask?.cancel()
        oldSession?.invalidateAndCancel()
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
        // Use >= 500 ms stall tolerance so capped MJPEG framerates (5–15 FPS)
        // or brief host load spikes do not falsely fall back to 2-read source_diff.
        let stallTimeoutSec = max(0.5, quietDuration * 4.0)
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
        markStreamFailed(forTask: task, forSession: session)
    }

    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        markStreamFailed(forTask: nil, forSession: session)
    }

    private func markStreamFailed(forTask completedTask: URLSessionTask?, forSession invalidatedSession: URLSession?) {
        let now = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        if let completedTask, let currentTask = task, completedTask !== currentTask {
            lock.unlock()
            return
        }
        if let invalidatedSession, let currentSession = session, invalidatedSession !== currentSession {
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

    private func isCurrentTask(_ dataTask: URLSessionDataTask, session candidateSession: URLSession) -> Bool {
        lock.lock()
        let current = !stopped && self.session === candidateSession && self.task === dataTask
        lock.unlock()
        return current
    }

    private func resetParserForTaskIfNeeded(_ dataTask: URLSessionDataTask) {
        if parserTask !== dataTask {
            buffer.removeAll(keepingCapacity: true)
            partBuffer.removeAll(keepingCapacity: true)
            partMode = false
            expectedPartLength = nil
            parserTask = dataTask
        }
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard isCurrentTask(dataTask, session: session) else {
            completionHandler(.cancel)
            return
        }
        resetParserForTaskIfNeeded(dataTask)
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
        guard isCurrentTask(dataTask, session: session) else { return }
        resetParserForTaskIfNeeded(dataTask)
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
