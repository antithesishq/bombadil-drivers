#if os(macOS)
import AppKit
import ApplicationServices
import BombadilDriver
import CoreMedia
import CoreVideo
import Darwin
import Foundation
import ImageIO
import ScreenCaptureKit
import UniformTypeIdentifiers

public struct MacAppDriverError: Error, CustomStringConvertible, Sendable {
    public let description: String
    public init(_ description: String) { self.description = description }
}

public enum MacAppScreenshotFormat: String, Equatable, Sendable {
    case jpeg
    case png
}

public enum MacAppCLIParseError: Error, Equatable, CustomStringConvertible, Sendable {
    case helpRequested
    case checkAccessRequested
    case invalid(String)

    public var description: String {
        switch self {
        case .helpRequested: return "help requested"
        case .checkAccessRequested: return "check-access requested"
        case .invalid(let message): return message
        }
    }
}

/// Thread-safe box for bridging completion handlers with bounded waits under Swift 6 concurrency.
private final class LockedBox<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var _value: Value

    init(_ value: Value) {
        self._value = value
    }

    func get() -> Value {
        lock.lock()
        defer { lock.unlock() }
        return _value
    }

    func set(_ value: Value) {
        lock.lock()
        _value = value
        lock.unlock()
    }
}

/// Safe POSIX write to stderr that never raises Obj-C `NSFileHandleOperationException`.
private func writeStderrPOSIX(_ string: String) {
    let bytes = Array(string.utf8)
    bytes.withUnsafeBytes { raw in
        guard let base = raw.baseAddress else { return }
        var offset = 0
        while offset < raw.count {
            let written = Darwin.write(STDERR_FILENO, base.advanced(by: offset), raw.count - offset)
            if written < 0 {
                if errno == EINTR { continue }
                return
            }
            if written == 0 { return }
            offset += written
        }
    }
}

/// How `MacAppDriver` launches and observes an app.
public struct MacAppConfiguration: Equatable, Sendable {
    /// Executable to launch: the app's `Contents/MacOS/...` binary, or a
    /// wrapper such as `/usr/bin/sandbox-exec` that execs it in place, so
    /// that the launched process is the app.
    public var executable: String
    public var arguments: [String]
    /// Added to the driver's own environment.
    public var environment: [String: String]
    /// Where the app's stdout and stderr go; the driver's stderr if nil.
    public var appLogPath: String?
    /// How long to wait for the app to show a window or a menu bar extra.
    public var launchTimeout: TimeInterval = 30
    /// The state is settled once two reads `settleInterval` apart are
    /// equal and responsive (or quiet under AXObserver). `settleTimeout == 0`
    /// takes one snapshot and reports `settled: false`.
    public var settleTimeout: TimeInterval = 3
    public var settleInterval: TimeInterval = 0.016
    /// Bounds on the size of the reported tree.
    public var maxNodes = 3000
    public var maxDepth = 40
    /// Wall-clock AX latency threshold in milliseconds for hang detection.
    public var hangThresholdMs = 3000
    /// Global Accessibility IPC messaging timeout in seconds.
    public var axTimeout: TimeInterval = 3.0
    /// Report the app's main menu bar (`menuBar`) too.
    public var includeMainMenu = false
    /// Capture window screenshots via ScreenCaptureKit.
    public var screenshots = true
    /// Screenshot encoding format (`jpeg` or `png`).
    public var screenshotFormat: MacAppScreenshotFormat = .jpeg
    /// Subscribe to AXObserver notifications to avoid redundant mid-animation
    /// tree reads while settling.
    public var useAXObserver = true
    /// Dispatch `Press` actions with valid on-screen frames as real CGEvent
    /// mouse clicks instead of `AXPress` (avoids synchronous AppKit button
    /// highlight animation stalls).
    public var useCGEventClicks = false
    /// Set `AXManualAccessibility = true` on the launched app so Electron /
    /// Chromium / WebView apps expose their DOM accessibility trees.
    public var enableWebAccessibility = false
    /// Stream unified `os_log` faults/errors for the target app PID.
    public var enableOSLog = true
    /// Log phase timings to stderr without adding volatile values to the state.
    public var profile = false
    /// Announced to Bombadil; launching and settling can take a while.
    public var stallTimeoutMs = 90_000

    public init(executable: String, arguments: [String] = [], environment: [String: String] = [:]) {
        self.executable = executable
        self.arguments = arguments
        self.environment = environment
    }

    public static let cliUsage = """
        usage: bombadil-macos [options] -- <executable> [arguments...]
               bombadil-macos --check-access

        Launches <executable> (an app's Contents/MacOS binary, or a wrapper that
        execs it) and drives it for Bombadil over stdin and stdout.

        options:
          --arg VALUE                  pass an argument to the app (repeatable)
          --env NAME=VALUE             set an environment variable for the app (repeatable)
          --app-log PATH               write the app's stdout and stderr to PATH
          --launch-timeout-ms N        wait N ms for a window or menu bar extra (30000)
          --settle-timeout-ms N        wait at most N ms for the state to settle (3000; 0 = one snapshot)
          --settle-interval-ms N       interval / quiet window in ms (16)
          --max-nodes N                maximum accessibility nodes per state (3000)
          --max-depth N                maximum accessibility tree depth (40)
          --hang-threshold-ms N        wall-clock AX threshold in ms to flag a hang (3000)
          --ax-timeout-ms N            AX messaging timeout in ms (3000)
          --stall-timeout-ms N         stall timeout announced to Bombadil (90000)
          --include-main-menu          report the app's main menu bar as `menuBar`
          --no-ax-observer             disable AXObserver event-driven settling
          --cgevent-clicks             dispatch Press via real CGEvent mouse clicks when frame is known
          --enable-web-accessibility   set AXManualAccessibility=true for Electron/Chromium/WebView apps
          --no-os-log                  disable unified os_log fault/error streaming
          --no-screenshots             omit window screenshots
          --screenshot-format jpeg|png screenshot encoding format (jpeg)
          --profile                    log capture and action timings to stderr
          --check-access               check Accessibility and Screen Recording permissions
        """

    /// Parses CLI arguments (excluding `argv[0]`). Only treats `-h`/`--help`
    /// and `--check-access` as driver flags when in option position (before `--`
    /// and not as an option's value).
    public static func parseCLIArguments(_ rawArgs: [String]) throws -> MacAppConfiguration {
        var configuration = MacAppConfiguration(executable: "")
        var arguments = ArraySlice(rawArgs)
        var extraArgs: [String] = []
        var checkAccess = false

        func requireValue(_ option: String) throws -> String {
            guard let value = arguments.popFirst() else {
                throw MacAppCLIParseError.invalid("\(option) needs a value")
            }
            return value
        }
        func requirePositiveInt(_ option: String, allowZero: Bool = false) throws -> Int {
            let raw = try requireValue(option)
            guard let value = Int(raw), value >= (allowZero ? 0 : 1) else {
                throw MacAppCLIParseError.invalid(
                    "\(option) needs a \(allowZero ? "nonnegative" : "positive") integer")
            }
            return value
        }

        parsing: while let argument = arguments.popFirst() {
            switch argument {
            case "--":
                break parsing
            case "--arg":
                extraArgs.append(try requireValue(argument))
            case "--env":
                let pair = try requireValue(argument)
                guard let equals = pair.firstIndex(of: "=") else {
                    throw MacAppCLIParseError.invalid("--env needs NAME=VALUE, not \(pair)")
                }
                configuration.environment[String(pair[..<equals])] = String(pair[pair.index(after: equals)...])
            case "--app-log":
                configuration.appLogPath = try requireValue(argument)
            case "--launch-timeout-ms":
                configuration.launchTimeout = Double(try requirePositiveInt(argument)) / 1000
            case "--settle-timeout-ms":
                configuration.settleTimeout = Double(try requirePositiveInt(argument, allowZero: true)) / 1000
            case "--settle-interval-ms":
                configuration.settleInterval = Double(try requirePositiveInt(argument)) / 1000
            case "--max-nodes":
                configuration.maxNodes = try requirePositiveInt(argument)
            case "--max-depth":
                configuration.maxDepth = try requirePositiveInt(argument)
            case "--hang-threshold-ms":
                configuration.hangThresholdMs = try requirePositiveInt(argument)
            case "--ax-timeout-ms":
                configuration.axTimeout = Double(try requirePositiveInt(argument)) / 1000
            case "--stall-timeout-ms":
                configuration.stallTimeoutMs = try requirePositiveInt(argument)
            case "--include-main-menu":
                configuration.includeMainMenu = true
            case "--no-ax-observer":
                configuration.useAXObserver = false
            case "--cgevent-clicks":
                configuration.useCGEventClicks = true
            case "--enable-web-accessibility":
                configuration.enableWebAccessibility = true
            case "--no-os-log":
                configuration.enableOSLog = false
            case "--no-screenshots":
                configuration.screenshots = false
            case "--screenshot-format":
                let raw = try requireValue(argument).lowercased()
                guard let fmt = MacAppScreenshotFormat(rawValue: raw) else {
                    throw MacAppCLIParseError.invalid("--screenshot-format must be `jpeg` or `png`, not \(raw)")
                }
                configuration.screenshotFormat = fmt
            case "--profile":
                configuration.profile = true
            case "--check-access":
                checkAccess = true
            case "-h", "--help":
                throw MacAppCLIParseError.helpRequested
            default:
                throw MacAppCLIParseError.invalid("unknown option \(argument)")
            }
        }

        if checkAccess {
            throw MacAppCLIParseError.checkAccessRequested
        }

        guard let executable = arguments.popFirst() else {
            throw MacAppCLIParseError.invalid("missing the app's executable")
        }
        configuration.executable = executable
        configuration.arguments = extraArgs + Array(arguments)
        return configuration
    }
}

/// A `BombadilDriver` for any macOS app, built on the Accessibility API.
public final class MacAppDriver: BombadilDriver {
    public let name = "bombadil-macos"
    public var stallTimeoutMs: Int? { configuration.stallTimeoutMs }
    public var profilingEnabled: Bool { configuration.profile }
    public private(set) var stateMetadata = StateMetadata()

    static let maxValueStringChars = 4096

    struct RootsProfile {
        var totalNs: UInt64 = 0
        var appIpcNs: UInt64 = 0
        var extrasIpcNs: UInt64 = 0
        var childRoleIpcNs: UInt64 = 0
        var menuIpcNs: UInt64 = 0
        var ipcCalls: Int = 0
    }

    struct TreeProfile {
        var totalNs: UInt64 = 0
        var roots: RootsProfile = RootsProfile()
        var nodeAxIpcNs: UInt64 = 0
        var nodeAxIpcCalls: Int = 0
        var nodes: Int = 0
        var responsive: Bool = true
        var swiftBuildNs: UInt64 {
            let accounted = roots.totalNs &+ nodeAxIpcNs
            return totalNs > accounted ? totalNs &- accounted : 0
        }
    }

    struct FindProfile {
        var called: Bool = false
        var totalNs: UInt64 = 0
        var cacheVerifyNs: UInt64 = 0
        var fallbackNs: UInt64 = 0
        var ipcCalls: Int = 0
        var outcome: String = "none"
    }

    struct PerformProfile {
        var totalNs: UInt64 = 0
        var parseActionNs: UInt64 = 0
        var actionKind: String = "none"
        var find: FindProfile = FindProfile()
        var axCopyActionNamesNs: UInt64 = 0
        var axPerformActionNs: UInt64 = 0
        var elementCenterIpcNs: UInt64 = 0
        var activateNs: UInt64 = 0
        var cgeventPostNs: UInt64 = 0
        var focusIpcNs: UInt64 = 0
        var openMenuWalkNs: UInt64 = 0
        var ipcCalls: Int = 0
        var failed: Bool = false
        var notAppliedFastPath: Bool = false
        var textLen: Int = 0
    }

    struct SettleProfile {
        var totalNs: UInt64 = 0
        var reads: Int = 0
        var settled: Bool = false
        var preQuietNs: UInt64 = 0
        var preQuietTriggered: Bool = false
        var tree1: TreeProfile = TreeProfile()
        var tree2: TreeProfile = TreeProfile()
        var extraTreesNs: UInt64 = 0
        var extraTreesNodes: Int = 0
        var extraTreesRootsNs: UInt64 = 0
        var extraTreesAxIpcNs: UInt64 = 0
        var extraTreesSwiftNs: UInt64 = 0
        var extraTreesIpcCalls: Int = 0
        var waitNs: UInt64 = 0
        var waitIterations: Int = 0
        var waitMutations: Int = 0
        var postQuietNs: UInt64 = 0
        var postQuietCount: Int = 0
        var prefetchStartNs: UInt64 = 0
        var eqNs: UInt64 = 0
        var eqChecks: Int = 0
        var wastedPrefetches: Int = 0
    }

    private enum InternalActionError: Error, CustomStringConvertible {
        case staleCachedElement

        var description: String {
            switch self {
            case .staleCachedElement:
                return "element is no longer valid (stale accessibility handle)"
            }
        }
    }

    var stepCounter: Int = 0
    var lastRootsProfile = RootsProfile()
    var currentTreeProfile = TreeProfile()
    var currentPerformProfile = PerformProfile()
    var currentSettleProfile = SettleProfile()

    let configuration: MacAppConfiguration
    var process: Process?
    var app: AXUIElement?
    var oracles: MacOSOracles?
    var actionError: String?
    var screenshotDiagnostic: String?
    /// Last settled state and screenshot bytes for fast-path reuse strictly
    /// when an action is rejected before mutating the app (`not_applied`).
    var lastSettledState: JSONValue?
    var lastSettled = false
    var canReuseCachedScreenshot = false
    var cachedScreenshotData: Data?
    var cachedScreenshotFormat: WindowScreencastFormat?
    /// After a mutating API is called, failures may have partially applied the action.
    var actionAttempted = false
    /// True only for static/syntactic rejections where the live UI tree is guaranteed unchanged.
    var canFastReusePreviousState = false
    /// Cached once after `CGPreflightScreenCaptureAccess()` succeeds (process-lifetime permission).
    var screenCapturePermitted = false
    /// Open menu element detected during the most recent `readState()`.
    var lastOpenMenuElement: AXUIElement?
    /// Primary window element and even-rounded dimensions observed during the latest `readState()`.
    var lastPrimaryWindowElement: AXUIElement?
    var lastPrimaryWindowCount: Int = 0
    var lastPrimaryWindowSize: (width: Int, height: Int)?
    var lastPrimaryWindowMinimized: Bool = false
    var lastStateHasOverlay: Bool = false
    var streamPrimaryWindowElement: AXUIElement?
    /// Stream frame sequence captured immediately before `perform()`, for pixel-fresh screenshot waits.
    var preActionFrameSeq: UInt64 = 0
    /// Whether the most recent action produced AX mutations or tree changes.
    var lastStepMutated = false
    /// Type-erased `WindowScreencast` (macOS 14+) reused across states.
    var screencastStorage: AnyObject?
    /// Event-driven Accessibility observer for settling.
    var axObserver: AXMutationObserver?
    /// Cached live AX elements from the most recent `readState()`, keyed by path.
    var elementsByPath: [String: AXUIElement] = [:]
    /// Private CGEventSource isolated from physical keyboard/mouse modifier state.
    private lazy var privateEventSource: CGEventSource? = CGEventSource(stateID: .privateState)
    /// Per-step hang events and sample guard.
    var stepHangs: [MacOSHangEvent] = []
    var sampledThisStep = false
    /// Per-read truncation and in-app alert detection.
    var depthTruncated = false
    var detectedAppAlert: MacOSAlertInfo?

    /// Thread-safe launched PID and active oracles handle for signal handlers.
    private static let launchedPIDLock = NSLock()
    private static var _launchedPID: pid_t = 0
    private static weak var _activeOracles: MacOSOracles?
    public static var launchedPID: pid_t {
        launchedPIDLock.lock()
        defer { launchedPIDLock.unlock() }
        return _launchedPID
    }

    private static func setLaunchedPID(_ pid: pid_t) {
        launchedPIDLock.lock()
        _launchedPID = pid
        launchedPIDLock.unlock()
    }

    private static func setActiveOracles(_ oracles: MacOSOracles?) {
        launchedPIDLock.lock()
        _activeOracles = oracles
        launchedPIDLock.unlock()
    }

    /// Cancels active host oracles (`log stream`, `sample`) and terminates any
    /// currently tracked launched app process cleanly with `SIGTERM`, escalating
    /// to `SIGKILL` after `graceMs` if it does not exit.
    public static func terminateLaunchedProcess(graceMs: Int = 1500) {
        launchedPIDLock.lock()
        let pid = _launchedPID
        let oraclesToCancel = _activeOracles
        _launchedPID = 0
        _activeOracles = nil
        launchedPIDLock.unlock()

        oraclesToCancel?.cancel()

        guard pid > 0 else { return }
        _ = kill(pid, SIGTERM)
        let deadline = Date().addingTimeInterval(Double(max(graceMs, 50)) / 1000)
        while Date() < deadline {
            if kill(pid, 0) != 0 && errno == ESRCH { return }
            Thread.sleep(forTimeInterval: 0.025)
        }
        if kill(pid, 0) == 0 {
            _ = kill(pid, SIGKILL)
        }
    }

    public init(_ configuration: MacAppConfiguration) {
        self.configuration = configuration
    }

    deinit {
        stop()
    }

    // MARK: Session

    private func resetSessionState() {
        stepCounter = 0
        stateMetadata = StateMetadata()
        actionError = nil
        screenshotDiagnostic = nil
        lastSettledState = nil
        lastSettled = false
        canReuseCachedScreenshot = false
        cachedScreenshotData = nil
        cachedScreenshotFormat = nil
        actionAttempted = false
        canFastReusePreviousState = false
        lastOpenMenuElement = nil
        lastPrimaryWindowElement = nil
        lastPrimaryWindowCount = 0
        lastPrimaryWindowSize = nil
        lastPrimaryWindowMinimized = false
        lastStateHasOverlay = false
        streamPrimaryWindowElement = nil
        preActionFrameSeq = 0
        lastStepMutated = false
        elementsByPath.removeAll(keepingCapacity: false)
        unresponsive = false
        depthTruncated = false
        detectedAppAlert = nil
        stepHangs.removeAll(keepingCapacity: false)
        sampledThisStep = false
    }

    public func start() throws -> JSONValue {
        stop()
        resetSessionState()
        try Self.requireAccessibility()
        // Bound every read, so that a hung app can't stall the driver.
        AXUIElementSetMessagingTimeout(AXUIElementCreateSystemWide(), Float(configuration.axTimeout))

        let oracleManager = MacOSOracles(
            executablePath: configuration.executable,
            enableOSLog: configuration.enableOSLog
        )
        oracleManager.baselineDiagnosticReports()
        let outputPipe = oracleManager.prepareOutputPipe(appLogPath: configuration.appLogPath)
        self.oracles = oracleManager
        Self.setActiveOracles(oracleManager)

        let process = Process()
        process.executableURL = URL(fileURLWithPath: configuration.executable)
        process.arguments = configuration.arguments
        process.environment = ProcessInfo.processInfo.environment.merging(configuration.environment) { $1 }
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = outputPipe
        process.standardError = outputPipe
        do {
            try process.run()
        } catch {
            try? outputPipe.fileHandleForWriting.close()
            Self.setActiveOracles(nil)
            oracleManager.stop()
            self.oracles = nil
            throw error
        }
        try? outputPipe.fileHandleForWriting.close()
        self.process = process
        let pid = process.processIdentifier
        Self.setLaunchedPID(pid)
        oracleManager.startMonitoring(pid: pid)
        let app = AXUIElementCreateApplication(pid)
        self.app = app
        if configuration.enableWebAccessibility {
            _ = AXUIElementSetAttributeValue(app, "AXManualAccessibility" as CFString, kCFBooleanTrue)
        }
        log("launched \(configuration.executable) as pid \(pid)")

        let deadline = Date().addingTimeInterval(configuration.launchTimeout)
        while true {
            guard process.isRunning else {
                let signaled = process.terminationReason == .uncaughtSignal
                let sigLabel = signaled ? (macOSSignalName(for: process.terminationStatus) ?? "signal \(process.terminationStatus)") : "status \(process.terminationStatus)"
                let crashes = oracleManager.collectNewCrashes(pid: pid, waitBriefly: true)
                let crashSuffix = crashes.first.map { " (\($0.summary))" } ?? ""
                stop()
                throw MacAppDriverError("the app exited with \(sigLabel) while launching\(crashSuffix)")
            }
            if !statusItemElements(app).isEmpty || !topLevelElements(app).isEmpty { break }
            guard Date() < deadline else {
                stop()
                throw MacAppDriverError(
                    "the app showed no window or menu bar extra within \(Int(configuration.launchTimeout))s")
            }
            Thread.sleep(forTimeInterval: 0.2)
        }
        if configuration.enableWebAccessibility {
            _ = AXUIElementSetAttributeValue(app, "AXManualAccessibility" as CFString, kCFBooleanTrue)
        }
        // Register AXObserver after the app has created its WindowServer / AX connection.
        if configuration.useAXObserver {
            axObserver = AXMutationObserver(pid: pid)
            if axObserver != nil && configuration.profile {
                log("profile phase=ax_observer_init pid=\(pid)")
            }
        }
        // Start persistent SCStream in the background so it is already streaming
        // by the time the initial state finishes settling.
        if configuration.screenshots, #available(macOS 14.0, *), hasScreenCaptureAccess() {
            activeWindowScreencast().startStreamAsync(for: pid)
        }
        let state = settledState(preActionMutationCount: nil, isInitial: true)
        if configuration.profile {
            emitStepProfile(applyTotalNs: currentSettleProfile.totalNs, initial: true)
        }
        return state
    }

    public func apply(_ actionJSON: JSONValue) throws -> JSONValue {
        stepCounter += 1
        let prof = configuration.profile
        let started = prof ? DispatchTime.now().uptimeNanoseconds : 0
        if prof {
            currentPerformProfile = PerformProfile()
            currentSettleProfile = SettleProfile()
        }
        invalidatePrefetchedScreenshot()
        actionError = nil
        actionAttempted = false
        canFastReusePreviousState = false
        canReuseCachedScreenshot = false
        lastStepMutated = false
        stepHangs.removeAll(keepingCapacity: true)
        sampledThisStep = false
        stateMetadata = StateMetadata()
        let preActionMut = axObserver?.mutationCount
        if #available(macOS 14.0, *), let sc = screencastStorage as? WindowScreencast {
            preActionFrameSeq = sc.currentFrameSeq
        } else {
            preActionFrameSeq = 0
        }
        do {
            guard process?.isRunning == true else { throw MacAppDriverError("the app is not running") }
            let tParse0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let action: MacAppAction
            do {
                action = try MacAppAction(json: actionJSON)
            } catch {
                canFastReusePreviousState = true
                throw error
            }
            let tPerf0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            if prof { currentPerformProfile.parseActionNs = tPerf0 &- tParse0 }
            try perform(action)
            if prof { currentPerformProfile.totalNs = DispatchTime.now().uptimeNanoseconds &- tPerf0 }
        } catch {
            if prof {
                currentPerformProfile.failed = true
                if currentPerformProfile.totalNs == 0 {
                    currentPerformProfile.totalNs = DispatchTime.now().uptimeNanoseconds &- started
                }
            }
            actionError = "\(error)"
            if !actionAttempted { stateMetadata.notApplied = actionError }
            log("action \(actionJSON) failed: \(error)")
        }
        let noAsyncMutation = (preActionMut == nil) || (axObserver?.mutationCount == preActionMut)
        if !actionAttempted,
           canFastReusePreviousState,
           noAsyncMutation,
           stepHangs.isEmpty,
           !(oracles?.hasPendingFatalOrLogErrors() ?? false),
           let actionError,
           process?.isRunning == true,
           case .object(var previousFields)? = lastSettledState
        {
            previousFields["actionError"] = .string(actionError)
            previousFields["crashes"] = .array([])
            previousFields["hangs"] = .array([])
            previousFields["logErrors"] = .array([])
            canReuseCachedScreenshot = true
            stateMetadata.settled = lastSettled
            if prof {
                currentPerformProfile.notAppliedFastPath = true
                emitStepProfile(applyTotalNs: DispatchTime.now().uptimeNanoseconds &- started, initial: false)
            }
            return .object(previousFields)
        }
        let state = settledState(preActionMutationCount: preActionMut, isInitial: false)
        if prof {
            emitStepProfile(applyTotalNs: DispatchTime.now().uptimeNanoseconds &- started, initial: false)
        }
        return state
    }

    public func stop() {
        axObserver?.stop()
        axObserver = nil
        Self.setActiveOracles(nil)
        oracles?.stop()
        oracles = nil
        if #available(macOS 14.0, *), let screencast = screencastStorage as? WindowScreencast {
            screencast.stop()
            screencastStorage = nil
        }
        screenCapturePermitted = false
        lastOpenMenuElement = nil
        lastPrimaryWindowElement = nil
        lastPrimaryWindowCount = 0
        lastPrimaryWindowSize = nil
        lastPrimaryWindowMinimized = false
        lastStateHasOverlay = false
        streamPrimaryWindowElement = nil
        lastSettledState = nil
        lastSettled = false
        canReuseCachedScreenshot = false
        cachedScreenshotData = nil
        cachedScreenshotFormat = nil
        elementsByPath.removeAll()
        app = nil
        let proc = process
        process = nil
        Self.setLaunchedPID(0)
        guard let proc else { return }
        if proc.isRunning {
            proc.terminate()
            let deadline = Date().addingTimeInterval(3)
            while proc.isRunning && Date() < deadline { Thread.sleep(forTimeInterval: 0.05) }
            if proc.isRunning { _ = kill(proc.processIdentifier, SIGKILL) }
            proc.waitUntilExit()
            log("stopped the app")
        }
    }

    /// Throws, and asks macOS to prompt the user, if this process may not
    /// use the Accessibility API.
    public static func requireAccessibility() throws {
        if AXIsProcessTrusted() { return }
        let prompt = kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String
        _ = AXIsProcessTrustedWithOptions([prompt: true] as CFDictionary)
        let path = Bundle.main.executableURL?.resolvingSymlinksInPath().path ?? CommandLine.arguments[0]
        throw MacAppDriverError("""
            this process may not use the Accessibility API. Allow \(path) in System Settings > \
            Privacy & Security > Accessibility, and run it in the user's GUI session (not straight \
            from ssh; see scripts/run-in-gui-session.sh)
            """)
    }

    /// Returns whether Screen Recording permission is currently granted.
    public static func hasScreenCapturePermission() -> Bool {
        CGPreflightScreenCaptureAccess()
    }

    // MARK: Responsiveness & Hang Tracking

    private func isAppAXResponsive() -> Bool {
        guard let app, process?.isRunning == true else { return false }
        AXUIElementSetMessagingTimeout(app, 0.5)
        defer { AXUIElementSetMessagingTimeout(app, 0) }
        var roleRef: CFTypeRef?
        let err = AXUIElementCopyAttributeValue(app, kAXRoleAttribute as CFString, &roleRef)
        return err == .success
    }

    private func recordHangIfNeeded(source: String, elapsedNs: UInt64, timedOut: Bool) {
        let elapsedMs = Int(elapsedNs / 1_000_000)
        guard timedOut || elapsedMs >= configuration.hangThresholdMs else { return }
        guard let process else { return }
        // Distinguish ReportCrash-suspended exit from a genuine hang.
        if timedOut, oracles?.waitForBriefExit(process: process, timeoutSeconds: 0.25) == true || !process.isRunning {
            return
        }
        guard process.isRunning else { return }
        let sample: String?
        if !sampledThisStep {
            sampledThisStep = true
            sample = oracles?.sampleProcess(pid: process.processIdentifier)
        } else {
            sample = nil
        }
        stepHangs.append(MacOSHangEvent(
            source: source,
            durationMs: elapsedMs,
            recovered: !timedOut,
            sample: sample
        ))
    }

    /// Handles `kAXErrorCannotComplete` on an element read without falsely
    /// flagging a single dead/transient/XPC element as an app-wide hang.
    private func handleCannotComplete(source: String, elapsedNs: UInt64, isAppLevel: Bool) {
        let elapsedMs = Int(elapsedNs / 1_000_000)
        if !isAppLevel && elapsedMs < min(configuration.hangThresholdMs, 500) {
            // Fast failure on a single element — probe app before marking unresponsive.
            if isAppAXResponsive() { return }
        }
        unresponsive = true
        recordHangIfNeeded(source: source, elapsedNs: elapsedNs, timedOut: true)
    }

    // MARK: State

    struct Root {
        let name: String
        let elements: [AXUIElement]
    }

    private static let appRootAttributesCF: CFArray = [
        "AXExtrasMenuBar", kAXWindowsAttribute, kAXChildrenAttribute, kAXMenuBarAttribute,
        kAXFocusedWindowAttribute, kAXMainWindowAttribute,
    ] as [String] as CFArray

    func roots() -> [Root] {
        guard let app else { return [] }
        let prof = configuration.profile
        var rp = RootsProfile()
        let tRoots0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        var values: CFArray?
        let tApp0 = DispatchTime.now().uptimeNanoseconds
        let status = AXUIElementCopyMultipleAttributeValues(
            app, Self.appRootAttributesCF, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
        let appElapsedNs = DispatchTime.now().uptimeNanoseconds &- tApp0
        if prof {
            rp.appIpcNs = appElapsedNs
            rp.ipcCalls += 1
        }
        if status == .cannotComplete {
            handleCannotComplete(source: "ax_roots", elapsedNs: appElapsedNs, isAppLevel: true)
            return []
        } else {
            recordHangIfNeeded(source: "ax_roots_slow", elapsedNs: appElapsedNs, timedOut: false)
        }

        let raw = (values as [AnyObject]?) ?? []
        func valid(_ index: Int) -> AnyObject? {
            guard index < raw.count else { return nil }
            let val = raw[index]
            if CFGetTypeID(val) == AXValueGetTypeID(), AXValueGetType(val as! AXValue) == .axError {
                return nil
            }
            return val
        }

        let extrasElements: [AXUIElement] = {
            guard !unresponsive, let extras = valid(0), CFGetTypeID(extras) == AXUIElementGetTypeID() else { return [] }
            let t0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let elems = children(extras as! AXUIElement)
            if prof {
                rp.extrasIpcNs &+= DispatchTime.now().uptimeNanoseconds &- t0
                rp.ipcCalls += 1
            }
            return elems
        }()

        let windows = (valid(1) as? [AXUIElement]) ?? []
        let appChildren = (valid(2) as? [AXUIElement]) ?? []
        let extrasObj = valid(0)
        let menuBarObj = valid(3)
        let focusedWindow = (valid(4) != nil && CFGetTypeID(valid(4)!) == AXUIElementGetTypeID())
            ? (valid(4) as! AXUIElement) : nil
        let mainWindow = (valid(5) != nil && CFGetTypeID(valid(5)!) == AXUIElementGetTypeID())
            ? (valid(5) as! AXUIElement) : nil

        // Prioritize focused window, popovers/detached menus/overlays from appChildren,
        // main window, then remaining windows so active surfaces are never starved.
        var overlays: [AXUIElement] = []
        for element in appChildren {
            if unresponsive { break }
            if CFEqual(element, app) { continue }
            if let extrasObj, CFEqual(element, extrasObj) { continue }
            if let menuBarObj, CFEqual(element, menuBarObj) { continue }
            if windows.contains(where: { CFEqual($0, element) }) { continue }
            let t0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let role: String? = attribute(element, kAXRoleAttribute)
            if prof {
                rp.childRoleIpcNs &+= DispatchTime.now().uptimeNanoseconds &- t0
                rp.ipcCalls += 1
            }
            if role == kAXMenuBarRole as String || role == kAXApplicationRole as String { continue }
            if !overlays.contains(where: { CFEqual($0, element) }) {
                overlays.append(element)
            }
        }

        var topLevel: [AXUIElement] = []
        topLevel.reserveCapacity(windows.count + overlays.count + 2)
        func appendUnique(_ element: AXUIElement) {
            if CFEqual(element, app) { return }
            if topLevel.contains(where: { CFEqual($0, element) }) { return }
            topLevel.append(element)
        }
        // Detached overlays (popovers/open menus) and focused/main windows come first.
        for overlay in overlays { appendUnique(overlay) }
        if let focusedWindow { appendUnique(focusedWindow) }
        if let mainWindow { appendUnique(mainWindow) }
        for element in windows { appendUnique(element) }

        var result = [
            Root(name: "statusItems", elements: extrasElements),
            Root(name: "windows", elements: topLevel),
        ]
        if configuration.includeMainMenu, !unresponsive {
            let menuElements: [AXUIElement] = {
                guard let bar = valid(3), CFGetTypeID(bar) == AXUIElementGetTypeID() else { return [] }
                let t0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                let elems = children(bar as! AXUIElement)
                if prof {
                    rp.menuIpcNs &+= DispatchTime.now().uptimeNanoseconds &- t0
                    rp.ipcCalls += 1
                }
                return elems
            }()
            result.append(Root(name: "menuBar", elements: menuElements))
        }
        if prof {
            rp.totalNs = DispatchTime.now().uptimeNanoseconds &- tRoots0
            lastRootsProfile = rp
        }
        return result
    }

    func statusItemElements(_ app: AXUIElement) -> [AXUIElement] {
        let extras: AXUIElement? = attribute(app, "AXExtrasMenuBar")
        return extras.map { children($0) } ?? []
    }

    /// The app's windows and other top-level elements, such as menus it
    /// opened outside a menu bar.
    func topLevelElements(_ app: AXUIElement) -> [AXUIElement] {
        var elements: [AXUIElement] = []
        let windows: [AXUIElement] = attribute(app, kAXWindowsAttribute) ?? []
        for element in windows + children(app) {
            if CFEqual(element, app) { continue }
            let role: String? = attribute(element, kAXRoleAttribute)
            if role == kAXMenuBarRole as String || role == kAXApplicationRole as String { continue }
            if elements.contains(where: { CFEqual($0, element) }) { continue }
            elements.append(element)
        }
        return elements
    }

    /// Set when a read timed out during `readState`, which then skips the
    /// rest of the tree.
    var unresponsive = false

    func readState(collectOracles: Bool = true) -> JSONValue {
        let prof = configuration.profile
        let started = prof ? DispatchTime.now().uptimeNanoseconds : 0
        if prof {
            currentTreeProfile = TreeProfile()
            lastRootsProfile = RootsProfile()
        }
        var totalBudget = configuration.maxNodes
        unresponsive = false
        depthTruncated = false
        detectedAppAlert = nil
        lastOpenMenuElement = nil
        lastPrimaryWindowElement = nil
        lastPrimaryWindowCount = 0
        lastPrimaryWindowSize = nil
        lastPrimaryWindowMinimized = false
        lastStateHasOverlay = false
        elementsByPath.removeAll(keepingCapacity: true)

        var state: [String: JSONValue] = [
            "running": .bool(process?.isRunning ?? false),
            "pid": .int(Int(process?.processIdentifier ?? 0)),
            "exit": .null,
            "actionError": actionError.map { .string($0) } ?? .null,
            "statusItems": [],
            "windows": [],
            "menuBar": [],
        ]

        if process?.isRunning ?? false {
            let rootList = roots()
            if prof { currentTreeProfile.roots = lastRootsProfile }
            for root in rootList {
                if unresponsive { break }
                if root.name == "windows" {
                    lastPrimaryWindowCount = root.elements.count
                    lastPrimaryWindowElement = root.elements.first
                }
                let count = root.elements.count
                var rendered: [JSONValue] = []
                rendered.reserveCapacity(count)
                for (index, element) in root.elements.enumerated() {
                    if unresponsive || totalBudget <= 0 { break }
                    // Fair-share node budget across top-level elements so one huge
                    // window/table never starves sheets, popovers, or secondary windows.
                    let remainingSiblings = count - index
                    let reservedForRest = max(0, remainingSiblings - 1) * min(64, max(1, totalBudget / max(1, remainingSiblings)))
                    var elementBudget = max(1, totalBudget - reservedForRest)
                    let startingBudget = elementBudget
                    let renderedNode = node(
                        element,
                        path: "\(root.name)/\(index)",
                        depth: 0,
                        budget: &elementBudget,
                        clipRect: nil
                    )
                    let consumed = startingBudget - elementBudget
                    totalBudget = max(0, totalBudget - consumed)
                    if !unresponsive {
                        rendered.append(renderedNode)
                    }
                }
                state[root.name] = .array(rendered)
            }
            if let windowsArr = state["windows"], case .array(let winNodes) = windowsArr,
               case .object(let firstWin)? = winNodes.first
            {
                if case .bool(true)? = firstWin["minimized"] {
                    lastPrimaryWindowMinimized = true
                }
                if case .object(let frameObj)? = firstWin["frame"],
                   case .int(let w)? = frameObj["width"],
                   case .int(let h)? = frameObj["height"],
                   w >= 40, h >= 40
                {
                    let evenW = max(2, w + (w & 1))
                    let evenH = max(2, h + (h & 1))
                    lastPrimaryWindowSize = (evenW, evenH)
                }
            }
            if detectedAppAlert != nil || lastOpenMenuElement != nil || lastPrimaryWindowCount > 1 {
                lastStateHasOverlay = true
            }
        }

        // Re-check process liveness AFTER the AX walk (and wait briefly on `.cannotComplete`
        // so `ReportCrash`-suspended mid-walk crashes are classified as crashes, not hangs).
        if let process {
            if unresponsive && process.isRunning {
                _ = oracles?.waitForBriefExit(process: process, timeoutSeconds: 0.25)
            }
            if !process.isRunning {
                unresponsive = false
                let signaled = process.terminationReason == .uncaughtSignal
                let sigName = signaled ? macOSSignalName(for: process.terminationStatus) : nil
                state["running"] = .bool(false)
                state["exit"] = [
                    "status": .int(Int(process.terminationStatus)),
                    "signaled": .bool(signaled),
                    "signal": sigName.map(JSONValue.string) ?? .null,
                ]
                state["statusItems"] = .array([])
                state["windows"] = .array([])
                state["menuBar"] = .array([])
            } else {
                state["running"] = .bool(true)
            }
        }

        let isRunningNow = (state["running"] == .bool(true))
        let pid = process?.processIdentifier
        let fgApp = queryForegroundApp(targetPID: pid)
        let sysAlerts = isRunningNow ? querySystemAlerts(targetPID: pid, foregroundApp: fgApp) : []
        let primaryAlert = detectedAppAlert ?? sysAlerts.first

        state["truncated"] = .bool(totalBudget <= 0 || depthTruncated)
        state["depthTruncated"] = .bool(depthTruncated)
        state["responsive"] = .bool(!unresponsive)
        state["hangs"] = .array(stepHangs.map { $0.toJSON() })
        state["foregroundApp"] = fgApp?.toJSON() ?? .null
        state["alert"] = primaryAlert?.toJSON() ?? .null
        state["systemAlerts"] = .array(sysAlerts.map { $0.toJSON() })

        if collectOracles {
            let fatalLogSeen = oracles?.consumeFatalLogFlag() ?? false
            let shouldWaitForIps = !isRunningNow && process != nil
            let crashes = oracles?.collectNewCrashes(
                pid: pid,
                waitBriefly: shouldWaitForIps || fatalLogSeen
            ) ?? []
            let logErrors = oracles?.drainLogErrors() ?? []
            state["crashes"] = .array(crashes.map { $0.toJSON() })
            state["logErrors"] = .array(logErrors.map { $0.toJSON() })
        } else {
            state["crashes"] = .array([])
            state["logErrors"] = .array([])
        }

        if prof {
            currentTreeProfile.totalNs = DispatchTime.now().uptimeNanoseconds &- started
            currentTreeProfile.nodes = configuration.maxNodes - totalBudget
            currentTreeProfile.responsive = !unresponsive
        }
        return .object(state)
    }

    /// Attaches one-shot per-step oracle results (`crashes`, `logErrors`, `hangs`)
    /// exactly once to the final settled state so intermediate settle reads never
    /// drain or drop crashes/logs.
    private func finalizeSettledState(_ state: JSONValue) -> JSONValue {
        guard case .object(var fields) = state else {
            recordVisualState(state)
            return state
        }
        let isRunningNow = (fields["running"] == .bool(true))
        let pid = process?.processIdentifier
        let fatalLogSeen = oracles?.consumeFatalLogFlag() ?? false
        let shouldWaitForIps = !isRunningNow && process != nil
        let crashes = oracles?.collectNewCrashes(
            pid: pid,
            waitBriefly: shouldWaitForIps || fatalLogSeen
        ) ?? []
        let logErrors = oracles?.drainLogErrors() ?? []
        fields["crashes"] = .array(crashes.map { $0.toJSON() })
        fields["hangs"] = .array(stepHangs.map { $0.toJSON() })
        fields["logErrors"] = .array(logErrors.map { $0.toJSON() })
        let finalized = JSONValue.object(fields)
        recordVisualState(finalized)
        return finalized
    }

    /// Queries the live foreground application via Accessibility (`kAXFocusedApplicationAttribute`)
    /// rather than `NSWorkspace.shared.frontmostApplication` (which goes stale without a pumping main RunLoop).
    func queryForegroundApp(targetPID: pid_t?) -> MacOSForegroundApp? {
        let sysWide = AXUIElementCreateSystemWide()
        var focusedRef: CFTypeRef?
        let err = AXUIElementCopyAttributeValue(sysWide, kAXFocusedApplicationAttribute as CFString, &focusedRef)
        var frontPid: pid_t = 0
        if err == .success, let focusedRef, CFGetTypeID(focusedRef) == AXUIElementGetTypeID() {
            AXUIElementGetPid(focusedRef as! AXUIElement, &frontPid)
        }
        if frontPid <= 0 {
            // Fallback: check frontmost normal window from WindowServer.
            let windows = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID)
                as? [[String: Any]] ?? []
            for info in windows {
                let layer = (info[kCGWindowLayer as String] as? NSNumber)?.intValue ?? 0
                guard layer == 0,
                      let ownerPid = (info[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value,
                      ownerPid > 0
                else { continue }
                frontPid = ownerPid
                break
            }
        }
        guard frontPid > 0 else { return nil }
        let runningApp = NSRunningApplication(processIdentifier: frontPid)
        return MacOSForegroundApp(
            name: runningApp?.localizedName,
            bundleId: runningApp?.bundleIdentifier,
            pid: Int(frontPid),
            isTarget: targetPID != nil && frontPid == targetPID
        )
    }

    private static let systemAlertBundlePrefixes: [(prefix: String, source: String)] = [
        ("com.apple.UserNotificationCenter", "tcc_prompt"),
        ("com.apple.CoreServicesUIAgent", "system_alert"),
        ("com.apple.ProblemReporter", "problem_reporter"),
        ("com.apple.SecurityAgent", "system_alert"),
        ("com.apple.UniversalAccessAuthWarn", "tcc_prompt"),
    ]

    private func querySystemAlerts(targetPID: pid_t?, foregroundApp: MacOSForegroundApp?) -> [MacOSAlertInfo] {
        guard let fg = foregroundApp, !fg.isTarget else { return [] }
        let bundle = fg.bundleId ?? ""
        let matched = Self.systemAlertBundlePrefixes.first { bundle.hasPrefix($0.prefix) }
        guard let matched else { return [] }
        let alertApp = AXUIElementCreateApplication(pid_t(fg.pid))
        AXUIElementSetMessagingTimeout(alertApp, 0.5)
        defer { AXUIElementSetMessagingTimeout(alertApp, 0) }
        var winRef: CFTypeRef?
        let winErr = AXUIElementCopyAttributeValue(alertApp, kAXFocusedWindowAttribute as CFString, &winRef)
        var title: String?
        var message: String?
        var buttons: [String] = []
        if winErr == .success, let winRef, CFGetTypeID(winRef) == AXUIElementGetTypeID() {
            let winEl = winRef as! AXUIElement
            var titleRef: CFTypeRef?
            if AXUIElementCopyAttributeValue(winEl, kAXTitleAttribute as CFString, &titleRef) == .success {
                title = extractString(titleRef)
            }
            var childBudget = 60
            collectAlertTextAndButtons(winEl, depth: 0, budget: &childBudget, texts: &message, buttons: &buttons)
        }
        return [
            MacOSAlertInfo(
                source: matched.source,
                ownerName: fg.name,
                ownerBundleId: fg.bundleId,
                ownerPid: fg.pid,
                title: title,
                message: message,
                buttons: buttons
            ),
        ]
    }

    private func collectAlertTextAndButtons(
        _ element: AXUIElement,
        depth: Int,
        budget: inout Int,
        texts: inout String?,
        buttons: inout [String]
    ) {
        guard depth < 6, budget > 0 else { return }
        budget -= 1
        var values: CFArray?
        let attrs: CFArray = [kAXRoleAttribute, kAXTitleAttribute, kAXValueAttribute, kAXChildrenAttribute] as [String] as CFArray
        guard AXUIElementCopyMultipleAttributeValues(element, attrs, AXCopyMultipleAttributeOptions(rawValue: 0), &values) == .success,
              let raw = values as? [AnyObject], raw.count == 4
        else { return }
        let role = extractString(raw[0])
        if role == kAXButtonRole as String, let btnTitle = extractString(raw[1]), !btnTitle.isEmpty {
            if !buttons.contains(btnTitle) { buttons.append(btnTitle) }
        } else if role == kAXStaticTextRole as String {
            let txt = extractString(raw[2]) ?? extractString(raw[1])
            if let txt, !txt.isEmpty {
                if let existing = texts {
                    if existing.count < 512 { texts = "\(existing)\n\(txt)" }
                } else {
                    texts = txt
                }
            }
        }
        if let kids = raw[3] as? [AXUIElement] {
            for kid in kids where budget > 0 {
                if CFEqual(kid, element) { continue }
                collectAlertTextAndButtons(kid, depth: depth + 1, budget: &budget, texts: &texts, buttons: &buttons)
            }
        }
    }

    /// Compares the UI-tree portions of two states (ignoring volatile per-step
    /// metadata like `actionError`, `logErrors`, `crashes`, `hangs`).
    static func statesHaveSameUITree(_ lhs: JSONValue, _ rhs: JSONValue) -> Bool {
        guard case .object(let a) = lhs, case .object(let b) = rhs else { return lhs == rhs }
        return a["running"] == b["running"]
            && a["responsive"] == b["responsive"]
            && a["windows"] == b["windows"]
            && a["statusItems"] == b["statusItems"]
            && a["menuBar"] == b["menuBar"]
            && a["alert"] == b["alert"]
    }

    func settledState(preActionMutationCount: UInt64? = nil, isInitial: Bool = false) -> JSONValue {
        let prof = configuration.profile
        let started = prof ? DispatchTime.now().uptimeNanoseconds : 0
        var sp = SettleProfile()
        let deadline = Date().addingTimeInterval(configuration.settleTimeout)
        var reads = 0
        defer {
            if prof {
                sp.totalNs = DispatchTime.now().uptimeNanoseconds &- started
                sp.reads = reads
                sp.settled = stateMetadata.settled
                currentSettleProfile = sp
            }
        }
        let streaming: Bool = {
            if #available(macOS 14.0, *), let sc = screencastStorage as? WindowScreencast {
                return sc.isStreaming
            }
            return false
        }()
        let shouldPrefetch: () -> Bool = { [self] in
            if !streaming { return true }
            // If window switched away from the streamed window, prefetch so capture() avoids sync stall.
            if let cur = self.lastPrimaryWindowElement, let prev = self.streamPrimaryWindowElement {
                return !CFEqual(cur, prev)
            }
            return false
        }

        guard configuration.settleTimeout > 0 else {
            reads = 1
            if shouldPrefetch() {
                let tPre0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                prefetchScreenshot(format: activeScreenshotFormat())
                if prof { sp.prefetchStartNs &+= DispatchTime.now().uptimeNanoseconds &- tPre0 }
            }
            let state = readState(collectOracles: false)
            if prof { sp.tree1 = currentTreeProfile }
            stateMetadata.settled = false
            return finalizeSettledState(state)
        }

        // Fast exit if the process already terminated.
        if let process, !process.isRunning {
            reads = 1
            let state = readState(collectOracles: false)
            if prof { sp.tree1 = currentTreeProfile }
            stateMetadata.settled = true
            return finalizeSettledState(state)
        }

        // Event-driven post-action settling when AXObserver is active.
        // Respects `configuration.settleInterval` (never clamping below 16ms) and
        // confirms with a second read when an unwatched tree change occurred.
        if !isInitial, let observer = axObserver {
            let baseMut = preActionMutationCount ?? observer.mutationCount
            let quietWindow = max(configuration.settleInterval, 0.016)
            var observedAXMutation = false
            if observer.mutationCount == baseMut {
                let tW0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                let mutated = observer.waitForMutation(
                    since: baseMut,
                    timeout: configuration.settleInterval,
                    deadline: deadline
                )
                if prof {
                    sp.waitNs &+= DispatchTime.now().uptimeNanoseconds &- tW0
                    sp.waitIterations += 1
                    if mutated { sp.waitMutations += 1 }
                }
                if mutated {
                    observedAXMutation = true
                    lastStepMutated = true
                    let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    _ = observer.waitForQuiet(window: quietWindow, deadline: deadline)
                    if prof {
                        sp.postQuietNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0
                        sp.postQuietCount += 1
                    }
                }
            } else {
                observedAXMutation = true
                lastStepMutated = true
                let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                _ = observer.waitForQuiet(window: quietWindow, deadline: deadline)
                if prof {
                    sp.postQuietNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0
                    sp.postQuietCount += 1
                }
            }

            var previous: JSONValue? = nil
            var previousResponsive = false
            while true {
                if shouldPrefetch() {
                    let tPre0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    prefetchScreenshot(format: activeScreenshotFormat())
                    if prof { sp.prefetchStartNs &+= DispatchTime.now().uptimeNanoseconds &- tPre0 }
                }
                let mutBeforeRead = observer.mutationCount
                let current = readState(collectOracles: false)
                reads += 1
                if prof {
                    if reads == 1 {
                        sp.tree1 = currentTreeProfile
                    } else if reads == 2 {
                        sp.tree2 = currentTreeProfile
                    } else {
                        sp.extraTreesNs &+= currentTreeProfile.totalNs
                        sp.extraTreesNodes += currentTreeProfile.nodes
                        sp.extraTreesRootsNs &+= currentTreeProfile.roots.totalNs
                        sp.extraTreesAxIpcNs &+= currentTreeProfile.nodeAxIpcNs
                        sp.extraTreesSwiftNs &+= currentTreeProfile.swiftBuildNs
                        sp.extraTreesIpcCalls += currentTreeProfile.roots.ipcCalls + currentTreeProfile.nodeAxIpcCalls
                    }
                }
                // Short-circuit immediately if app died or hung (don't hammer a hung app).
                if let process, !process.isRunning {
                    stateMetadata.settled = true
                    return finalizeSettledState(current)
                }
                if unresponsive {
                    if !streaming { invalidatePrefetchedScreenshot() }
                    stateMetadata.settled = false
                    return finalizeSettledState(current)
                }
                let mutatedDuringRead = observer.mutationCount != mutBeforeRead
                if mutatedDuringRead {
                    observedAXMutation = true
                    lastStepMutated = true
                }
                // Detect unwatched mutations (tree changed without any AXObserver notification).
                let unwatchedChange: Bool = {
                    guard reads == 1, !observedAXMutation, let prior = lastSettledState else { return false }
                    return !Self.statesHaveSameUITree(current, prior)
                }()
                if unwatchedChange {
                    lastStepMutated = true
                }
                if !mutatedDuringRead && !unwatchedChange {
                    stateMetadata.settled = true
                    return finalizeSettledState(current)
                }
                if let prev = previous, previousResponsive {
                    let tEq0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    let isEqual = Self.statesHaveSameUITree(current, prev)
                    if prof {
                        sp.eqNs &+= DispatchTime.now().uptimeNanoseconds &- tEq0
                        sp.eqChecks += 1
                    }
                    if isEqual {
                        stateMetadata.settled = true
                        return finalizeSettledState(current)
                    }
                }
                if shouldPrefetch() {
                    if prof { sp.wastedPrefetches += 1 }
                    invalidatePrefetchedScreenshot()
                }
                previous = current
                previousResponsive = !unresponsive
                guard Date() < deadline else { break }
                if unwatchedChange && !observedAXMutation {
                    Thread.sleep(forTimeInterval: min(configuration.settleInterval, max(0, deadline.timeIntervalSinceNow)))
                } else {
                    let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    _ = observer.waitForQuiet(window: quietWindow, deadline: deadline)
                    if prof {
                        sp.postQuietNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0
                        sp.postQuietCount += 1
                    }
                }
            }
            if !streaming { invalidatePrefetchedScreenshot() }
            stateMetadata.settled = false
            log("state didn't settle within \(configuration.settleTimeout)s")
            let fallback = previous ?? readState(collectOracles: false)
            return finalizeSettledState(fallback)
        }

        // Initial state or `--no-ax-observer`: confirm two equal responsive trees.
        reads += 1
        var previous = readState(collectOracles: false)
        if prof { sp.tree1 = currentTreeProfile }
        if unresponsive {
            stateMetadata.settled = false
            return finalizeSettledState(previous)
        }
        var previousResponsive = !unresponsive
        while Date() < deadline {
            if let process, !process.isRunning {
                stateMetadata.settled = true
                return finalizeSettledState(previous)
            }
            if let observer = axObserver {
                let beforeCount = observer.mutationCount
                let tW0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                let mutated = observer.waitForMutation(
                    since: beforeCount,
                    timeout: configuration.settleInterval,
                    deadline: deadline
                )
                if prof {
                    sp.waitNs &+= DispatchTime.now().uptimeNanoseconds &- tW0
                    sp.waitIterations += 1
                    if mutated { sp.waitMutations += 1 }
                }
                if mutated {
                    let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    _ = observer.waitForQuiet(window: max(configuration.settleInterval, 0.016), deadline: deadline)
                    if prof {
                        sp.postQuietNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0
                        sp.postQuietCount += 1
                    }
                }
            } else {
                let tW0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                Thread.sleep(forTimeInterval: configuration.settleInterval)
                if prof {
                    sp.waitNs &+= DispatchTime.now().uptimeNanoseconds &- tW0
                    sp.waitIterations += 1
                }
            }
            guard Date() < deadline else { break }
            if shouldPrefetch() {
                let tPre0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                prefetchScreenshot(format: activeScreenshotFormat())
                if prof { sp.prefetchStartNs &+= DispatchTime.now().uptimeNanoseconds &- tPre0 }
            }
            let current = readState(collectOracles: false)
            reads += 1
            if prof {
                if reads == 2 {
                    sp.tree2 = currentTreeProfile
                } else {
                    sp.extraTreesNs &+= currentTreeProfile.totalNs
                    sp.extraTreesNodes += currentTreeProfile.nodes
                    sp.extraTreesRootsNs &+= currentTreeProfile.roots.totalNs
                    sp.extraTreesAxIpcNs &+= currentTreeProfile.nodeAxIpcNs
                    sp.extraTreesSwiftNs &+= currentTreeProfile.swiftBuildNs
                    sp.extraTreesIpcCalls += currentTreeProfile.roots.ipcCalls + currentTreeProfile.nodeAxIpcCalls
                }
            }
            if unresponsive {
                if !streaming { invalidatePrefetchedScreenshot() }
                stateMetadata.settled = false
                return finalizeSettledState(current)
            }
            let tEq0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let isEqual = Self.statesHaveSameUITree(current, previous)
            if prof {
                sp.eqNs &+= DispatchTime.now().uptimeNanoseconds &- tEq0
                sp.eqChecks += 1
            }
            if isEqual && previousResponsive {
                stateMetadata.settled = true
                return finalizeSettledState(current)
            }
            if shouldPrefetch() {
                if prof { sp.wastedPrefetches += 1 }
                invalidatePrefetchedScreenshot()
            }
            previous = current
            previousResponsive = !unresponsive
        }
        if !streaming { invalidatePrefetchedScreenshot() }
        stateMetadata.settled = false
        log("state didn't settle within \(configuration.settleTimeout)s")
        return finalizeSettledState(previous)
    }

    static let nodeAttributes = [
        kAXRoleAttribute, kAXSubroleAttribute, kAXTitleAttribute, kAXValueAttribute,
        kAXIdentifierAttribute, kAXDescriptionAttribute, kAXEnabledAttribute, kAXFocusedAttribute,
        kAXSelectedAttribute, kAXMenuItemMarkCharAttribute, kAXPositionAttribute, kAXSizeAttribute,
        kAXChildrenAttribute, kAXHelpAttribute, kAXPlaceholderValueAttribute,
        kAXModalAttribute, kAXMainAttribute, kAXMinimizedAttribute,
    ] as [String]
    static let nodeAttributesCF: CFArray = nodeAttributes as CFArray

    private static let idxRole = 0
    private static let idxSubrole = 1
    private static let idxTitle = 2
    private static let idxValue = 3
    private static let idxIdentifier = 4
    private static let idxDescription = 5
    private static let idxEnabled = 6
    private static let idxFocused = 7
    private static let idxSelected = 8
    private static let idxMarkChar = 9
    private static let idxPosition = 10
    private static let idxSize = 11
    private static let idxChildren = 12
    private static let idxHelp = 13
    private static let idxPlaceholder = 14
    private static let idxModal = 15
    private static let idxMain = 16
    private static let idxMinimized = 17

    func node(
        _ element: AXUIElement,
        path: String,
        depth: Int,
        budget: inout Int,
        clipRect: CGRect?
    ) -> JSONValue {
        budget -= 1
        elementsByPath[path] = element
        var values: CFArray?
        if !unresponsive {
            let prof = configuration.profile
            let t0 = DispatchTime.now().uptimeNanoseconds
            let status = AXUIElementCopyMultipleAttributeValues(
                element, Self.nodeAttributesCF, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
            let elapsedNs = DispatchTime.now().uptimeNanoseconds &- t0
            if prof {
                currentTreeProfile.nodeAxIpcNs &+= elapsedNs
                currentTreeProfile.nodeAxIpcCalls += 1
            }
            if status == .cannotComplete {
                handleCannotComplete(source: "ax_node", elapsedNs: elapsedNs, isAppLevel: false)
            } else {
                recordHangIfNeeded(source: "ax_node_slow", elapsedNs: elapsedNs, timedOut: false)
            }
        }
        let raw = (values as [AnyObject]?) ?? []
        func value(_ index: Int) -> AnyObject? {
            guard index < raw.count else { return nil }
            let value = raw[index]
            if CFGetTypeID(value) == AXValueGetTypeID(),
                AXValueGetType(value as! AXValue) == .axError
            {
                return nil
            }
            return value
        }
        func string(_ index: Int) -> JSONValue {
            guard let s = extractString(value(index)) else { return .null }
            return .string(Self.capString(s, maxChars: Self.maxValueStringChars))
        }
        func bool(_ index: Int) -> JSONValue {
            (value(index) as? Bool).map { .bool($0) } ?? .null
        }

        let roleStr = extractString(value(Self.idxRole))
        let subroleStr = extractString(value(Self.idxSubrole))
        let roleJSON: JSONValue = roleStr.map(JSONValue.string) ?? .null
        var frame: JSONValue = .null
        var nodeRect: CGRect?
        var isClosedMenu = false
        if let position = value(Self.idxPosition).flatMap(point),
           let sz = value(Self.idxSize).flatMap(size)
        {
            if roleStr == kAXMenuRole as String {
                if sz.width > 0 && sz.height > 0 {
                    if lastOpenMenuElement == nil { lastOpenMenuElement = element }
                } else {
                    isClosedMenu = true
                }
            }
            let rect = CGRect(origin: position, size: sz)
            nodeRect = rect
            frame = [
                "x": .int(Int(position.x.rounded())), "y": .int(Int(position.y.rounded())),
                "width": .int(Int(sz.width.rounded(.up))), "height": .int(Int(sz.height.rounded(.up))),
            ]
        }

        let onScreen: Bool = {
            guard let rect = nodeRect, rect.width > 0, rect.height > 0 else { return false }
            if let clipRect { return clipRect.intersects(rect) }
            return true
        }()

        // Compute child clip rect (intersecting window and scroll area bounds).
        var childClip = clipRect
        if let rect = nodeRect, rect.width > 0, rect.height > 0 {
            if roleStr == kAXWindowRole as String || roleStr == kAXSheetRole as String || roleStr == kAXPopoverRole as String {
                childClip = rect
            } else if roleStr == kAXScrollAreaRole as String {
                childClip = clipRect.map { $0.intersection(rect) } ?? rect
            }
        }

        let modalJSON = bool(Self.idxModal)
        let isModal = (modalJSON == .bool(true))
        if detectedAppAlert == nil,
           (roleStr == kAXSheetRole as String || subroleStr == kAXDialogSubrole as String || subroleStr == kAXSystemDialogSubrole as String || isModal)
        {
            let titleStr = extractString(value(Self.idxTitle))
            let descStr = extractString(value(Self.idxDescription))
            var alertMsg: String? = descStr
            var alertBtns: [String] = []
            var alertBudget = 40
            collectAlertTextAndButtons(element, depth: 0, budget: &alertBudget, texts: &alertMsg, buttons: &alertBtns)
            detectedAppAlert = MacOSAlertInfo(
                source: roleStr == kAXSheetRole as String ? "app_sheet" : "app_dialog",
                ownerName: process.flatMap { NSRunningApplication(processIdentifier: $0.processIdentifier)?.localizedName },
                ownerBundleId: process.flatMap { NSRunningApplication(processIdentifier: $0.processIdentifier)?.bundleIdentifier },
                ownerPid: process.map { Int($0.processIdentifier) },
                title: titleStr,
                message: alertMsg,
                buttons: alertBtns
            )
        }

        let mark = string(Self.idxMarkChar)
        var childNodes: [JSONValue] = []
        // Prune children of zero-size closed menus to save Mach IPCs and node budget.
        if !isClosedMenu, !unresponsive, let elements = value(Self.idxChildren) as? [AXUIElement], !elements.isEmpty {
            if depth < configuration.maxDepth {
                for (index, child) in elements.enumerated() {
                    if budget <= 0 || unresponsive { break }
                    if CFEqual(child, element) { continue }
                    let renderedChild = node(
                        child,
                        path: "\(path)/\(index)",
                        depth: depth + 1,
                        budget: &budget,
                        clipRect: childClip
                    )
                    if !unresponsive {
                        childNodes.append(renderedChild)
                    }
                }
            } else {
                depthTruncated = true
            }
        }

        var dict: [String: JSONValue] = [
            "path": .string(path),
            "role": roleJSON,
            "subrole": subroleStr.map(JSONValue.string) ?? .null,
            "title": string(Self.idxTitle),
            "value": json(value(Self.idxValue)),
            "identifier": string(Self.idxIdentifier),
            "description": string(Self.idxDescription),
            "help": string(Self.idxHelp),
            "placeholder": string(Self.idxPlaceholder),
            "enabled": bool(Self.idxEnabled),
            "focused": bool(Self.idxFocused),
            "selected": bool(Self.idxSelected),
            "checked": mark == .null ? .null : .bool(mark != ""),
            "onScreen": .bool(onScreen),
            "frame": frame,
            "children": .array(childNodes),
        ]
        if roleStr == kAXWindowRole as String || roleStr == kAXSheetRole as String || roleStr == kAXPopoverRole as String || isModal {
            dict["modal"] = modalJSON
            dict["main"] = bool(Self.idxMain)
            dict["minimized"] = bool(Self.idxMinimized)
        }
        return .object(dict)
    }

    static func capString(_ s: String, maxChars: Int) -> String {
        guard s.count > maxChars else { return s }
        return String(s.prefix(maxChars)) + "…"
    }

    func extractString(_ value: AnyObject?) -> String? {
        switch value {
        case let string as String: return string
        case let string as NSAttributedString: return string.string
        default: return nil
        }
    }

    func json(_ value: AnyObject?) -> JSONValue {
        switch value {
        case let string as String:
            return .string(Self.capString(string, maxChars: Self.maxValueStringChars))
        case let string as NSAttributedString:
            return .string(Self.capString(string.string, maxChars: Self.maxValueStringChars))
        case let number as NSNumber:
            if CFGetTypeID(number) == CFBooleanGetTypeID() { return .bool(number.boolValue) }
            if CFNumberIsFloatType(number) {
                let double = number.doubleValue
                return double.isFinite ? .double(double) : .null
            }
            return .int(number.intValue)
        case let url as URL:
            return .string(Self.capString(url.absoluteString, maxChars: Self.maxValueStringChars))
        default:
            return .null
        }
    }

    // MARK: Actions

    private func resolveModifierFlags(_ modifiers: [String]) throws -> CGEventFlags {
        var flags: CGEventFlags = []
        for modifier in modifiers {
            guard let flag = Self.modifierFlags[modifier.lowercased()] else {
                canFastReusePreviousState = true
                throw MacAppDriverError("unknown modifier `\(modifier)`")
            }
            flags.insert(flag)
        }
        return flags
    }

    private func resolveTargetPoint(_ target: ActionTarget) throws -> CGPoint {
        switch target {
        case .point(let x, let y):
            return CGPoint(x: x, y: y)
        case .element(let query):
            let (element, center) = try findWithCenter(query)
            if let center {
                return center
            }
            // Attempt scrolling element into view once before failing.
            _ = AXUIElementPerformAction(element, "AXScrollToVisible" as CFString)
            if let updatedCenter = elementCenter(element) {
                return updatedCenter
            }
            throw MacAppDriverError("element matching \(query) has no visible on-screen frame")
        }
    }

    func perform(_ action: MacAppAction) throws {
        let prof = configuration.profile
        switch action {
        case .press(let query):
            if configuration.useCGEventClicks {
                if prof { currentPerformProfile.actionKind = "CGEventClick" }
                let (element, center) = try findWithCenter(query)
                if let center, isElementEnabled(element), isPointWithinAppWindows(center) {
                    try clickAt(center)
                } else {
                    if prof { currentPerformProfile.actionKind = "AXPress" }
                    try pressWithRetry(query: query, initialElement: element)
                }
            } else {
                if prof { currentPerformProfile.actionKind = "AXPress" }
                let element = try find(query)
                try pressWithRetry(query: query, initialElement: element)
            }
        case .click(let x, let y):
            if prof { currentPerformProfile.actionKind = "CGEventClick" }
            try clickAt(CGPoint(x: x, y: y))
        case .modifiedClick(let x, let y, let modifiers):
            if prof { currentPerformProfile.actionKind = "CGEventClick" }
            let flags = try resolveModifierFlags(modifiers)
            try clickAt(CGPoint(x: x, y: y), flags: flags)
        case .doubleClick(let target):
            if prof { currentPerformProfile.actionKind = "DoubleClick" }
            let point = try resolveTargetPoint(target)
            try clickAt(point, clickCount: 2)
        case .rightClick(let target):
            if prof { currentPerformProfile.actionKind = "RightClick" }
            let point = try resolveTargetPoint(target)
            try clickAt(point, button: .right)
        case .hover(let target):
            if prof { currentPerformProfile.actionKind = "Hover" }
            let point = try resolveTargetPoint(target)
            try hoverAt(point)
        case .scroll(let x, let y, let deltaX, let deltaY, let query):
            if prof { currentPerformProfile.actionKind = "Scroll" }
            let point: CGPoint
            if let x, let y {
                point = CGPoint(x: x, y: y)
            } else if let query {
                point = try resolveTargetPoint(.element(query))
            } else if let winCenter = primaryAppWindowCenter() {
                point = winCenter
            } else {
                throw MacAppDriverError("no visible app window to scroll")
            }
            try scrollAt(point, deltaX: deltaX, deltaY: deltaY)
        case .drag(let fromX, let fromY, let toX, let toY, let durationMs):
            if prof { currentPerformProfile.actionKind = "Drag" }
            try drag(
                from: CGPoint(x: fromX, y: fromY),
                to: CGPoint(x: toX, y: toY),
                durationMs: durationMs
            )
        case .setValue(let value, let query):
            if prof { currentPerformProfile.actionKind = "SetValue" }
            let element = try find(query)
            try setValue(value, on: element)
        case .showMenu(let query):
            if prof { currentPerformProfile.actionKind = "ShowMenu" }
            let element = try find(query)
            AXUIElementSetMessagingTimeout(element, 1.0)
            defer { AXUIElementSetMessagingTimeout(element, 0) }
            let t0 = DispatchTime.now().uptimeNanoseconds
            let err = AXUIElementPerformAction(element, kAXShowMenuAction as CFString)
            let elapsedNs = DispatchTime.now().uptimeNanoseconds &- t0
            if prof {
                currentPerformProfile.axPerformActionNs &+= elapsedNs
                currentPerformProfile.ipcCalls += 1
            }
            if err == .invalidUIElement || err == .actionUnsupported || err == .notImplemented {
                throw MacAppDriverError("AXShowMenu failed with AXError \(err.rawValue)")
            }
            actionAttempted = true
            try checkActionError(err, "AXShowMenu", elapsedNs: elapsedNs)
        case .openStatusItem(let index):
            if prof { currentPerformProfile.actionKind = "OpenStatusItem" }
            let items = app.map(statusItemElements) ?? []
            guard items.indices.contains(index) else {
                throw MacAppDriverError("the app has \(items.count) menu bar extras, not \(index + 1)")
            }
            try press(items[index])
        case .typeText(let text, let query):
            if prof {
                currentPerformProfile.actionKind = "TypeText"
                currentPerformProfile.textLen = text.count
            }
            // Resolve query BEFORE setting `actionAttempted = true` so missing targets report `notApplied`.
            let targetElement: AXUIElement? = try query.map { try find($0) }
            let tAct0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            activateIfNeeded()
            if prof { currentPerformProfile.activateNs &+= DispatchTime.now().uptimeNanoseconds &- tAct0 }
            if let element = targetElement {
                let tFoc0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                let focusErr = AXUIElementSetAttributeValue(element, kAXFocusedAttribute as CFString, kCFBooleanTrue)
                if prof {
                    currentPerformProfile.focusIpcNs &+= DispatchTime.now().uptimeNanoseconds &- tFoc0
                    currentPerformProfile.ipcCalls += 1
                }
                if focusErr != .success {
                    // Fallback 1: click element center (WebViews / SwiftUI fields that reject AXFocused).
                    if let center = elementCenter(element), isPointWithinAppWindows(center) {
                        try clickAt(center)
                    } else {
                        // Fallback 2: direct AXValue assignment if writable.
                        actionAttempted = true
                        let valErr = AXUIElementSetAttributeValue(element, kAXValueAttribute as CFString, text as CFString)
                        if valErr == .success { return }
                        throw MacAppDriverError("failed to focus element for TypeText (AXError \(focusErr.rawValue))")
                    }
                }
            }
            actionAttempted = true
            let tType0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            try type(text)
            if prof { currentPerformProfile.cgeventPostNs &+= DispatchTime.now().uptimeNanoseconds &- tType0 }
        case .key(let name, let modifiers):
            if prof { currentPerformProfile.actionKind = "Key" }
            guard let code = Self.keyCodes[name.lowercased()] else {
                canFastReusePreviousState = true
                throw MacAppDriverError("unknown key `\(name)`; known keys: \(Self.keyCodes.keys.sorted())")
            }
            let flags = try resolveModifierFlags(modifiers)
            let tAct0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            activateIfNeeded()
            if prof { currentPerformProfile.activateNs &+= DispatchTime.now().uptimeNanoseconds &- tAct0 }
            let tKey0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            try postKey(code, flags: flags)
            if prof { currentPerformProfile.cgeventPostNs &+= DispatchTime.now().uptimeNanoseconds &- tKey0 }
        case .escape:
            if prof { currentPerformProfile.actionKind = "Escape" }
            let tMenu0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let menu = openMenu()
            if prof { currentPerformProfile.openMenuWalkNs &+= DispatchTime.now().uptimeNanoseconds &- tMenu0 }
            if let menu {
                actionAttempted = true
                let t0 = DispatchTime.now().uptimeNanoseconds
                let err = AXUIElementPerformAction(menu, kAXCancelAction as CFString)
                let elapsedNs = DispatchTime.now().uptimeNanoseconds &- t0
                if prof {
                    currentPerformProfile.axPerformActionNs &+= elapsedNs
                    currentPerformProfile.ipcCalls += 1
                }
                try checkActionError(err, "AXCancel", elapsedNs: elapsedNs)
            } else {
                activateIfNeeded()
                let tKey0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                try postKey(Self.keyCodes["escape"]!, flags: [])
                if prof { currentPerformProfile.cgeventPostNs &+= DispatchTime.now().uptimeNanoseconds &- tKey0 }
            }
        case .activate:
            if prof { currentPerformProfile.actionKind = "Activate" }
            actionAttempted = true
            activateIfNeeded(force: true)
        case .raiseWindow(let query):
            if prof { currentPerformProfile.actionKind = "RaiseWindow" }
            let element = try find(query)
            let window = try resolveContainingWindow(of: element)
            actionAttempted = true
            let err = AXUIElementPerformAction(window, kAXRaiseAction as CFString)
            _ = AXUIElementSetAttributeValue(window, kAXMainAttribute as CFString, kCFBooleanTrue)
            activateIfNeeded()
            try checkActionError(err, "AXRaise", elapsedNs: 0)
        case .closeWindow(let query):
            if prof { currentPerformProfile.actionKind = "CloseWindow" }
            let element = try find(query)
            let window = try resolveContainingWindow(of: element)
            guard let close: AXUIElement = attribute(window, kAXCloseButtonAttribute) else {
                throw MacAppDriverError("the window has no close button")
            }
            try press(close)
        case .wait(let milliseconds):
            if prof { currentPerformProfile.actionKind = "Wait" }
            actionAttempted = true
            Thread.sleep(forTimeInterval: Double(milliseconds) / 1000)
        }
    }

    private func resolveContainingWindow(of element: AXUIElement) throws -> AXUIElement {
        var values: CFArray?
        let attrs: CFArray = [kAXRoleAttribute, kAXWindowAttribute] as [String] as CFArray
        let status = AXUIElementCopyMultipleAttributeValues(
            element, attrs, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
        if status == .success, let raw = values as? [AnyObject], raw.count == 2 {
            let role = extractString(raw[0])
            if role == kAXWindowRole as String { return element }
            if CFGetTypeID(raw[1]) == AXUIElementGetTypeID() {
                return (raw[1] as! AXUIElement)
            }
        }
        throw MacAppDriverError("the element isn't in a window")
    }

    private func pressWithRetry(query: ElementQuery, initialElement: AXUIElement) throws {
        do {
            try press(initialElement)
        } catch InternalActionError.staleCachedElement {
            // Re-resolve without element cache once if the cached AXUIElement died.
            elementsByPath.removeAll(keepingCapacity: true)
            let refreshed = try find(query)
            try press(refreshed)
        }
    }

    private func isElementEnabled(_ element: AXUIElement) -> Bool {
        let enabled: Bool? = attribute(element, kAXEnabledAttribute)
        return enabled ?? true
    }

    private func setValue(_ value: JSONValue, on element: AXUIElement) throws {
        let cfValue: CFTypeRef
        switch value {
        case .string(let s): cfValue = s as CFString
        case .int(let i): cfValue = NSNumber(value: i)
        case .double(let d): cfValue = NSNumber(value: d)
        case .bool(let b): cfValue = b ? kCFBooleanTrue : kCFBooleanFalse
        default:
            canFastReusePreviousState = true
            throw MacAppDriverError("unsupported value type for SetValue")
        }
        let err = AXUIElementSetAttributeValue(element, kAXValueAttribute as CFString, cfValue)
        if err == .invalidUIElement || err == .attributeUnsupported || err == .notImplemented {
            throw MacAppDriverError("AXSetValue failed with AXError \(err.rawValue)")
        }
        actionAttempted = true
        try checkActionError(err, "AXSetValue", elapsedNs: 0)
    }

    private static let centerAttributesCF: CFArray = [kAXPositionAttribute, kAXSizeAttribute] as [String] as CFArray

    func elementCenter(_ element: AXUIElement) -> CGPoint? {
        var values: CFArray?
        let status = AXUIElementCopyMultipleAttributeValues(
            element, Self.centerAttributesCF, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
        guard status == .success, let raw = values as? [AnyObject], raw.count == 2,
              let origin = point(raw[0]),
              let dims = size(raw[1]),
              dims.width > 0, dims.height > 0
        else { return nil }
        return CGPoint(x: origin.x + dims.width / 2, y: origin.y + dims.height / 2)
    }

    /// Returns visible on-screen `CGRect` bounds for all windows owned by the target PID.
    func appVisibleWindowRects() -> [CGRect] {
        guard let pid = process?.processIdentifier else { return [] }
        let windows = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID)
            as? [[String: Any]] ?? []
        var rects: [CGRect] = []
        for info in windows {
            guard (info[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value == pid,
                  let boundsDict = info[kCGWindowBounds as String] as? NSDictionary,
                  let rect = CGRect(dictionaryRepresentation: boundsDict),
                  rect.width > 1, rect.height > 1
            else { continue }
            rects.append(rect)
        }
        return rects
    }

    private func primaryAppWindowCenter() -> CGPoint? {
        let rects = appVisibleWindowRects()
        guard let rect = rects.first(where: { $0.width >= 40 && $0.height >= 40 }) ?? rects.first else {
            return nil
        }
        return CGPoint(x: rect.midX, y: rect.midY)
    }

    private func isPointWithinAppWindows(_ point: CGPoint) -> Bool {
        let rects = appVisibleWindowRects()
        return rects.contains { $0.contains(point) }
    }

    /// Ensures `(point)` lies inside one of the target app's visible windows and
    /// is not occluded by an unrelated application's window.
    private func validatePointerTarget(_ point: CGPoint) throws {
        guard let pid = process?.processIdentifier else {
            throw MacAppDriverError("the app is not running")
        }
        guard isPointWithinAppWindows(point) else {
            throw MacAppDriverError("point (\(Int(point.x)), \(Int(point.y))) is outside the app's visible windows")
        }
        activateIfNeeded()
        // Verify hit-test ownership so we never click into an occluding foreign app.
        var hitRef: AXUIElement?
        let err = AXUIElementCopyElementAtPosition(
            AXUIElementCreateSystemWide(), Float(point.x), Float(point.y), &hitRef)
        if err == .success, let hitRef {
            var hitPid: pid_t = 0
            AXUIElementGetPid(hitRef, &hitPid)
            if hitPid > 0 && hitPid != pid {
                // Allow macOS menu bar / out-of-process open/save panels bridged to the app.
                let hitBundle = NSRunningApplication(processIdentifier: hitPid)?.bundleIdentifier ?? ""
                let allowedForeign = hitBundle == "com.apple.systemuiserver"
                    || hitBundle == "com.apple.controlcenter"
                    || hitBundle.hasPrefix("com.apple.appkit.xpc.")
                if !allowedForeign {
                    throw MacAppDriverError(
                        "point (\(Int(point.x)), \(Int(point.y))) is occluded by pid \(hitPid) (\(hitBundle))")
                }
            }
        }
    }

    func clickAt(
        _ point: CGPoint,
        button: CGMouseButton = .left,
        clickCount: Int64 = 1,
        flags: CGEventFlags = []
    ) throws {
        let prof = configuration.profile
        let tAct0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        try validatePointerTarget(point)
        if prof { currentPerformProfile.activateNs &+= DispatchTime.now().uptimeNanoseconds &- tAct0 }

        let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let source = privateEventSource
        let downType: CGEventType = (button == .right) ? .rightMouseDown : .leftMouseDown
        let upType: CGEventType = (button == .right) ? .rightMouseUp : .leftMouseUp
        guard let move = CGEvent(mouseEventSource: source, mouseType: .mouseMoved, mouseCursorPosition: point, mouseButton: button) else {
            throw MacAppDriverError("can't create mouse move CGEvent")
        }
        move.flags = flags
        actionAttempted = true
        move.post(tap: .cghidEventTap)
        Thread.sleep(forTimeInterval: 0.005)
        for count in 1...max(1, clickCount) {
            guard let down = CGEvent(mouseEventSource: source, mouseType: downType, mouseCursorPosition: point, mouseButton: button),
                  let up = CGEvent(mouseEventSource: source, mouseType: upType, mouseCursorPosition: point, mouseButton: button)
            else {
                throw MacAppDriverError("can't create mouse click CGEvent")
            }
            down.flags = flags
            up.flags = flags
            down.setIntegerValueField(.mouseEventClickState, value: count)
            up.setIntegerValueField(.mouseEventClickState, value: count)
            down.post(tap: .cghidEventTap)
            Thread.sleep(forTimeInterval: 0.030)
            up.post(tap: .cghidEventTap)
            if count < clickCount {
                Thread.sleep(forTimeInterval: 0.025)
            }
        }
        if prof { currentPerformProfile.cgeventPostNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0 }
    }

    private func hoverAt(_ point: CGPoint) throws {
        try validatePointerTarget(point)
        guard let move = CGEvent(mouseEventSource: privateEventSource, mouseType: .mouseMoved, mouseCursorPosition: point, mouseButton: .left) else {
            throw MacAppDriverError("can't create mouse hover CGEvent")
        }
        move.flags = []
        actionAttempted = true
        move.post(tap: .cghidEventTap)
        Thread.sleep(forTimeInterval: 0.010)
    }

    private func scrollAt(_ point: CGPoint, deltaX: Int, deltaY: Int) throws {
        try validatePointerTarget(point)
        let source = privateEventSource
        if let move = CGEvent(mouseEventSource: source, mouseType: .mouseMoved, mouseCursorPosition: point, mouseButton: .left) {
            move.flags = []
            move.post(tap: .cghidEventTap)
            Thread.sleep(forTimeInterval: 0.005)
        }
        guard let scroll = CGEvent(
            scrollWheelEvent2Source: source,
            units: .pixel,
            wheelCount: 2,
            wheel1: Int32(clamping: deltaY),
            wheel2: Int32(clamping: deltaX),
            wheel3: 0
        ) else {
            throw MacAppDriverError("can't create scroll CGEvent")
        }
        scroll.flags = []
        actionAttempted = true
        scroll.post(tap: .cghidEventTap)
    }

    private func drag(from: CGPoint, to: CGPoint, durationMs: Int) throws {
        try validatePointerTarget(from)
        let source = privateEventSource
        guard let move = CGEvent(mouseEventSource: source, mouseType: .mouseMoved, mouseCursorPosition: from, mouseButton: .left),
              let down = CGEvent(mouseEventSource: source, mouseType: .leftMouseDown, mouseCursorPosition: from, mouseButton: .left),
              let up = CGEvent(mouseEventSource: source, mouseType: .leftMouseUp, mouseCursorPosition: to, mouseButton: .left)
        else {
            throw MacAppDriverError("can't create drag CGEvent")
        }
        move.flags = []
        down.flags = []
        up.flags = []
        actionAttempted = true
        move.post(tap: .cghidEventTap)
        Thread.sleep(forTimeInterval: 0.005)
        down.post(tap: .cghidEventTap)
        let steps = max(4, min(30, durationMs / 16))
        let stepSleep = Double(durationMs) / 1000.0 / Double(steps)
        for i in 1...steps {
            let t = Double(i) / Double(steps)
            let p = CGPoint(x: from.x + (to.x - from.x) * t, y: from.y + (to.y - from.y) * t)
            if let dragged = CGEvent(mouseEventSource: source, mouseType: .leftMouseDragged, mouseCursorPosition: p, mouseButton: .left) {
                dragged.flags = []
                dragged.post(tap: .cghidEventTap)
            }
            Thread.sleep(forTimeInterval: stepSleep)
        }
        up.post(tap: .cghidEventTap)
    }

    private func isAppFrontmost() -> Bool {
        guard let pid = process?.processIdentifier else { return false }
        if let app {
            var frontRef: CFTypeRef?
            if AXUIElementCopyAttributeValue(app, kAXFrontmostAttribute as CFString, &frontRef) == .success,
               let isFront = frontRef as? Bool
            {
                return isFront
            }
        }
        return queryForegroundApp(targetPID: pid)?.isTarget ?? false
    }

    private func activateIfNeeded(force: Bool = false) {
        guard process != nil else { return }
        if !force && isAppFrontmost() { return }
        activate()
        let deadline = Date().addingTimeInterval(0.20)
        while Date() < deadline {
            if isAppFrontmost() { return }
            Thread.sleep(forTimeInterval: 0.010)
        }
    }

    func press(_ element: AXUIElement) throws {
        let prof = configuration.profile
        // Temporarily bound AXPress to 1.0s (menus block AX reply) and always restore
        // element messaging timeout to 0 (inherit global) before returning.
        AXUIElementSetMessagingTimeout(element, 1.0)
        defer { AXUIElementSetMessagingTimeout(element, 0) }
        let tPerf0 = DispatchTime.now().uptimeNanoseconds
        let directErr = AXUIElementPerformAction(element, kAXPressAction as CFString)
        let directElapsedNs = DispatchTime.now().uptimeNanoseconds &- tPerf0
        if prof {
            currentPerformProfile.axPerformActionNs &+= directElapsedNs
            currentPerformProfile.ipcCalls += 1
        }
        switch directErr {
        case .success:
            actionAttempted = true
            recordHangIfNeeded(source: "press_slow", elapsedNs: directElapsedNs, timedOut: false)
            return
        case .cannotComplete:
            actionAttempted = true
            try checkActionError(directErr, kAXPressAction as String, elapsedNs: directElapsedNs)
            return
        case .invalidUIElement:
            throw InternalActionError.staleCachedElement
        case .actionUnsupported, .attributeUnsupported, .notImplemented:
            break
        default:
            actionAttempted = true
            try checkActionError(directErr, kAXPressAction as String, elapsedNs: directElapsedNs)
            return
        }

        var names: CFArray?
        let tNames0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let namesErr = AXUIElementCopyActionNames(element, &names)
        if prof {
            currentPerformProfile.axCopyActionNamesNs &+= DispatchTime.now().uptimeNanoseconds &- tNames0
            currentPerformProfile.ipcCalls += 1
        }
        if namesErr == .invalidUIElement {
            throw InternalActionError.staleCachedElement
        }
        let actions = (names as? [String]) ?? []
        if let action = [kAXPickAction, kAXConfirmAction, kAXRaiseAction, kAXIncrementAction]
            .map({ $0 as String }).first(where: actions.contains)
        {
            let tAlt0 = DispatchTime.now().uptimeNanoseconds
            actionAttempted = true
            let err = AXUIElementPerformAction(element, action as CFString)
            let altElapsedNs = DispatchTime.now().uptimeNanoseconds &- tAlt0
            if prof {
                currentPerformProfile.axPerformActionNs &+= altElapsedNs
                currentPerformProfile.ipcCalls += 1
            }
            try checkActionError(err, action, elapsedNs: altElapsedNs)
            return
        }

        // Sidebar / List / NSTableView / NSOutlineView `AXRow` fallback:
        // select the row directly so NavigationSplitView/List exploration works!
        let role: String? = attribute(element, kAXRoleAttribute)
        if role == kAXRowRole as String {
            let selErr = AXUIElementSetAttributeValue(element, kAXSelectedAttribute as CFString, kCFBooleanTrue)
            if selErr == .success {
                actionAttempted = true
                return
            }
        }

        // Safe bounds-checked CGEvent click fallback for elements without AXPress
        // (e.g., SwiftUI sidebar cells, custom views, clickable static text).
        if isElementEnabled(element) {
            if actions.contains("AXScrollToVisible") {
                _ = AXUIElementPerformAction(element, "AXScrollToVisible" as CFString)
            }
            if let center = elementCenter(element), isPointWithinAppWindows(center) {
                try clickAt(center)
                return
            }
        }

        throw MacAppDriverError("the element has no press action, only \(actions)")
    }

    private func checkActionError(_ error: AXError, _ what: String, elapsedNs: UInt64) throws {
        switch error {
        case .success:
            return
        case .cannotComplete:
            // Opening a menu legitimately blocks the app's AX reply until it closes.
            // Distinguish a live open menu from an app crash or real main-thread hang.
            if let process {
                if oracles?.waitForBriefExit(process: process, timeoutSeconds: 0.15) == true || !process.isRunning {
                    throw MacAppDriverError("\(what) failed: the app exited")
                }
            }
            if findLiveOpenMenu() != nil {
                return
            }
            recordHangIfNeeded(source: "\(what)_timeout", elapsedNs: elapsedNs, timedOut: true)
            return
        default:
            throw MacAppDriverError("\(what) failed with AXError \(error.rawValue)")
        }
    }

    /// The element `query` picks out of the current tree.
    func find(_ query: ElementQuery) throws -> AXUIElement {
        try findInternal(query, fetchCenter: false).0
    }

    /// Finds `query` and fetches its on-screen center in the same batched AX IPC.
    func findWithCenter(_ query: ElementQuery) throws -> (AXUIElement, CGPoint?) {
        try findInternal(query, fetchCenter: true)
    }

    private func findInternal(_ query: ElementQuery, fetchCenter: Bool) throws -> (AXUIElement, CGPoint?) {
        let prof = configuration.profile
        let tFind0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        if prof { currentPerformProfile.find.called = true }
        let attributes = [
            (kAXRoleAttribute as String, query.role),
            (kAXTitleAttribute as String, query.title),
            (kAXIdentifierAttribute as String, query.identifier),
        ].compactMap { name, expected in expected.map { (name, $0) } }
        var nameStrings = attributes.map { $0.0 }
        // Always fetch at least `kAXRoleAttribute` on cached path-only lookups to
        // verify the handle is still alive (detecting recreated SwiftUI elements).
        let verifyLivenessOnly = nameStrings.isEmpty && !fetchCenter
        if verifyLivenessOnly {
            nameStrings.append(kAXRoleAttribute as String)
        }
        if fetchCenter {
            nameStrings.append(kAXPositionAttribute as String)
            nameStrings.append(kAXSizeAttribute as String)
        }
        let names = nameStrings as CFArray
        let attrCount = attributes.count

        func matches(_ element: AXUIElement) -> (Bool, CGPoint?) {
            var values: CFArray?
            if prof { currentPerformProfile.find.ipcCalls += 1 }
            let t0 = DispatchTime.now().uptimeNanoseconds
            let error = AXUIElementCopyMultipleAttributeValues(
                element, names, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
            let elapsedNs = DispatchTime.now().uptimeNanoseconds &- t0
            if error == .cannotComplete {
                handleCannotComplete(source: "ax_find", elapsedNs: elapsedNs, isAppLevel: false)
                return (false, nil)
            }
            guard error == .success, let raw = values as? [AnyObject], raw.count == nameStrings.count else {
                return (false, nil)
            }
            for i in 0..<attrCount {
                if extractString(raw[i]) != attributes[i].1 {
                    return (false, nil)
                }
            }
            guard fetchCenter else { return (true, nil) }
            let posIdx = attrCount + (verifyLivenessOnly ? 1 : 0)
            let center: CGPoint?
            if let origin = point(raw[posIdx]),
               let dims = size(raw[posIdx + 1]),
               dims.width > 0, dims.height > 0
            {
                center = CGPoint(x: origin.x + dims.width / 2, y: origin.y + dims.height / 2)
            } else {
                center = nil
            }
            return (true, center)
        }

        // Fast path: reuse the live AXUIElement handle cached during the last `readState()`.
        if let path = query.path, let cached = elementsByPath[path] {
            let tCache0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let (matched, center) = matches(cached)
            if prof {
                currentPerformProfile.find.cacheVerifyNs &+= DispatchTime.now().uptimeNanoseconds &- tCache0
            }
            if matched {
                if prof {
                    currentPerformProfile.find.outcome = "cache_hit"
                    currentPerformProfile.find.totalNs &+= DispatchTime.now().uptimeNanoseconds &- tFind0
                }
                return (cached, center)
            }
        }
        let tFallback0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let rootList = roots()
        if prof { currentPerformProfile.find.ipcCalls += lastRootsProfile.ipcCalls }
        if unresponsive {
            throw MacAppDriverError("app became unresponsive while locating \(query)")
        }
        if let path = query.path {
            guard let (rootName, indices) = parseElementPath(path),
                let root = rootList.first(where: { $0.name == rootName })
            else {
                if prof {
                    let now = DispatchTime.now().uptimeNanoseconds
                    currentPerformProfile.find.outcome = "miss"
                    currentPerformProfile.find.fallbackNs &+= now &- tFallback0
                    currentPerformProfile.find.totalNs &+= now &- tFind0
                }
                throw MacAppDriverError("invalid path `\(path)`")
            }
            var element: AXUIElement? = root.elements.indices.contains(indices[0]) ? root.elements[indices[0]] : nil
            for index in indices.dropFirst() {
                guard !unresponsive, let parent = element else { break }
                if prof { currentPerformProfile.find.ipcCalls += 1 }
                let kids = children(parent)
                element = kids.indices.contains(index) ? kids[index] : nil
            }
            if !unresponsive, let element {
                let (matched, center) = matches(element)
                if matched {
                    if prof {
                        let now = DispatchTime.now().uptimeNanoseconds
                        currentPerformProfile.find.outcome = "path_walk"
                        currentPerformProfile.find.fallbackNs &+= now &- tFallback0
                        currentPerformProfile.find.totalNs &+= now &- tFind0
                    }
                    return (element, center)
                }
            }
            guard query.hasAttributes else {
                if prof {
                    let now = DispatchTime.now().uptimeNanoseconds
                    currentPerformProfile.find.outcome = "miss"
                    currentPerformProfile.find.fallbackNs &+= now &- tFallback0
                    currentPerformProfile.find.totalNs &+= now &- tFind0
                }
                throw MacAppDriverError("no element at `\(path)`")
            }
        }

        // Batched full-tree fallback: fetch query attrs + center + kAXChildrenAttribute in 1 IPC/node.
        var searchAttrStrings = attributes.map { $0.0 }
        if fetchCenter {
            searchAttrStrings.append(kAXPositionAttribute as String)
            searchAttrStrings.append(kAXSizeAttribute as String)
        }
        let childrenIdx = searchAttrStrings.count
        searchAttrStrings.append(kAXChildrenAttribute as String)
        let searchNames = searchAttrStrings as CFArray

        var budget = configuration.maxNodes
        func search(_ element: AXUIElement, depth: Int) -> (AXUIElement, CGPoint?)? {
            guard budget > 0 && !unresponsive else { return nil }
            budget -= 1
            var values: CFArray?
            if prof { currentPerformProfile.find.ipcCalls += 1 }
            let t0 = DispatchTime.now().uptimeNanoseconds
            let error = AXUIElementCopyMultipleAttributeValues(
                element, searchNames, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
            let elapsedNs = DispatchTime.now().uptimeNanoseconds &- t0
            if error == .cannotComplete {
                handleCannotComplete(source: "ax_find_walk", elapsedNs: elapsedNs, isAppLevel: false)
                return nil
            }
            guard error == .success, let raw = values as? [AnyObject], raw.count == searchAttrStrings.count else {
                return nil
            }
            var isMatch = true
            for i in 0..<attrCount {
                if extractString(raw[i]) != attributes[i].1 {
                    isMatch = false
                    break
                }
            }
            if isMatch {
                let center: CGPoint?
                if fetchCenter,
                   let origin = point(raw[attrCount]),
                   let dims = size(raw[attrCount + 1]),
                   dims.width > 0, dims.height > 0
                {
                    center = CGPoint(x: origin.x + dims.width / 2, y: origin.y + dims.height / 2)
                } else {
                    center = nil
                }
                return (element, center)
            }
            guard depth < configuration.maxDepth, !unresponsive else { return nil }
            if let kids = raw[childrenIdx] as? [AXUIElement] {
                for child in kids where budget > 0 && !unresponsive {
                    if CFEqual(child, element) { continue }
                    if let found = search(child, depth: depth + 1) { return found }
                }
            }
            return nil
        }

        for root in rootList where budget > 0 && !unresponsive {
            for element in root.elements where budget > 0 && !unresponsive {
                if let found = search(element, depth: 0) {
                    if prof {
                        let now = DispatchTime.now().uptimeNanoseconds
                        currentPerformProfile.find.outcome = "full_walk"
                        currentPerformProfile.find.fallbackNs &+= now &- tFallback0
                        currentPerformProfile.find.totalNs &+= now &- tFind0
                    }
                    return found
                }
            }
        }
        if prof {
            let now = DispatchTime.now().uptimeNanoseconds
            currentPerformProfile.find.outcome = "miss"
            currentPerformProfile.find.fallbackNs &+= now &- tFallback0
            currentPerformProfile.find.totalNs &+= now &- tFind0
        }
        throw MacAppDriverError("no element matches \(query)")
    }

    /// Quick bounded check for an open `AXMenu` (size.width > 0) across top-level
    /// roots and status items, honoring `unresponsive` and `budget`.
    private func findLiveOpenMenu(maxNodes: Int = 200) -> AXUIElement? {
        if let cachedMenu = lastOpenMenuElement {
            let sizeObj: AnyObject? = attribute(cachedMenu, kAXSizeAttribute)
            if let dims = sizeObj.flatMap(self.size), dims.width > 0 {
                return cachedMenu
            }
        }
        var budget = maxNodes
        let menuAttrs: CFArray = [kAXRoleAttribute, kAXSizeAttribute, kAXChildrenAttribute] as [String] as CFArray
        func search(_ element: AXUIElement, depth: Int) -> AXUIElement? {
            guard budget > 0 && !unresponsive else { return nil }
            budget -= 1
            var values: CFArray?
            let err = AXUIElementCopyMultipleAttributeValues(
                element, menuAttrs, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
            guard err == .success, let raw = values as? [AnyObject], raw.count == 3 else { return nil }
            let role = extractString(raw[0])
            if role == kAXMenuRole as String {
                if let dims = self.size(raw[1]), dims.width > 0 { return element }
                return nil // Don't recurse into closed menus.
            }
            guard depth < 6 else { return nil }
            if let kids = raw[2] as? [AXUIElement] {
                for child in kids where budget > 0 && !unresponsive {
                    if CFEqual(child, element) { continue }
                    if let found = search(child, depth: depth + 1) { return found }
                }
            }
            return nil
        }
        for root in roots() where budget > 0 && !unresponsive {
            for element in root.elements where budget > 0 && !unresponsive {
                if let found = search(element, depth: 0) { return found }
            }
        }
        return nil
    }

    /// The first open menu, if any. Closed menus of menu bar items are in
    /// the tree too, with a zero size.
    func openMenu() -> AXUIElement? {
        if let cachedMenu = lastOpenMenuElement {
            let sizeObj: AnyObject? = attribute(cachedMenu, kAXSizeAttribute)
            if let dims = sizeObj.flatMap(self.size), dims.width > 0 {
                return cachedMenu
            }
        }
        // Only trust `lastOpenMenuElement == nil` if the prior state was complete and quiet.
        if lastSettledState != nil && !depthTruncated && !unresponsive && !lastStateHasOverlay {
            // Still check status items quickly if any exist.
            if let app, statusItemElements(app).isEmpty {
                return nil
            }
        }
        return findLiveOpenMenu(maxNodes: configuration.maxNodes)
    }

    func activate() {
        guard let process else { return }
        if let app {
            _ = AXUIElementSetAttributeValue(app, kAXFrontmostAttribute as CFString, kCFBooleanTrue)
        }
        NSRunningApplication(processIdentifier: process.processIdentifier)?.activate()
    }

    func type(_ text: String) throws {
        guard let pid = process?.processIdentifier else { return }
        let useSessionTap = isAppFrontmost()
        let source = privateEventSource
        for character in text {
            if character == "\n" || character == "\r" || character == "\r\n" {
                try postKey(Self.keyCodes["return"]!, flags: [])
                Thread.sleep(forTimeInterval: 0.005)
                continue
            }
            if character == "\t" {
                try postKey(Self.keyCodes["tab"]!, flags: [])
                Thread.sleep(forTimeInterval: 0.005)
                continue
            }
            let allUnits = Array(String(character).utf16)
            // Chunk to <=16 UTF-16 code units (CGEvent unicode buffer limit is 20).
            var start = 0
            while start < allUnits.count {
                let end = min(start + 16, allUnits.count)
                let chunk = Array(allUnits[start..<end])
                for keyDown in [true, false] {
                    guard let event = CGEvent(keyboardEventSource: source, virtualKey: 0, keyDown: keyDown) else {
                        throw MacAppDriverError("can't create a keyboard event")
                    }
                    event.flags = []
                    event.keyboardSetUnicodeString(stringLength: chunk.count, unicodeString: chunk)
                    actionAttempted = true
                    if useSessionTap {
                        event.post(tap: .cgSessionEventTap)
                    } else {
                        event.postToPid(pid)
                    }
                }
                start = end
                Thread.sleep(forTimeInterval: 0.002)
            }
        }
    }

    func postKey(_ code: CGKeyCode, flags: CGEventFlags) throws {
        guard let pid = process?.processIdentifier else { return }
        let useSessionTap = isAppFrontmost()
        let source = privateEventSource
        guard let down = CGEvent(keyboardEventSource: source, virtualKey: code, keyDown: true),
              let up = CGEvent(keyboardEventSource: source, virtualKey: code, keyDown: false)
        else {
            throw MacAppDriverError("can't create a keyboard event")
        }
        down.flags = flags
        up.flags = flags
        actionAttempted = true
        if useSessionTap {
            down.post(tap: .cgSessionEventTap)
            Thread.sleep(forTimeInterval: 0.010)
            up.post(tap: .cgSessionEventTap)
        } else {
            down.postToPid(pid)
            Thread.sleep(forTimeInterval: 0.010)
            up.postToPid(pid)
        }
    }

    /// Full US-ANSI key code map covering letters, digits, function keys,
    /// punctuation, and navigation keys.
    public static let keyCodes: [String: CGKeyCode] = [
        // Letters
        "a": 0x00, "s": 0x01, "d": 0x02, "f": 0x03, "h": 0x04, "g": 0x05, "z": 0x06, "x": 0x07,
        "c": 0x08, "v": 0x09, "b": 0x0B, "q": 0x0C, "w": 0x0D, "e": 0x0E, "r": 0x0F, "y": 0x10,
        "t": 0x11, "o": 0x1F, "u": 0x20, "i": 0x22, "p": 0x23, "l": 0x25, "j": 0x26, "k": 0x28,
        "n": 0x2D, "m": 0x2E,
        // Digits
        "1": 0x12, "2": 0x13, "3": 0x14, "4": 0x15, "6": 0x16, "5": 0x17, "9": 0x19, "7": 0x1A,
        "8": 0x1C, "0": 0x1D,
        // Punctuation
        "=": 0x18, "-": 0x1B, "]": 0x1E, "[": 0x21, "'": 0x27, ";": 0x29, "\\": 0x2A, ",": 0x2B,
        "/": 0x2C, ".": 0x2F, "`": 0x32,
        // Control & navigation
        "return": 0x24, "enter": 0x24, "tab": 0x30, "space": 0x31, "delete": 0x33, "backspace": 0x33,
        "escape": 0x35, "esc": 0x35, "forwarddelete": 0x75, "home": 0x73, "end": 0x77,
        "pageup": 0x74, "pagedown": 0x79, "left": 0x7B, "right": 0x7C, "down": 0x7D, "up": 0x7E,
        // Function keys
        "f1": 0x7A, "f2": 0x78, "f3": 0x63, "f4": 0x76, "f5": 0x60, "f6": 0x61,
        "f7": 0x62, "f8": 0x64, "f9": 0x65, "f10": 0x6D, "f11": 0x67, "f12": 0x6F,
    ]

    public static let modifierFlags: [String: CGEventFlags] = [
        "command": .maskCommand, "shift": .maskShift, "option": .maskAlternate, "control": .maskControl,
    ]

    // MARK: Screenshots

    private func activeScreenshotFormat() -> WindowScreencastFormat {
        configuration.screenshotFormat == .png ? .png : .jpeg
    }

    public func screenshotBlob() -> ScreenshotBlob? {
        guard configuration.screenshots else { return nil }
        switch configuration.screenshotFormat {
        case .jpeg:
            return captureWindow(format: .jpeg).map(ScreenshotBlob.jpeg)
        case .png:
            return captureWindow(format: .png).map(ScreenshotBlob.png)
        }
    }

    public func screenshotPNG() -> Data? {
        guard configuration.screenshots else { return nil }
        return captureWindow(format: .png)
    }

    private func hasScreenCaptureAccess() -> Bool {
        if screenCapturePermitted { return true }
        if CGPreflightScreenCaptureAccess() {
            screenCapturePermitted = true
            return true
        }
        return false
    }

    private func prefetchScreenshot(format: WindowScreencastFormat) {
        guard configuration.screenshots,
              #available(macOS 14.0, *),
              let process, process.isRunning,
              hasScreenCaptureAccess()
        else { return }
        let capturer = activeWindowScreencast()
        capturer.prefetch(for: process.processIdentifier, format: format)
    }

    private func invalidatePrefetchedScreenshot() {
        if #available(macOS 14.0, *), let capturer = screencastStorage as? WindowScreencast {
            capturer.invalidatePrefetch()
        }
    }

    @available(macOS 14.0, *)
    private func activeWindowScreencast() -> WindowScreencast {
        if let existing = screencastStorage as? WindowScreencast {
            return existing
        }
        let created = WindowScreencast(profile: configuration.profile)
        screencastStorage = created
        return created
    }

    private func recordVisualState(_ state: JSONValue) {
        lastSettledState = state
        lastSettled = stateMetadata.settled
        canReuseCachedScreenshot = false
        cachedScreenshotData = nil
        cachedScreenshotFormat = nil
    }

    private func captureWindow(format: WindowScreencastFormat) -> Data? {
        let prof = configuration.profile
        let started = prof ? DispatchTime.now().uptimeNanoseconds : 0
        var usedPrefetch = false
        var usedCache = false
        var prefetchWaitNs: UInt64 = 0
        var syncCaptureNs: UInt64 = 0
        var capProfile = WindowScreencastCaptureProfile()
        defer {
            if prof {
                let wallNs = DispatchTime.now().uptimeNanoseconds &- started
                let overlapSavedNs: UInt64 = (usedPrefetch && capProfile.totalNs > prefetchWaitNs)
                    ? (capProfile.totalNs &- prefetchWaitNs) : 0
                log("profile phase=screenshot_detail step=\(stepCounter) format=\(format)"
                    + " ss_mode=\(capProfile.mode)"
                    + " ss_wall_ns=\(wallNs) used_prefetch=\(usedPrefetch) used_cache=\(usedCache)"
                    + " prefetch_wait_ns=\(prefetchWaitNs) sync_capture_ns=\(syncCaptureNs)"
                    + " overlap_saved_ns=\(overlapSavedNs) cap_total_ns=\(capProfile.totalNs)"
                    + " cgwindowlist_ns=\(capProfile.cgWindowListNs) filter_hit=\(capProfile.filterHit)"
                    + " sc_shareable_ns=\(capProfile.scShareableNs) sc_capture_ns=\(capProfile.scCaptureNs)"
                    + " stream_wait_ns=\(capProfile.streamWaitNs)"
                    + " jpeg_encode_ns=\(capProfile.jpegEncodeNs) width=\(capProfile.width)"
                    + " height=\(capProfile.height) bytes=\(capProfile.bytes)")
            }
        }
        if canReuseCachedScreenshot,
           let cached = cachedScreenshotData,
           cachedScreenshotFormat == format
        {
            usedCache = true
            capProfile.mode = "not_applied_cache"
            capProfile.bytes = cached.count
            invalidatePrefetchedScreenshot()
            return cached
        }
        func omitted(_ reason: String) -> Data? {
            if screenshotDiagnostic != reason {
                log("screenshot omitted: \(reason)")
                screenshotDiagnostic = reason
            }
            return nil
        }
        guard #available(macOS 14.0, *) else {
            return omitted("window screenshots require macOS 14 or later")
        }
        guard let process, process.isRunning else {
            return omitted("target app is not running")
        }
        guard hasScreenCaptureAccess() else {
            return omitted("Screen Recording permission unavailable; allow this signed driver in System Settings > Privacy & Security > Screen Recording, then restart the driver")
        }
        let screencast = activeWindowScreencast()
        let expectDamageAfterSeq: UInt64? = (stepCounter > 0 && lastStepMutated) ? preActionFrameSeq : nil
        // Only bypass CGWindowList when a single non-minimized window with no
        // overlays (sheets/popovers/open menus) matches the active stream.
        let sameSingleWindow: Bool = {
            guard lastPrimaryWindowCount == 1,
                  !lastPrimaryWindowMinimized,
                  !lastStateHasOverlay,
                  let cur = lastPrimaryWindowElement,
                  let prev = streamPrimaryWindowElement,
                  CFEqual(cur, prev)
            else { return false }
            return true
        }()
        let result = screencast.capture(
            for: process.processIdentifier,
            format: format,
            expectDamageAfterSeq: expectDamageAfterSeq,
            samePrimaryWindow: sameSingleWindow,
            knownWindowSize: sameSingleWindow ? lastPrimaryWindowSize : nil,
            usedPrefetch: &usedPrefetch,
            prefetchWaitNs: &prefetchWaitNs,
            syncCaptureNs: &syncCaptureNs,
            captureProfile: &capProfile
        )
        switch result {
        case .success(let image):
            if screencast.isStreaming, lastPrimaryWindowCount == 1, !lastPrimaryWindowMinimized, !lastStateHasOverlay {
                streamPrimaryWindowElement = lastPrimaryWindowElement
            } else {
                streamPrimaryWindowElement = nil
            }
            screenshotDiagnostic = nil
            cachedScreenshotData = image
            cachedScreenshotFormat = format
            return image
        case .failure(let error):
            streamPrimaryWindowElement = nil
            return omitted("\(error)")
        }
    }

    // MARK: AX helpers

    func attribute<T>(_ element: AXUIElement, _ name: String) -> T? {
        var value: CFTypeRef?
        let t0 = DispatchTime.now().uptimeNanoseconds
        let error = AXUIElementCopyAttributeValue(element, name as CFString, &value)
        let elapsedNs = DispatchTime.now().uptimeNanoseconds &- t0
        if error == .cannotComplete {
            handleCannotComplete(source: "ax_attr_\(name)", elapsedNs: elapsedNs, isAppLevel: false)
        }
        guard error == .success else { return nil }
        return value as? T
    }

    func children(_ element: AXUIElement) -> [AXUIElement] {
        attribute(element, kAXChildrenAttribute) ?? []
    }

    func point(_ value: AnyObject) -> CGPoint? {
        guard CFGetTypeID(value) == AXValueGetTypeID() else { return nil }
        var point = CGPoint.zero
        return AXValueGetValue(value as! AXValue, .cgPoint, &point) ? point : nil
    }

    func size(_ value: AnyObject) -> CGSize? {
        guard CFGetTypeID(value) == AXValueGetTypeID() else { return nil }
        var size = CGSize.zero
        return AXValueGetValue(value as! AXValue, .cgSize, &size) ? size : nil
    }

    func log(_ message: String) {
        writeStderrPOSIX("[\(name)] \(message)\n")
    }

    func profile(_ phase: String, since started: UInt64, details: String = "") {
        guard configuration.profile else { return }
        let milliseconds = Double(DispatchTime.now().uptimeNanoseconds - started) / 1_000_000
        log("profile phase=\(phase) duration_ms=\(milliseconds) \(details)")
    }

    private func emitStepProfile(applyTotalNs: UInt64, initial: Bool) {
        let p = currentPerformProfile
        let s = currentSettleProfile
        let t1 = s.tree1
        let t2 = s.tree2
        let totalTreeIpcCalls = t1.roots.ipcCalls + t1.nodeAxIpcCalls
            + t2.roots.ipcCalls + t2.nodeAxIpcCalls + s.extraTreesIpcCalls
        let totalAxIpcCalls = p.find.ipcCalls + p.ipcCalls + totalTreeIpcCalls
        log("profile phase=macos_step step=\(stepCounter) initial=\(initial)"
            + " apply_total_ns=\(applyTotalNs)"
            + " parse_action_ns=\(p.parseActionNs) perform_total_ns=\(p.totalNs)"
            + " action_kind=\(p.actionKind) perform_failed=\(p.failed)"
            + " not_applied_fast=\(p.notAppliedFastPath) text_len=\(p.textLen)"
            + " find_called=\(p.find.called) find_outcome=\(p.find.outcome)"
            + " find_total_ns=\(p.find.totalNs) find_cache_verify_ns=\(p.find.cacheVerifyNs)"
            + " find_fallback_ns=\(p.find.fallbackNs) find_ipc_calls=\(p.find.ipcCalls)"
            + " ax_copy_actions_ns=\(p.axCopyActionNamesNs) ax_perform_ns=\(p.axPerformActionNs)"
            + " center_ipc_ns=\(p.elementCenterIpcNs) activate_ns=\(p.activateNs)"
            + " cgevent_post_ns=\(p.cgeventPostNs) focus_ipc_ns=\(p.focusIpcNs)"
            + " open_menu_walk_ns=\(p.openMenuWalkNs) perform_ipc_calls=\(p.ipcCalls)"
            + " settle_total_ns=\(s.totalNs) settle_reads=\(s.reads) settled=\(s.settled)"
            + " pre_quiet_ns=\(s.preQuietNs) pre_quiet_trig=\(s.preQuietTriggered)"
            + " tree1_ns=\(t1.totalNs) tree1_nodes=\(t1.nodes)"
            + " tree1_roots_ns=\(t1.roots.totalNs) tree1_roots_app_ns=\(t1.roots.appIpcNs)"
            + " tree1_roots_extras_ns=\(t1.roots.extrasIpcNs) tree1_roots_role_ns=\(t1.roots.childRoleIpcNs)"
            + " tree1_roots_ipc=\(t1.roots.ipcCalls)"
            + " tree1_ax_ipc_ns=\(t1.nodeAxIpcNs) tree1_ax_ipc_calls=\(t1.nodeAxIpcCalls)"
            + " tree1_swift_ns=\(t1.swiftBuildNs)"
            + " wait_ns=\(s.waitNs) wait_iters=\(s.waitIterations) wait_mutations=\(s.waitMutations)"
            + " post_quiet_ns=\(s.postQuietNs) post_quiet_cnt=\(s.postQuietCount)"
            + " prefetch_start_ns=\(s.prefetchStartNs)"
            + " tree2_ns=\(t2.totalNs) tree2_nodes=\(t2.nodes)"
            + " tree2_roots_ns=\(t2.roots.totalNs) tree2_roots_ipc=\(t2.roots.ipcCalls)"
            + " tree2_ax_ipc_ns=\(t2.nodeAxIpcNs) tree2_ax_ipc_calls=\(t2.nodeAxIpcCalls)"
            + " tree2_swift_ns=\(t2.swiftBuildNs)"
            + " extra_trees_ns=\(s.extraTreesNs) extra_trees_nodes=\(s.extraTreesNodes)"
            + " extra_trees_roots_ns=\(s.extraTreesRootsNs) extra_trees_ax_ipc_ns=\(s.extraTreesAxIpcNs)"
            + " extra_trees_swift_ns=\(s.extraTreesSwiftNs) extra_trees_ipc=\(s.extraTreesIpcCalls)"
            + " eq_ns=\(s.eqNs) eq_checks=\(s.eqChecks) wasted_prefetches=\(s.wastedPrefetches)"
            + " total_ax_ipc_calls=\(totalAxIpcCalls)")
    }
}

struct WindowScreencastCaptureProfile: Sendable {
    var mode: String = "none"
    var totalNs: UInt64 = 0
    var cgWindowListNs: UInt64 = 0
    var filterHit: Bool = false
    var scShareableNs: UInt64 = 0
    var scCaptureNs: UInt64 = 0
    var streamWaitNs: UInt64 = 0
    var jpegEncodeNs: UInt64 = 0
    var width: Int = 0
    var height: Int = 0
    var bytes: Int = 0
}

enum WindowScreencastFormat: String, Sendable {
    case png
    case jpeg
}

/// Persistent `SCStream` single-window screencast with automatic fallback to
/// cached-filter `SCScreenshotManager.captureImage`.
@available(macOS 14.0, *)
final class WindowScreencast: @unchecked Sendable {
    private final class PendingPrefetch: @unchecked Sendable {
        let generation: UInt64
        let format: WindowScreencastFormat
        let done = DispatchSemaphore(value: 0)
        private let lock = NSLock()
        private var _result: Result<Data, Error>?
        private var _profile = WindowScreencastCaptureProfile()

        init(generation: UInt64, format: WindowScreencastFormat) {
            self.generation = generation
            self.format = format
        }

        func complete(result: Result<Data, Error>, profile: WindowScreencastCaptureProfile) {
            lock.lock()
            _result = result
            _profile = profile
            lock.unlock()
            done.signal()
        }

        func readOutcome() -> (Result<Data, Error>?, WindowScreencastCaptureProfile) {
            lock.lock()
            defer { lock.unlock() }
            return (_result, _profile)
        }
    }

    private final class StreamOutputHandler: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
        weak var owner: WindowScreencast?
        let streamGeneration: UInt64

        init(owner: WindowScreencast, streamGeneration: UInt64) {
            self.owner = owner
            self.streamGeneration = streamGeneration
        }

        func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
            guard type == .screen else { return }
            guard let attachmentsArray = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]],
                  let attachments = attachmentsArray.first,
                  let statusRaw = attachments[.status] as? Int,
                  let status = SCFrameStatus(rawValue: statusRaw),
                  status == .complete,
                  let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer)
            else { return }
            owner?.recordStreamFrame(pixelBuffer, streamGeneration: streamGeneration)
        }

        func stream(_ stream: SCStream, didStopWithError error: Error) {
            owner?.handleStreamStopped(streamGeneration: streamGeneration)
        }
    }

    private let profileEnabled: Bool
    private let lock = NSLock()
    private let queue = DispatchQueue(label: "bombadil-macos.capture", qos: .userInitiated)
    private let streamQueue = DispatchQueue(label: "bombadil-macos.scstream", qos: .userInitiated)

    // Persistent SCStream state
    private var stream: SCStream?
    private var streamOutput: StreamOutputHandler?
    private var streamGeneration: UInt64 = 0
    private var streamWindowID: CGWindowID = 0
    private var streamWidth: Int = 0
    private var streamHeight: Int = 0
    private var streamActive: Bool = false
    private var streamStarting: Bool = false
    // Exponential backoff on stream failure instead of permanent blacklisting.
    private var streamFailedWindowID: CGWindowID = 0
    private var streamFailCount: Int = 0
    private var streamRetryAfterNs: UInt64 = 0
    private var latestPixelBuffer: CVPixelBuffer?
    private var latestFrameSeq: UInt64 = 0
    private var lastDamageNs: UInt64 = 0
    private var encodedFrameSeq: UInt64 = 0
    private var encodedFormat: WindowScreencastFormat?
    private var encodedBytes: Data?
    private var frameWaiter: DispatchSemaphore?

    // Cached-filter one-shot fallback state
    private var cachedWindowID: CGWindowID = 0
    private var cachedFilter: SCContentFilter?
    private var generation: UInt64 = 0
    private var pendingPrefetch: PendingPrefetch?

    init(profile: Bool = false) {
        self.profileEnabled = profile
    }

    deinit {
        stop()
    }

    var isStreaming: Bool {
        lock.lock()
        defer { lock.unlock() }
        return streamActive
    }

    var currentFrameSeq: UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return latestFrameSeq
    }

    private func isWindowBackedOffLocked(_ windowID: CGWindowID, nowNs: UInt64) -> Bool {
        guard streamFailedWindowID == windowID, streamFailCount > 0 else { return false }
        return nowNs < streamRetryAfterNs
    }

    private func recordStreamFailureLocked(for windowID: CGWindowID) {
        let nowNs = DispatchTime.now().uptimeNanoseconds
        if streamFailedWindowID == windowID {
            streamFailCount = min(streamFailCount + 1, 5)
        } else {
            streamFailedWindowID = windowID
            streamFailCount = 1
        }
        // Backoff: 1s, 2s, 4s, 8s, 16s
        let backoffSec = UInt64(1 << (streamFailCount - 1))
        streamRetryAfterNs = nowNs &+ backoffSec * 1_000_000_000
    }

    func stop() {
        lock.lock()
        generation &+= 1
        streamGeneration &+= 1
        pendingPrefetch = nil
        cachedWindowID = 0
        cachedFilter = nil
        let activeStream = stream
        stream = nil
        streamOutput = nil
        streamWindowID = 0
        streamWidth = 0
        streamHeight = 0
        streamActive = false
        streamStarting = false
        streamFailedWindowID = 0
        streamFailCount = 0
        streamRetryAfterNs = 0
        latestPixelBuffer = nil
        encodedFrameSeq = 0
        encodedFormat = nil
        encodedBytes = nil
        let waiter = frameWaiter
        frameWaiter = nil
        lock.unlock()
        waiter?.signal()
        activeStream?.stopCapture { _ in }
    }

    func invalidatePrefetch() {
        lock.lock()
        generation &+= 1
        pendingPrefetch = nil
        lock.unlock()
    }

    func startStreamAsync(for pid: pid_t) {
        queue.async { [weak self] in
            guard let self else { return }
            guard let target = Self.selectTargetWindow(for: pid) else { return }
            self.startOrSwitchStream(for: pid, target: target)
        }
    }

    private func recordStreamFrame(_ pixelBuffer: CVPixelBuffer, streamGeneration gen: UInt64) {
        let now = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        guard streamGeneration == gen else {
            lock.unlock()
            return
        }
        latestPixelBuffer = pixelBuffer
        latestFrameSeq &+= 1
        lastDamageNs = now
        streamActive = true
        if streamFailedWindowID == streamWindowID {
            streamFailedWindowID = 0
            streamFailCount = 0
            streamRetryAfterNs = 0
        }
        encodedFrameSeq = 0
        encodedBytes = nil
        let waiter = frameWaiter
        frameWaiter = nil
        lock.unlock()
        waiter?.signal()
    }

    private func handleStreamStopped(streamGeneration gen: UInt64) {
        lock.lock()
        guard streamGeneration == gen else {
            lock.unlock()
            return
        }
        stream = nil
        streamOutput = nil
        streamActive = false
        streamStarting = false
        streamWindowID = 0
        latestPixelBuffer = nil
        encodedFrameSeq = 0
        encodedBytes = nil
        let waiter = frameWaiter
        frameWaiter = nil
        lock.unlock()
        waiter?.signal()
    }

    private func makeStreamConfig(width: Int, height: Int) -> SCStreamConfiguration {
        let config = SCStreamConfiguration()
        config.width = width
        config.height = height
        config.showsCursor = false
        config.capturesAudio = false
        config.ignoreShadowsSingleWindow = true
        config.minimumFrameInterval = CMTime(value: 1, timescale: 60)
        config.queueDepth = 5
        config.pixelFormat = kCVPixelFormatType_32BGRA
        return config
    }

    private func startOrSwitchStream(for pid: pid_t, target: TargetWindow) {
        let nowNs = DispatchTime.now().uptimeNanoseconds
        lock.lock()
        if (streamWindowID == target.id && (stream != nil || streamStarting))
            || isWindowBackedOffLocked(target.id, nowNs: nowNs)
        {
            lock.unlock()
            return
        }
        streamStarting = true
        streamGeneration &+= 1
        let gen = streamGeneration
        let oldStream = stream
        stream = nil
        streamOutput = nil
        streamActive = false
        streamWindowID = target.id
        streamWidth = target.width
        streamHeight = target.height
        latestPixelBuffer = nil
        encodedFrameSeq = 0
        encodedBytes = nil
        let existingFilter = (cachedWindowID == target.id) ? cachedFilter : nil
        lock.unlock()

        oldStream?.stopCapture { _ in }

        let resolvedFilter: SCContentFilter
        let resolvedW: Int
        let resolvedH: Int
        let resolvedID: CGWindowID
        if let existingFilter {
            resolvedFilter = existingFilter
            resolvedID = target.id
            resolvedW = target.width
            resolvedH = target.height
        } else {
            switch Self.resolveFilter(for: pid, preferredWindowIDs: target.orderedIDs) {
            case .failure:
                lock.lock()
                if streamGeneration == gen {
                    streamStarting = false
                    streamWindowID = 0
                    recordStreamFailureLocked(for: target.id)
                }
                lock.unlock()
                return
            case .success(let (winID, filter, w, h)):
                lock.lock()
                cachedWindowID = winID
                cachedFilter = filter
                lock.unlock()
                resolvedID = winID
                resolvedFilter = filter
                resolvedW = w
                resolvedH = h
            }
        }

        let handler = StreamOutputHandler(owner: self, streamGeneration: gen)
        let config = makeStreamConfig(width: resolvedW, height: resolvedH)
        let newStream = SCStream(filter: resolvedFilter, configuration: config, delegate: handler)
        do {
            try newStream.addStreamOutput(handler, type: .screen, sampleHandlerQueue: streamQueue)
        } catch {
            lock.lock()
            if streamGeneration == gen {
                streamStarting = false
                streamWindowID = 0
                recordStreamFailureLocked(for: resolvedID)
            }
            lock.unlock()
            return
        }

        lock.lock()
        guard streamGeneration == gen else {
            lock.unlock()
            return
        }
        stream = newStream
        streamOutput = handler
        streamWindowID = resolvedID
        streamWidth = resolvedW
        streamHeight = resolvedH
        lock.unlock()

        newStream.startCapture { [weak self] error in
            guard let self else {
                // Owner deallocated before start completed: ensure stream doesn't leak.
                newStream.stopCapture { _ in }
                return
            }
            var shouldStopOrphan = false
            self.lock.lock()
            if self.streamGeneration == gen {
                self.streamStarting = false
                if error != nil {
                    self.stream = nil
                    self.streamOutput = nil
                    self.streamActive = false
                    self.streamWindowID = 0
                    self.recordStreamFailureLocked(for: resolvedID)
                }
            } else {
                // Superseded by stop() or another window switch while startCapture was in flight.
                shouldStopOrphan = (error == nil)
            }
            self.lock.unlock()
            if shouldStopOrphan {
                newStream.stopCapture { _ in }
            }
        }
    }

    private func waitForFrame(
        after minSeq: UInt64,
        expectedWidth: Int?,
        expectedHeight: Int?,
        timeout: TimeInterval
    ) -> Bool {
        let deadline = DispatchTime.now() + timeout
        while true {
            let sem = DispatchSemaphore(value: 0)
            lock.lock()
            if streamActive, latestFrameSeq > minSeq, let pb = latestPixelBuffer {
                let dimsOK = expectedWidth == nil || (
                    CVPixelBufferGetWidth(pb) == expectedWidth && CVPixelBufferGetHeight(pb) == expectedHeight
                )
                if dimsOK {
                    lock.unlock()
                    return true
                }
            }
            guard stream != nil || streamStarting else {
                lock.unlock()
                return false
            }
            frameWaiter = sem
            lock.unlock()
            if sem.wait(timeout: deadline) != .success {
                lock.lock()
                if frameWaiter === sem { frameWaiter = nil }
                let ready: Bool
                if streamActive, latestFrameSeq > minSeq, let pb = latestPixelBuffer {
                    ready = expectedWidth == nil || (
                        CVPixelBufferGetWidth(pb) == expectedWidth && CVPixelBufferGetHeight(pb) == expectedHeight
                    )
                } else {
                    ready = false
                }
                lock.unlock()
                return ready
            }
        }
    }

    func prefetch(for pid: pid_t, format: WindowScreencastFormat) {
        lock.lock()
        generation &+= 1
        let gen = generation
        let task = PendingPrefetch(generation: gen, format: format)
        pendingPrefetch = task
        lock.unlock()

        queue.async { [weak self] in
            guard let self else {
                task.done.signal()
                return
            }
            self.lock.lock()
            let stillCurrent = self.generation == gen
            self.lock.unlock()
            if stillCurrent {
                let (res, prof) = self.captureNow(for: pid, format: format)
                task.complete(result: res, profile: prof)
            } else {
                task.done.signal()
            }
        }
    }

    func capture(
        for pid: pid_t,
        format: WindowScreencastFormat,
        expectDamageAfterSeq: UInt64?,
        samePrimaryWindow: Bool,
        knownWindowSize: (width: Int, height: Int)?,
        usedPrefetch: inout Bool,
        prefetchWaitNs: inout UInt64,
        syncCaptureNs: inout UInt64,
        captureProfile: inout WindowScreencastCaptureProfile
    ) -> Result<Data, Error> {
        let prof = profileEnabled
        let tCapTotal0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let nowNs = DispatchTime.now().uptimeNanoseconds

        lock.lock()
        let active0 = streamActive
        let curWinID0 = streamWindowID
        let curW0 = streamWidth
        let curH0 = streamHeight
        let activeStream0 = stream
        let curSeq0 = latestFrameSeq
        lock.unlock()

        let cgWinNs: UInt64
        let targetID: CGWindowID?
        let targetWidth: Int
        let targetHeight: Int
        let targetForSwitch: TargetWindow?
        if active0 && samePrimaryWindow && curWinID0 != 0 {
            cgWinNs = 0
            targetID = curWinID0
            targetWidth = knownWindowSize?.width ?? curW0
            targetHeight = knownWindowSize?.height ?? curH0
            targetForSwitch = nil
        } else {
            let tWin0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let targetOpt = Self.selectTargetWindow(for: pid)
            cgWinNs = prof ? (DispatchTime.now().uptimeNanoseconds &- tWin0) : 0
            targetID = targetOpt?.id
            targetWidth = targetOpt?.width ?? 0
            targetHeight = targetOpt?.height ?? 0
            targetForSwitch = targetOpt
        }

        if let targetID {
            if active0 && curWinID0 == targetID {
                var resized = false
                if let activeStream0, (curW0 != targetWidth || curH0 != targetHeight), targetWidth > 0, targetHeight > 0 {
                    resized = true
                    let newConfig = makeStreamConfig(width: targetWidth, height: targetHeight)
                    lock.lock()
                    if streamWindowID == targetID {
                        streamWidth = targetWidth
                        streamHeight = targetHeight
                    }
                    lock.unlock()
                    activeStream0.updateConfiguration(newConfig) { _ in }
                }
                if let minSeq = expectDamageAfterSeq, curSeq0 <= minSeq {
                    let tWait0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    _ = waitForFrame(after: minSeq, expectedWidth: nil, expectedHeight: nil, timeout: 0.025)
                    if prof { captureProfile.streamWaitNs &+= DispatchTime.now().uptimeNanoseconds &- tWait0 }
                }

                lock.lock()
                let seq = latestFrameSeq
                let pb = latestPixelBuffer
                let cachedSeq = encodedFrameSeq
                let cachedFmt = encodedFormat
                let cachedData = encodedBytes
                lock.unlock()

                if let pb {
                    let pbW = CVPixelBufferGetWidth(pb)
                    let pbH = CVPixelBufferGetHeight(pb)
                    if cachedSeq == seq, cachedFmt == format, let cachedData {
                        usedPrefetch = false
                        if prof {
                            captureProfile.mode = "stream_cached"
                            captureProfile.cgWindowListNs = cgWinNs
                            captureProfile.filterHit = true
                            captureProfile.width = pbW
                            captureProfile.height = pbH
                            captureProfile.bytes = cachedData.count
                            captureProfile.totalNs = DispatchTime.now().uptimeNanoseconds &- tCapTotal0
                        }
                        return .success(cachedData)
                    }
                    let tEnc0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    if let encoded = Self.encode(pixelBuffer: pb, format: format) {
                        let encNs = prof ? (DispatchTime.now().uptimeNanoseconds &- tEnc0) : 0
                        lock.lock()
                        if latestFrameSeq == seq {
                            encodedFrameSeq = seq
                            encodedFormat = format
                            encodedBytes = encoded
                        }
                        lock.unlock()
                        usedPrefetch = false
                        if prof {
                            captureProfile.mode = resized ? "stream_resized" : "stream_new"
                            captureProfile.cgWindowListNs = cgWinNs
                            captureProfile.filterHit = true
                            captureProfile.jpegEncodeNs = encNs
                            captureProfile.width = pbW
                            captureProfile.height = pbH
                            captureProfile.bytes = encoded.count
                            captureProfile.totalNs = DispatchTime.now().uptimeNanoseconds &- tCapTotal0
                        }
                        return .success(encoded)
                    }
                }
            } else if let targetForSwitch, curWinID0 != targetID {
                lock.lock()
                let backedOff = isWindowBackedOffLocked(targetID, nowNs: nowNs)
                lock.unlock()
                if !backedOff {
                    queue.async { [weak self] in
                        self?.startOrSwitchStream(for: pid, target: targetForSwitch)
                    }
                }
            }
        }

        // Fallback: cached-filter one-shot SCScreenshotManager (with speculative prefetch).
        lock.lock()
        let task = pendingPrefetch
        let currentGen = generation
        pendingPrefetch = nil
        lock.unlock()

        if let task, task.generation == currentGen, task.format == format {
            let tWait0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let waitRes = task.done.wait(timeout: .now() + 10)
            if prof { prefetchWaitNs = DispatchTime.now().uptimeNanoseconds &- tWait0 }
            if waitRes == .success {
                let (optResult, taskProf) = task.readOutcome()
                if let result = optResult, case .success = result {
                    usedPrefetch = true
                    captureProfile = taskProf
                    captureProfile.mode = "oneshot_prefetch"
                    return result
                }
            }
        }
        usedPrefetch = false
        let tSync0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let (res, prof0) = captureNow(for: pid, format: format)
        var profOut = prof0
        if prof { syncCaptureNs = DispatchTime.now().uptimeNanoseconds &- tSync0 }
        profOut.mode = "oneshot_sync"
        captureProfile = profOut
        return res
    }

    private func captureNow(for pid: pid_t, format: WindowScreencastFormat) -> (Result<Data, Error>, WindowScreencastCaptureProfile) {
        let prof = profileEnabled
        let tCapTotal0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        var cp = WindowScreencastCaptureProfile()

        let tWin0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let targetOpt = Self.selectTargetWindow(for: pid)
        if prof { cp.cgWindowListNs = DispatchTime.now().uptimeNanoseconds &- tWin0 }

        guard let target = targetOpt else {
            if prof { cp.totalNs = DispatchTime.now().uptimeNanoseconds &- tCapTotal0 }
            return (.failure(MacAppDriverError("target app has no capturable on-screen window")), cp)
        }

        let config = SCStreamConfiguration()
        config.width = target.width
        config.height = target.height
        config.showsCursor = false
        config.capturesAudio = false
        config.ignoreShadowsSingleWindow = true

        lock.lock()
        let existingFilter = (cachedWindowID == target.id) ? cachedFilter : nil
        lock.unlock()

        if let existingFilter {
            let result = Self.captureOneShot(filter: existingFilter, config: config, format: format, profile: prof, capProfile: &cp)
            if case .success = result {
                if prof {
                    cp.filterHit = true
                    cp.width = target.width
                    cp.height = target.height
                    cp.totalNs = DispatchTime.now().uptimeNanoseconds &- tCapTotal0
                }
                return (result, cp)
            }
            lock.lock()
            if cachedWindowID == target.id {
                cachedWindowID = 0
                cachedFilter = nil
            }
            lock.unlock()
        }

        let tShare0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let resolved = Self.resolveFilter(for: pid, preferredWindowIDs: target.orderedIDs)
        if prof { cp.scShareableNs &+= DispatchTime.now().uptimeNanoseconds &- tShare0 }

        switch resolved {
        case .failure(let error):
            if prof { cp.totalNs = DispatchTime.now().uptimeNanoseconds &- tCapTotal0 }
            return (.failure(error), cp)
        case .success(let (windowID, filter, resolvedWidth, resolvedHeight)):
            lock.lock()
            cachedWindowID = windowID
            cachedFilter = filter
            lock.unlock()
            config.width = resolvedWidth
            config.height = resolvedHeight
            let result = Self.captureOneShot(filter: filter, config: config, format: format, profile: prof, capProfile: &cp)
            if prof {
                cp.filterHit = false
                cp.width = resolvedWidth
                cp.height = resolvedHeight
                cp.totalNs = DispatchTime.now().uptimeNanoseconds &- tCapTotal0
            }
            return (result, cp)
        }
    }

    private struct TargetWindow: Sendable {
        let id: CGWindowID
        let width: Int
        let height: Int
        let orderedIDs: [CGWindowID]
    }

    private static func selectTargetWindow(for pid: pid_t) -> TargetWindow? {
        let windows = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID)
            as? [[String: Any]] ?? []
        var appWindows: [(id: CGWindowID, width: Int, height: Int, layer: Int)] = []
        for info in windows {
            guard (info[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value == pid,
                  let id = (info[kCGWindowNumber as String] as? NSNumber)?.uint32Value,
                  let boundsDict = info[kCGWindowBounds as String] as? NSDictionary,
                  let rect = CGRect(dictionaryRepresentation: boundsDict),
                  rect.width > 1 && rect.height > 1
            else { continue }
            let layer = (info[kCGWindowLayer as String] as? NSNumber)?.intValue ?? 0
            let rawW = max(2, Int(rect.width.rounded(.up)))
            let rawH = max(2, Int(rect.height.rounded(.up)))
            appWindows.append((id, rawW + (rawW & 1), rawH + (rawH & 1), layer))
        }
        guard !appWindows.isEmpty else { return nil }
        let nonStatus = appWindows.filter { $0.layer < 25 && $0.width >= 40 && $0.height >= 40 }
        let ranked = nonStatus.isEmpty ? appWindows : (nonStatus + appWindows.filter { !nonStatus.map(\.id).contains($0.id) })
        let primary = ranked[0]
        return TargetWindow(id: primary.id, width: primary.width, height: primary.height, orderedIDs: ranked.map(\.id))
    }

    private static func resolveFilter(
        for pid: pid_t,
        preferredWindowIDs: [CGWindowID]
    ) -> Result<(CGWindowID, SCContentFilter, Int, Int), Error> {
        let completed = DispatchSemaphore(value: 0)
        let box = LockedBox<Result<(CGWindowID, SCContentFilter, Int, Int), Error>?>(nil)
        SCShareableContent.getExcludingDesktopWindows(true, onScreenWindowsOnly: true) { content, error in
            guard let content else {
                box.set(.failure(error ?? MacAppDriverError("no shareable window content")))
                completed.signal()
                return
            }
            let window = preferredWindowIDs.lazy.compactMap { id in
                content.windows.first {
                    $0.windowID == id && $0.owningApplication?.processID == pid
                        && $0.frame.width > 1 && $0.frame.height > 1
                }
            }.first ?? content.windows.first {
                $0.owningApplication?.processID == pid && $0.frame.width > 40 && $0.frame.height > 40
            }
            guard let window else {
                box.set(.failure(MacAppDriverError("target app has no capturable on-screen window")))
                completed.signal()
                return
            }
            let filter = SCContentFilter(desktopIndependentWindow: window)
            let rawW = max(2, Int(window.frame.width.rounded(.up)))
            let rawH = max(2, Int(window.frame.height.rounded(.up)))
            box.set(.success((window.windowID, filter, rawW + (rawW & 1), rawH + (rawH & 1))))
            completed.signal()
        }
        guard completed.wait(timeout: .now() + 10) == .success, let resolved = box.get() else {
            return .failure(MacAppDriverError("window capture timed out after 10s"))
        }
        return resolved
    }

    private static let srgbColorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()

    private static func encode(pixelBuffer: CVPixelBuffer, format: WindowScreencastFormat) -> Data? {
        guard CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly) == kCVReturnSuccess else {
            return nil
        }
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }
        guard let baseAddress = CVPixelBufferGetBaseAddress(pixelBuffer) else { return nil }
        let width = CVPixelBufferGetWidth(pixelBuffer)
        let height = CVPixelBufferGetHeight(pixelBuffer)
        let bytesPerRow = CVPixelBufferGetBytesPerRow(pixelBuffer)
        guard width > 0, height > 0, bytesPerRow >= width * 4 else { return nil }
        let bitmapInfo = CGBitmapInfo(rawValue: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue)
        guard let provider = CGDataProvider(
            dataInfo: nil,
            data: baseAddress,
            size: bytesPerRow * height,
            releaseData: { _, _, _ in }
        ) else { return nil }
        guard let cgImage = CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: bytesPerRow,
            space: srgbColorSpace,
            bitmapInfo: bitmapInfo,
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        ) else { return nil }
        return withExtendedLifetime(cgImage) {
            encode(cgImage: cgImage, format: format)
        }
    }

    private static func encode(cgImage: CGImage, format: WindowScreencastFormat) -> Data? {
        let data = NSMutableData()
        let utType: CFString = (format == .jpeg ? UTType.jpeg : UTType.png).identifier as CFString
        guard let destination = CGImageDestinationCreateWithData(data, utType, 1, nil) else {
            return nil
        }
        let properties: CFDictionary? = format == .jpeg
            ? ([kCGImageDestinationLossyCompressionQuality: 0.5] as CFDictionary)
            : nil
        CGImageDestinationAddImage(destination, cgImage, properties)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }

    private struct OneShotOutcome {
        var result: Result<Data, Error>
        var capNs: UInt64
        var encNs: UInt64
        var outBytes: Int
    }

    private static func captureOneShot(
        filter: SCContentFilter,
        config: SCStreamConfiguration,
        format: WindowScreencastFormat,
        profile: Bool,
        capProfile: inout WindowScreencastCaptureProfile
    ) -> Result<Data, Error> {
        let completed = DispatchSemaphore(value: 0)
        let box = LockedBox<OneShotOutcome?>(nil)
        let tCap0 = profile ? DispatchTime.now().uptimeNanoseconds : 0
        SCScreenshotManager.captureImage(contentFilter: filter, configuration: config) { image, error in
            let capNs = profile ? (DispatchTime.now().uptimeNanoseconds &- tCap0) : 0
            if let image {
                let tEnc0 = profile ? DispatchTime.now().uptimeNanoseconds : 0
                let encoded = Self.encode(cgImage: image, format: format)
                let encNs = profile ? (DispatchTime.now().uptimeNanoseconds &- tEnc0) : 0
                if let encoded {
                    box.set(OneShotOutcome(result: .success(encoded), capNs: capNs, encNs: encNs, outBytes: encoded.count))
                } else {
                    box.set(OneShotOutcome(result: .failure(MacAppDriverError("window capture failed to encode image")), capNs: capNs, encNs: encNs, outBytes: 0))
                }
            } else {
                box.set(OneShotOutcome(result: .failure(error ?? MacAppDriverError("window capture produced no image")), capNs: capNs, encNs: 0, outBytes: 0))
            }
            completed.signal()
        }
        guard completed.wait(timeout: .now() + 10) == .success, let outcome = box.get() else {
            return .failure(MacAppDriverError("window capture timed out after 10s"))
        }
        if profile {
            capProfile.scCaptureNs &+= outcome.capNs
            capProfile.jpegEncodeNs &+= outcome.encNs
            capProfile.bytes = outcome.outBytes
        }
        return outcome.result
    }
}
#endif
