#if os(macOS)
import AppKit
import ApplicationServices
import BombadilDriver
import CoreMedia
import CoreVideo
import Foundation
import ImageIO
import ScreenCaptureKit
import UniformTypeIdentifiers

public struct MacAppDriverError: Error, CustomStringConvertible {
    public let description: String
    public init(_ description: String) { self.description = description }
}

/// How `MacAppDriver` launches and observes an app.
public struct MacAppConfiguration {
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
    /// equal and responsive. `settleTimeout == 0` takes one snapshot and
    /// reports `settled: false`. A timeout also reports `settled: false`.
    public var settleTimeout: TimeInterval = 3
    public var settleInterval: TimeInterval = 0.016
    /// Bounds on the size of the reported tree.
    public var maxNodes = 3000
    public var maxDepth = 40
    /// Report the app's main menu bar (`menuBar`) too.
    public var includeMainMenu = false
    /// Capture window screenshots via ScreenCaptureKit.
    public var screenshots = true
    /// Subscribe to AXObserver notifications to avoid redundant mid-animation
    /// tree reads while settling.
    public var useAXObserver = true
    /// Dispatch `Press` actions with valid on-screen frames as real CGEvent
    /// mouse clicks instead of `AXPress` (avoids synchronous AppKit button
    /// highlight animation stalls).
    public var useCGEventClicks = false
    /// Log phase timings to stderr without adding volatile values to the state.
    public var profile = false
    /// Announced to Bombadil; launching and settling can take a while.
    public var stallTimeoutMs = 90_000

    public init(executable: String, arguments: [String] = [], environment: [String: String] = [:]) {
        self.executable = executable
        self.arguments = arguments
        self.environment = environment
    }
}

/// A `BombadilDriver` for any macOS app, built on the Accessibility API.
///
/// It launches the app, and reports as its state the accessibility trees
/// of the app's menu bar extras (`statusItems`, with any open menu below
/// its item), its windows, popovers and other top-level elements
/// (`windows`), and optionally its main menu (`menuBar`):
///
/// ```json
/// {"running": true, "pid": 123, "exit": null, "responsive": true,
///  "actionError": null, "truncated": false,
///  "statusItems": [<node>], "windows": [<node>], "menuBar": []}
/// ```
///
/// where a node is
///
/// ```json
/// {"path": "windows/0/2", "role": "AXButton", "subrole": null,
///  "title": "OK", "value": null, "identifier": null, "description": null,
///  "enabled": true, "focused": false, "selected": null, "checked": null,
///  "frame": {"x": 0, "y": 0, "width": 80, "height": 24}, "children": []}
/// ```
///
/// `exit` has the app's exit `status` and whether a signal killed it
/// (`signaled`) once it stopped. `responsive` is false if the app didn't
/// answer a read within 3 seconds, and then the rest of the tree is
/// missing. Closed menus of menu bar extras are in the tree too, with a
/// zero size.
///
/// It performs `MacAppAction`s. Actions that fail (an element that is
/// gone, an AX error) don't end the run: the next state has
/// `actionError` set instead.
///
/// The process that calls the Accessibility API needs the Accessibility
/// permission, which macOS only grants to processes in the user's GUI
/// session, so run this driver from a terminal in the GUI session or as a
/// LaunchAgent (see `scripts/run-in-gui-session.sh`).
public final class MacAppDriver: BombadilDriver {
    public let name = "bombadil-macos"
    public var stallTimeoutMs: Int? { configuration.stallTimeoutMs }
    public var profilingEnabled: Bool { configuration.profile }
    public private(set) var stateMetadata = StateMetadata()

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

    var stepCounter: Int = 0
    var lastRootsProfile = RootsProfile()
    var currentTreeProfile = TreeProfile()
    var currentPerformProfile = PerformProfile()
    var currentSettleProfile = SettleProfile()

    let configuration: MacAppConfiguration
    var process: Process?
    var app: AXUIElement?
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
    /// Open menu element detected during the most recent `readState()` (avoids full AX walk on Escape).
    var lastOpenMenuElement: AXUIElement?
    /// Primary window element and even-rounded dimensions observed during the latest `readState()`.
    var lastPrimaryWindowElement: AXUIElement?
    var lastPrimaryWindowCount: Int = 0
    var lastPrimaryWindowSize: (width: Int, height: Int)?
    var streamPrimaryWindowElement: AXUIElement?
    /// Stream frame sequence captured immediately before `perform()`, for pixel-fresh screenshot waits.
    var preActionFrameSeq: UInt64 = 0
    /// Whether the most recent action produced AX mutations or tree changes.
    var lastStepMutated = false
    /// Type-erased `WindowScreencast` (macOS 14+) reused across states.
    var screencastStorage: AnyObject?
    /// Event-driven Accessibility observer for settling.
    var axObserver: AXMutationObserver?
    /// Cached live AX elements from the most recent `readState()`, keyed by path,
    /// avoiding redundant root+path IPC walks in `find(_:)`.
    var elementsByPath: [String: AXUIElement] = [:]

    /// The launched app's process ID, for signal handlers that need to
    /// stop it when the driver is killed.
    public private(set) static var launchedPID: pid_t = 0

    public init(_ configuration: MacAppConfiguration) {
        self.configuration = configuration
    }

    // MARK: Session

    public func start() throws -> JSONValue {
        stepCounter = 0
        stateMetadata = StateMetadata()
        actionError = nil
        lastOpenMenuElement = nil
        try Self.requireAccessibility()
        // Bound every read, so that a hung app can't stall the driver.
        AXUIElementSetMessagingTimeout(AXUIElementCreateSystemWide(), 3.0)

        let process = Process()
        process.executableURL = URL(fileURLWithPath: configuration.executable)
        process.arguments = configuration.arguments
        process.environment = ProcessInfo.processInfo.environment.merging(configuration.environment) { $1 }
        let appLog: FileHandle
        if let path = configuration.appLogPath {
            FileManager.default.createFile(atPath: path, contents: nil)
            guard let handle = FileHandle(forWritingAtPath: path) else {
                throw MacAppDriverError("can't write the app log \(path)")
            }
            appLog = handle
        } else {
            appLog = FileHandle.standardError
        }
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = appLog
        process.standardError = appLog
        try process.run()
        self.process = process
        Self.launchedPID = process.processIdentifier
        let app = AXUIElementCreateApplication(process.processIdentifier)
        self.app = app
        log("launched \(configuration.executable) as pid \(process.processIdentifier)")

        let deadline = Date().addingTimeInterval(configuration.launchTimeout)
        while true {
            guard process.isRunning else {
                throw MacAppDriverError(
                    "the app exited with status \(process.terminationStatus) while launching")
            }
            if !statusItemElements(app).isEmpty || !topLevelElements(app).isEmpty { break }
            guard Date() < deadline else {
                throw MacAppDriverError(
                    "the app showed no window or menu bar extra within \(Int(configuration.launchTimeout))s")
            }
            Thread.sleep(forTimeInterval: 0.2)
        }
        // Register AXObserver after the app has created its WindowServer / AX
        // connection; registering immediately after `process.run()` fails on launch.
        if configuration.useAXObserver {
            axObserver = AXMutationObserver(pid: process.processIdentifier)
            if axObserver != nil && configuration.profile {
                log("profile phase=ax_observer_init pid=\(process.processIdentifier)")
            }
        }
        // Start persistent SCStream in the background so it is already streaming
        // by the time the initial state finishes settling.
        if configuration.screenshots, #available(macOS 14.0, *), hasScreenCaptureAccess() {
            activeWindowScreencast().startStreamAsync(for: process.processIdentifier)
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
        if !actionAttempted,
           canFastReusePreviousState,
           let actionError,
           process?.isRunning == true,
           case .object(var previousFields)? = lastSettledState
        {
            previousFields["actionError"] = .string(actionError)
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
        if #available(macOS 14.0, *), let screencast = screencastStorage as? WindowScreencast {
            screencast.stop()
            screencastStorage = nil
        }
        screenCapturePermitted = false
        lastOpenMenuElement = nil
        lastPrimaryWindowElement = nil
        lastPrimaryWindowCount = 0
        lastPrimaryWindowSize = nil
        streamPrimaryWindowElement = nil
        lastSettledState = nil
        lastSettled = false
        canReuseCachedScreenshot = false
        cachedScreenshotData = nil
        cachedScreenshotFormat = nil
        guard let process, process.isRunning else { return }
        process.terminate()
        let deadline = Date().addingTimeInterval(3)
        while process.isRunning && Date() < deadline { Thread.sleep(forTimeInterval: 0.05) }
        if process.isRunning { kill(process.processIdentifier, SIGKILL) }
        process.waitUntilExit()
        log("stopped the app")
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

    // MARK: State

    struct Root {
        let name: String
        let elements: [AXUIElement]
    }

    private static let appRootAttributesCF: CFArray = [
        "AXExtrasMenuBar", kAXWindowsAttribute, kAXChildrenAttribute, kAXMenuBarAttribute,
    ] as [String] as CFArray

    func roots() -> [Root] {
        guard let app else { return [] }
        let prof = configuration.profile
        var rp = RootsProfile()
        let tRoots0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        var values: CFArray?
        let tApp0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let status = AXUIElementCopyMultipleAttributeValues(
            app, Self.appRootAttributesCF, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
        if prof {
            rp.appIpcNs = DispatchTime.now().uptimeNanoseconds &- tApp0
            rp.ipcCalls += 1
        }
        if status == .cannotComplete { unresponsive = true }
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
            guard let extras = valid(0), CFGetTypeID(extras) == AXUIElementGetTypeID() else { return [] }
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
        var topLevel: [AXUIElement] = []
        topLevel.reserveCapacity(windows.count + appChildren.count)
        for element in windows {
            if CFEqual(element, app) { continue }
            if topLevel.contains(where: { CFEqual($0, element) }) { continue }
            topLevel.append(element)
        }
        let extrasObj = valid(0)
        let menuBarObj = valid(3)
        for element in appChildren {
            if CFEqual(element, app) { continue }
            if let extrasObj, CFEqual(element, extrasObj) { continue }
            if let menuBarObj, CFEqual(element, menuBarObj) { continue }
            if topLevel.contains(where: { CFEqual($0, element) }) { continue }
            let t0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let role: String? = attribute(element, kAXRoleAttribute)
            if prof {
                rp.childRoleIpcNs &+= DispatchTime.now().uptimeNanoseconds &- t0
                rp.ipcCalls += 1
            }
            if role == kAXMenuBarRole as String || role == kAXApplicationRole as String { continue }
            topLevel.append(element)
        }
        var result = [
            Root(name: "statusItems", elements: extrasElements),
            Root(name: "windows", elements: topLevel),
        ]
        if configuration.includeMainMenu {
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

    func readState() -> JSONValue {
        let prof = configuration.profile
        let started = prof ? DispatchTime.now().uptimeNanoseconds : 0
        if prof {
            currentTreeProfile = TreeProfile()
            lastRootsProfile = RootsProfile()
        }
        var budget = configuration.maxNodes
        unresponsive = false
        lastOpenMenuElement = nil
        lastPrimaryWindowElement = nil
        lastPrimaryWindowCount = 0
        lastPrimaryWindowSize = nil
        elementsByPath.removeAll(keepingCapacity: true)
        var exit: JSONValue = .null
        if let process, !process.isRunning {
            exit = [
                "status": .int(Int(process.terminationStatus)),
                "signaled": .bool(process.terminationReason == .uncaughtSignal),
            ]
        }
        var state: [String: JSONValue] = [
            "running": .bool(process?.isRunning ?? false),
            "pid": .int(Int(process?.processIdentifier ?? 0)),
            "exit": exit,
            "actionError": actionError.map { .string($0) } ?? .null,
            "statusItems": [],
            "windows": [],
            "menuBar": [],
        ]
        if process?.isRunning ?? false {
            let rootList = roots()
            if prof { currentTreeProfile.roots = lastRootsProfile }
            for root in rootList where !unresponsive {
                if root.name == "windows" {
                    lastPrimaryWindowCount = root.elements.count
                    lastPrimaryWindowElement = root.elements.first
                }
                state[root.name] = .array(root.elements.enumerated().map { index, element in
                    node(element, path: "\(root.name)/\(index)", depth: 0, budget: &budget)
                })
            }
            if let windowsArr = state["windows"], case .array(let winNodes) = windowsArr,
               case .object(let firstWin)? = winNodes.first,
               case .object(let frameObj)? = firstWin["frame"],
               case .int(let w)? = frameObj["width"],
               case .int(let h)? = frameObj["height"],
               w >= 40, h >= 40
            {
                let evenW = max(2, w + (w & 1))
                let evenH = max(2, h + (h & 1))
                lastPrimaryWindowSize = (evenW, evenH)
            }
        }
        state["truncated"] = .bool(budget <= 0)
        state["responsive"] = .bool(!unresponsive)
        if prof {
            currentTreeProfile.totalNs = DispatchTime.now().uptimeNanoseconds &- started
            currentTreeProfile.nodes = configuration.maxNodes - budget
            currentTreeProfile.responsive = !unresponsive
        }
        return .object(state)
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
        guard configuration.settleTimeout > 0 else {
            reads = 1
            if !streaming {
                let tPre0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                prefetchScreenshot(format: .jpeg)
                if prof { sp.prefetchStartNs &+= DispatchTime.now().uptimeNanoseconds &- tPre0 }
            }
            let state = readState()
            if prof { sp.tree1 = currentTreeProfile }
            stateMetadata.settled = false
            recordVisualState(state)
            return state
        }

        // Event-driven single-read post-action settling when AXObserver is active
        // (matching bombadil-browser's quiescence model: wait for OS event / short
        // quiet gap, read tree once, and re-read only if AX mutated mid-walk).
        if !isInitial, let observer = axObserver {
            let baseMut = preActionMutationCount ?? observer.mutationCount
            let quietWindow = min(configuration.settleInterval, 0.008)
            if observer.mutationCount == baseMut {
                // Async action (e.g. CGEvent click / key) or no-op: wake immediately
                // on first AX mutation, bounded by `settleInterval`.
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
                    lastStepMutated = true
                    let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    _ = observer.waitForQuiet(window: quietWindow, deadline: deadline)
                    if prof {
                        sp.postQuietNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0
                        sp.postQuietCount += 1
                    }
                }
            } else {
                // Synchronous action (e.g. AXPress) already mutated during perform():
                // wait only any remaining fraction of a short quiet window since last mutation.
                lastStepMutated = true
                let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                _ = observer.waitForQuiet(window: min(quietWindow, 0.004), deadline: deadline)
                if prof {
                    sp.postQuietNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0
                    sp.postQuietCount += 1
                }
            }

            var previous: JSONValue? = nil
            var previousResponsive = false
            while true {
                if !streaming {
                    let tPre0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    prefetchScreenshot(format: .jpeg)
                    if prof { sp.prefetchStartNs &+= DispatchTime.now().uptimeNanoseconds &- tPre0 }
                }
                let mutBeforeRead = observer.mutationCount
                let current = readState()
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
                let mutatedDuringRead = observer.mutationCount != mutBeforeRead
                if mutatedDuringRead { lastStepMutated = true }
                if !unresponsive && !mutatedDuringRead {
                    stateMetadata.settled = true
                    recordVisualState(current)
                    return current
                }
                if let prev = previous, !unresponsive && previousResponsive {
                    let tEq0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    let isEqual = (current == prev)
                    if prof {
                        sp.eqNs &+= DispatchTime.now().uptimeNanoseconds &- tEq0
                        sp.eqChecks += 1
                    }
                    if isEqual {
                        stateMetadata.settled = true
                        recordVisualState(current)
                        return current
                    }
                }
                if !streaming {
                    if prof { sp.wastedPrefetches += 1 }
                    invalidatePrefetchedScreenshot()
                }
                previous = current
                previousResponsive = !unresponsive
                guard Date() < deadline else { break }
                let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                _ = observer.waitForQuiet(window: quietWindow, deadline: deadline)
                if prof {
                    sp.postQuietNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0
                    sp.postQuietCount += 1
                }
            }
            if !streaming { invalidatePrefetchedScreenshot() }
            stateMetadata.settled = false
            log("state didn't settle within \(configuration.settleTimeout)s")
            let fallback = previous ?? readState()
            recordVisualState(fallback)
            return fallback
        }

        // Initial state or `--no-ax-observer`: confirm two equal responsive trees.
        reads += 1
        var previous = readState()
        if prof { sp.tree1 = currentTreeProfile }
        var previousResponsive = !unresponsive
        while Date() < deadline {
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
                    _ = observer.waitForQuiet(window: min(configuration.settleInterval, 0.008), deadline: deadline)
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
            if !streaming {
                let tPre0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                prefetchScreenshot(format: .jpeg)
                if prof { sp.prefetchStartNs &+= DispatchTime.now().uptimeNanoseconds &- tPre0 }
            }
            let current = readState()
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
            let tEq0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let isEqual = (current == previous)
            if prof {
                sp.eqNs &+= DispatchTime.now().uptimeNanoseconds &- tEq0
                sp.eqChecks += 1
            }
            if isEqual && previousResponsive && !unresponsive {
                stateMetadata.settled = true
                recordVisualState(current)
                return current
            }
            if !streaming {
                if prof { sp.wastedPrefetches += 1 }
                invalidatePrefetchedScreenshot()
            }
            previous = current
            previousResponsive = !unresponsive
        }
        if !streaming { invalidatePrefetchedScreenshot() }
        stateMetadata.settled = false
        log("state didn't settle within \(configuration.settleTimeout)s")
        recordVisualState(previous)
        return previous
    }

    static let nodeAttributes = [
        kAXRoleAttribute, kAXSubroleAttribute, kAXTitleAttribute, kAXValueAttribute,
        kAXIdentifierAttribute, kAXDescriptionAttribute, kAXEnabledAttribute, kAXFocusedAttribute,
        kAXSelectedAttribute, kAXMenuItemMarkCharAttribute, kAXPositionAttribute, kAXSizeAttribute,
        kAXChildrenAttribute,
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

    func node(_ element: AXUIElement, path: String, depth: Int, budget: inout Int) -> JSONValue {
        budget -= 1
        elementsByPath[path] = element
        var values: CFArray?
        if !unresponsive {
            let prof = configuration.profile
            let t0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let status = AXUIElementCopyMultipleAttributeValues(
                element, Self.nodeAttributesCF, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
            if prof {
                currentTreeProfile.nodeAxIpcNs &+= DispatchTime.now().uptimeNanoseconds &- t0
                currentTreeProfile.nodeAxIpcCalls += 1
            }
            if status == .cannotComplete {
                unresponsive = true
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
            switch value(index) {
            case let string as String: return .string(string)
            case let string as NSAttributedString: return .string(string.string)
            default: return .null
            }
        }
        func bool(_ index: Int) -> JSONValue {
            (value(index) as? Bool).map { .bool($0) } ?? .null
        }

        let roleJSON = string(Self.idxRole)
        var frame: JSONValue = .null
        if let position = value(Self.idxPosition).flatMap(point),
            let size = value(Self.idxSize).flatMap(size)
        {
            if lastOpenMenuElement == nil, roleJSON == .string(kAXMenuRole as String), size.width > 0 {
                lastOpenMenuElement = element
            }
            frame = [
                "x": .int(Int(position.x.rounded())), "y": .int(Int(position.y.rounded())),
                "width": .int(Int(size.width.rounded())), "height": .int(Int(size.height.rounded())),
            ]
        }
        let mark = string(Self.idxMarkChar)
        var children: [JSONValue] = []
        if depth < configuration.maxDepth, let elements = value(Self.idxChildren) as? [AXUIElement] {
            for (index, child) in elements.enumerated() where budget > 0 {
                if CFEqual(child, element) { continue }
                children.append(node(child, path: "\(path)/\(index)", depth: depth + 1, budget: &budget))
            }
        }
        return [
            "path": .string(path),
            "role": roleJSON,
            "subrole": string(Self.idxSubrole),
            "title": string(Self.idxTitle),
            "value": json(value(Self.idxValue)),
            "identifier": string(Self.idxIdentifier),
            "description": string(Self.idxDescription),
            "enabled": bool(Self.idxEnabled),
            "focused": bool(Self.idxFocused),
            "selected": bool(Self.idxSelected),
            "checked": mark == .null ? .null : .bool(mark != ""),
            "frame": frame,
            "children": .array(children),
        ]
    }

    func json(_ value: AnyObject?) -> JSONValue {
        switch value {
        case let string as String: return .string(string)
        case let string as NSAttributedString: return .string(string.string)
        case let number as NSNumber:
            if CFGetTypeID(number) == CFBooleanGetTypeID() { return .bool(number.boolValue) }
            if CFNumberIsFloatType(number) {
                let double = number.doubleValue
                return double.isFinite ? .double(double) : .null
            }
            return .int(number.intValue)
        case let url as URL: return .string(url.absoluteString)
        default: return .null
        }
    }

    // MARK: Actions

    func perform(_ action: MacAppAction) throws {
        let prof = configuration.profile
        switch action {
        case .press(let query):
            if configuration.useCGEventClicks {
                if prof { currentPerformProfile.actionKind = "CGEventClick" }
                let (element, center) = try findWithCenter(query)
                if let center {
                    try clickAt(center)
                } else {
                    if prof { currentPerformProfile.actionKind = "AXPress" }
                    try press(element)
                }
            } else {
                if prof { currentPerformProfile.actionKind = "AXPress" }
                let element = try find(query)
                try press(element)
            }
        case .click(let x, let y):
            if prof { currentPerformProfile.actionKind = "CGEventClick" }
            try clickAt(CGPoint(x: x, y: y))
        case .showMenu(let query):
            if prof { currentPerformProfile.actionKind = "ShowMenu" }
            let element = try find(query)
            actionAttempted = true
            let t0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            let err = AXUIElementPerformAction(element, kAXShowMenuAction as CFString)
            if prof {
                currentPerformProfile.axPerformActionNs &+= DispatchTime.now().uptimeNanoseconds &- t0
                currentPerformProfile.ipcCalls += 1
            }
            try check(err, "AXShowMenu")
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
            actionAttempted = true
            let tAct0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            activateIfNeeded()
            if prof { currentPerformProfile.activateNs &+= DispatchTime.now().uptimeNanoseconds &- tAct0 }
            if let query {
                let element = try find(query)
                let tFoc0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                AXUIElementSetAttributeValue(element, kAXFocusedAttribute as CFString, kCFBooleanTrue)
                if prof {
                    currentPerformProfile.focusIpcNs &+= DispatchTime.now().uptimeNanoseconds &- tFoc0
                    currentPerformProfile.ipcCalls += 1
                }
            }
            let tType0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
            try type(text)
            if prof { currentPerformProfile.cgeventPostNs &+= DispatchTime.now().uptimeNanoseconds &- tType0 }
        case .key(let name, let modifiers):
            if prof { currentPerformProfile.actionKind = "Key" }
            guard let code = Self.keyCodes[name.lowercased()] else {
                canFastReusePreviousState = true
                throw MacAppDriverError("unknown key `\(name)`; known keys: \(Self.keyCodes.keys.sorted())")
            }
            var flags: CGEventFlags = []
            for modifier in modifiers {
                guard let flag = Self.modifierFlags[modifier.lowercased()] else {
                    canFastReusePreviousState = true
                    throw MacAppDriverError("unknown modifier `\(modifier)`")
                }
                flags.insert(flag)
            }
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
                let t0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                let err = AXUIElementPerformAction(menu, kAXCancelAction as CFString)
                if prof {
                    currentPerformProfile.axPerformActionNs &+= DispatchTime.now().uptimeNanoseconds &- t0
                    currentPerformProfile.ipcCalls += 1
                }
                try check(err, "AXCancel")
            } else {
                let tKey0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                try postKey(Self.keyCodes["escape"]!, flags: [])
                if prof { currentPerformProfile.cgeventPostNs &+= DispatchTime.now().uptimeNanoseconds &- tKey0 }
            }
        case .closeWindow(let query):
            if prof { currentPerformProfile.actionKind = "CloseWindow" }
            let element = try find(query)
            let role: String? = attribute(element, kAXRoleAttribute)
            let window = role == kAXWindowRole as String ? element : attribute(element, kAXWindowAttribute)
            guard let window else { throw MacAppDriverError("the element isn't in a window") }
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

    func clickAt(_ point: CGPoint) throws {
        let prof = configuration.profile
        let tAct0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        activateIfNeeded()
        if prof { currentPerformProfile.activateNs &+= DispatchTime.now().uptimeNanoseconds &- tAct0 }
        let tPost0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        guard let move = CGEvent(mouseEventSource: nil, mouseType: .mouseMoved, mouseCursorPosition: point, mouseButton: .left),
              let down = CGEvent(mouseEventSource: nil, mouseType: .leftMouseDown, mouseCursorPosition: point, mouseButton: .left),
              let up = CGEvent(mouseEventSource: nil, mouseType: .leftMouseUp, mouseCursorPosition: point, mouseButton: .left)
        else {
            throw MacAppDriverError("can't create mouse CGEvent")
        }
        actionAttempted = true
        move.post(tap: .cghidEventTap)
        down.post(tap: .cghidEventTap)
        Thread.sleep(forTimeInterval: 0.001)
        up.post(tap: .cghidEventTap)
        if prof { currentPerformProfile.cgeventPostNs &+= DispatchTime.now().uptimeNanoseconds &- tPost0 }
    }

    private func activateIfNeeded() {
        guard let pid = process?.processIdentifier else { return }
        if NSWorkspace.shared.frontmostApplication?.processIdentifier == pid { return }
        activate()
    }

    func press(_ element: AXUIElement) throws {
        let prof = configuration.profile
        // Pressing a status item blocks the app's reply until its menu
        // closes, so don't wait long; `check` takes the timeout as success.
        // Try `AXPress` directly to save an `AXUIElementCopyActionNames` IPC
        // on every press; fall back to querying actions only if unsupported.
        AXUIElementSetMessagingTimeout(element, 1.0)
        let tPerf0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        let directErr = AXUIElementPerformAction(element, kAXPressAction as CFString)
        if prof {
            currentPerformProfile.axPerformActionNs &+= DispatchTime.now().uptimeNanoseconds &- tPerf0
            currentPerformProfile.ipcCalls += 1
        }
        switch directErr {
        case .success, .cannotComplete:
            actionAttempted = true
            return
        case .actionUnsupported, .attributeUnsupported, .notImplemented:
            break
        default:
            actionAttempted = true
            try check(directErr, kAXPressAction as String)
            return
        }

        var names: CFArray?
        let tNames0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        AXUIElementCopyActionNames(element, &names)
        if prof {
            currentPerformProfile.axCopyActionNamesNs &+= DispatchTime.now().uptimeNanoseconds &- tNames0
            currentPerformProfile.ipcCalls += 1
        }
        let actions = (names as? [String]) ?? []
        guard let action = [kAXPickAction, kAXConfirmAction]
            .map({ $0 as String }).first(where: actions.contains)
        else {
            canFastReusePreviousState = true
            throw MacAppDriverError("the element has no press action, only \(actions)")
        }
        let tAlt0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
        actionAttempted = true
        let err = AXUIElementPerformAction(element, action as CFString)
        if prof {
            currentPerformProfile.axPerformActionNs &+= DispatchTime.now().uptimeNanoseconds &- tAlt0
            currentPerformProfile.ipcCalls += 1
        }
        try check(err, action)
    }

    func check(_ error: AXError, _ what: String) throws {
        switch error {
        // Opening a menu blocks the app until the menu closes, so the
        // action times out although it was performed.
        case .success, .cannotComplete: return
        default: throw MacAppDriverError("\(what) failed with AXError \(error.rawValue)")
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
        // Prepare the batched selector once, not for every visited node.
        let attributes = [
            (kAXRoleAttribute as String, query.role),
            (kAXTitleAttribute as String, query.title),
            (kAXIdentifierAttribute as String, query.identifier),
        ].compactMap { name, expected in expected.map { (name, $0) } }
        var nameStrings = attributes.map { $0.0 }
        if fetchCenter {
            nameStrings.append(kAXPositionAttribute as String)
            nameStrings.append(kAXSizeAttribute as String)
        }
        let names = nameStrings as CFArray
        let attrCount = attributes.count

        func matches(_ element: AXUIElement) -> (Bool, CGPoint?) {
            guard !nameStrings.isEmpty else { return (true, nil) }
            var values: CFArray?
            if prof { currentPerformProfile.find.ipcCalls += 1 }
            let error = AXUIElementCopyMultipleAttributeValues(
                element, names, AXCopyMultipleAttributeOptions(rawValue: 0), &values)
            if error == .cannotComplete { unresponsive = true }
            guard let raw = values as? [AnyObject], raw.count == nameStrings.count else {
                return (false, nil)
            }
            for i in 0..<attrCount {
                if (raw[i] as? String) != attributes[i].1 {
                    return (false, nil)
                }
            }
            guard fetchCenter else { return (error == .success || attrCount == 0, nil) }
            let center: CGPoint?
            if let origin = point(raw[attrCount]),
               let dims = size(raw[attrCount + 1]),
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
        let roots = roots()
        if prof { currentPerformProfile.find.ipcCalls += lastRootsProfile.ipcCalls }
        if let path = query.path {
            guard let (rootName, indices) = parseElementPath(path),
                let root = roots.first(where: { $0.name == rootName })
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
                guard let parent = element else { break }
                if prof { currentPerformProfile.find.ipcCalls += 1 }
                let children = children(parent)
                element = children.indices.contains(index) ? children[index] : nil
            }
            if let element {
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
        var budget = configuration.maxNodes
        func search(_ element: AXUIElement, depth: Int) -> (AXUIElement, CGPoint?)? {
            budget -= 1
            let (matched, center) = matches(element)
            if matched { return (element, center) }
            guard depth < configuration.maxDepth else { return nil }
            if prof { currentPerformProfile.find.ipcCalls += 1 }
            for child in children(element) where budget > 0 {
                if let found = search(child, depth: depth + 1) { return found }
            }
            return nil
        }
        for root in roots {
            for element in root.elements {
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

    /// The first open menu, if any. Closed menus of menu bar items are in
    /// the tree too, with a zero size.
    func openMenu() -> AXUIElement? {
        // Fast path: check menu element recorded during the last `readState()`.
        if lastSettledState != nil {
            guard let cachedMenu = lastOpenMenuElement else { return nil }
            let sizeObj: AnyObject? = attribute(cachedMenu, kAXSizeAttribute)
            if let dims = sizeObj.flatMap(self.size), dims.width > 0 {
                return cachedMenu
            }
            return nil
        }
        var budget = configuration.maxNodes
        func search(_ element: AXUIElement, depth: Int) -> AXUIElement? {
            budget -= 1
            let role: String? = attribute(element, kAXRoleAttribute)
            if role == kAXMenuRole as String {
                let size: AnyObject? = attribute(element, kAXSizeAttribute)
                if let size = size.flatMap(self.size), size.width > 0 { return element }
            }
            guard depth < configuration.maxDepth else { return nil }
            for child in children(element) where budget > 0 {
                if let found = search(child, depth: depth + 1) { return found }
            }
            return nil
        }
        for root in roots() {
            for element in root.elements {
                if let found = search(element, depth: 0) { return found }
            }
        }
        return nil
    }

    func activate() {
        guard let process else { return }
        NSRunningApplication(processIdentifier: process.processIdentifier)?.activate()
    }

    func type(_ text: String) throws {
        guard let pid = process?.processIdentifier else { return }
        for character in text {
            let units = Array(String(character).utf16)
            for keyDown in [true, false] {
                guard let event = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: keyDown) else {
                    throw MacAppDriverError("can't create a keyboard event")
                }
                event.keyboardSetUnicodeString(stringLength: units.count, unicodeString: units)
                actionAttempted = true
                event.postToPid(pid)
            }
            Thread.sleep(forTimeInterval: 0.001)
        }
    }

    func postKey(_ code: CGKeyCode, flags: CGEventFlags) throws {
        guard let pid = process?.processIdentifier else { return }
        for keyDown in [true, false] {
            guard let event = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: keyDown) else {
                throw MacAppDriverError("can't create a keyboard event")
            }
            event.flags = flags
            actionAttempted = true
            event.postToPid(pid)
        }
    }

    static let keyCodes: [String: CGKeyCode] = [
        "return": 0x24, "tab": 0x30, "space": 0x31, "delete": 0x33, "escape": 0x35,
        "forwarddelete": 0x75, "home": 0x73, "end": 0x77, "pageup": 0x74, "pagedown": 0x79,
        "left": 0x7B, "right": 0x7C, "down": 0x7D, "up": 0x7E,
        "a": 0x00, "c": 0x08, "v": 0x09, "w": 0x0D, "q": 0x0C, ",": 0x2B,
    ]

    static let modifierFlags: [String: CGEventFlags] = [
        "command": .maskCommand, "shift": .maskShift, "option": .maskAlternate, "control": .maskControl,
    ]

    // MARK: Screenshots

    /// Capture only the frontmost visible window owned by the launched
    /// process, never a desktop crop (which could expose other apps).
    ///
    /// Uses JPEG (matching Bombadil's browser driver) with a cached
    /// `SCContentFilter` and speculative parallel prefetch overlapped with
    /// settling's confirmation AX read.
    public func screenshotBlob() -> ScreenshotBlob? {
        guard configuration.screenshots else { return nil }
        return captureWindow(format: .jpeg).map(ScreenshotBlob.jpeg)
    }

    /// PNG window capture for callers requiring lossless PNG bytes.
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
        let sameSingleWindow: Bool = {
            guard lastPrimaryWindowCount == 1,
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
            if screencast.isStreaming, lastPrimaryWindowCount == 1 {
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
        let error = AXUIElementCopyAttributeValue(element, name as CFString, &value)
        if error == .cannotComplete { unresponsive = true }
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
        FileHandle.standardError.write(Data("[\(name)] \(message)\n".utf8))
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

struct WindowScreencastCaptureProfile {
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

enum WindowScreencastFormat: String {
    case png
    case jpeg
}

/// Persistent `SCStream` single-window screencast (1:1 parity with
/// `bombadil-browser`'s `Page.startScreencast`) with automatic fallback to
/// cached-filter `SCScreenshotManager.captureImage`.
///
/// WindowServer pushes `.complete` frames only on actual window damage, so
/// unchanged windows return cached JPEG bytes in ~1 µs and damaged windows
/// only pay local `CGImageDestination` JPEG encoding (~0.9 ms) with zero
/// per-step GPU capture IPC.
@available(macOS 14.0, *)
final class WindowScreencast: @unchecked Sendable {
    private final class PendingPrefetch: @unchecked Sendable {
        let generation: UInt64
        let format: WindowScreencastFormat
        let done = DispatchSemaphore(value: 0)
        var result: Result<Data, Error>?
        var profile = WindowScreencastCaptureProfile()

        init(generation: UInt64, format: WindowScreencastFormat) {
            self.generation = generation
            self.format = format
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
    private var streamFailedWindowID: CGWindowID = 0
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

    /// Asynchronously resolves the app's window filter and starts the persistent
    /// `SCStream` so it is delivering frames before the first capture.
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
        encodedFrameSeq = 0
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
        lock.lock()
        if (streamWindowID == target.id && (stream != nil || streamStarting)) || streamFailedWindowID == target.id {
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
                    streamFailedWindowID = target.id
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
                streamFailedWindowID = resolvedID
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
            guard let self else { return }
            self.lock.lock()
            if self.streamGeneration == gen {
                self.streamStarting = false
                if error != nil {
                    self.stream = nil
                    self.streamOutput = nil
                    self.streamActive = false
                    self.streamWindowID = 0
                    self.streamFailedWindowID = resolvedID
                }
            }
            self.lock.unlock()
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

    /// Starts an asynchronous one-shot screenshot capture on a background queue
    /// (used only when persistent `SCStream` is not yet active).
    func prefetch(for pid: pid_t, format: WindowScreencastFormat) {
        lock.lock()
        if streamActive {
            lock.unlock()
            return
        }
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
                task.result = res
                task.profile = prof
            }
            task.done.signal()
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

        // Fast path: persistent SCStream!
        lock.lock()
        let active0 = streamActive
        let curWinID0 = streamWindowID
        let curW0 = streamWidth
        let curH0 = streamHeight
        let activeStream0 = stream
        let failedWinID0 = streamFailedWindowID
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
                    // Update stream configuration asynchronously so we don't block
                    // ~20 ms synchronously on every tab resize; SCStream already
                    // delivers a live scaled frame for the current window content.
                    activeStream0.updateConfiguration(newConfig) { _ in }
                }
                if let minSeq = expectDamageAfterSeq, curSeq0 <= minSeq {
                    // Action mutated AX state; wait briefly for WindowServer's damage frame
                    // so the screenshot is pixel-fresh (usually already delivered during readState()).
                    let tWait0 = prof ? DispatchTime.now().uptimeNanoseconds : 0
                    _ = waitForFrame(after: minSeq, expectedWidth: nil, expectedHeight: nil, timeout: 0.025)
                    if prof { captureProfile.streamWaitNs &+= DispatchTime.now().uptimeNanoseconds &- tWait0 }
                }

                // Read latest frame or cached encoded bytes under lock.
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
            } else if let targetForSwitch, curWinID0 != targetID && failedWinID0 != targetID {
                // Start or switch persistent SCStream asynchronously for future steps.
                queue.async { [weak self] in
                    self?.startOrSwitchStream(for: pid, target: targetForSwitch)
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
            if waitRes == .success, let result = task.result {
                if case .success = result {
                    usedPrefetch = true
                    captureProfile = task.profile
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
            // Cached filter may be stale if the window was recreated; refresh once below.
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

    private struct TargetWindow {
        let id: CGWindowID
        let width: Int
        let height: Int
        let orderedIDs: [CGWindowID]
    }

    private static func selectTargetWindow(for pid: pid_t) -> TargetWindow? {
        // WindowServer returns front-to-back order. Prefer normal/panel app
        // windows (`layer < 25`) over menu-bar status item icons (`layer == 25`)
        // so ScreenCaptureKit doesn't fail on tiny status bar icons.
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
        var resolved: Result<(CGWindowID, SCContentFilter, Int, Int), Error>?
        SCShareableContent.getExcludingDesktopWindows(true, onScreenWindowsOnly: true) { content, error in
            guard let content else {
                resolved = .failure(error ?? MacAppDriverError("no shareable window content"))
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
                resolved = .failure(MacAppDriverError("target app has no capturable on-screen window"))
                completed.signal()
                return
            }
            let filter = SCContentFilter(desktopIndependentWindow: window)
            let rawW = max(2, Int(window.frame.width.rounded(.up)))
            let rawH = max(2, Int(window.frame.height.rounded(.up)))
            resolved = .success((window.windowID, filter, rawW + (rawW & 1), rawH + (rawH & 1)))
            completed.signal()
        }
        guard completed.wait(timeout: .now() + 10) == .success, let resolved else {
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
        return encode(cgImage: cgImage, format: format)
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

    private static func captureOneShot(
        filter: SCContentFilter,
        config: SCStreamConfiguration,
        format: WindowScreencastFormat,
        profile: Bool,
        capProfile: inout WindowScreencastCaptureProfile
    ) -> Result<Data, Error> {
        let completed = DispatchSemaphore(value: 0)
        var result: Result<Data, Error>?
        var capNs: UInt64 = 0
        var encNs: UInt64 = 0
        var outBytes: Int = 0
        let tCap0 = profile ? DispatchTime.now().uptimeNanoseconds : 0
        SCScreenshotManager.captureImage(contentFilter: filter, configuration: config) { image, error in
            if profile { capNs = DispatchTime.now().uptimeNanoseconds &- tCap0 }
            if let image {
                let tEnc0 = profile ? DispatchTime.now().uptimeNanoseconds : 0
                let encoded = Self.encode(cgImage: image, format: format)
                if profile { encNs = DispatchTime.now().uptimeNanoseconds &- tEnc0 }
                if let encoded {
                    if profile { outBytes = encoded.count }
                    result = .success(encoded)
                } else {
                    result = .failure(MacAppDriverError("window capture failed to encode image"))
                }
            } else {
                result = .failure(error ?? MacAppDriverError("window capture produced no image"))
            }
            completed.signal()
        }
        guard completed.wait(timeout: .now() + 10) == .success else {
            return .failure(MacAppDriverError("window capture timed out after 10s"))
        }
        if profile {
            capProfile.scCaptureNs &+= capNs
            capProfile.jpegEncodeNs &+= encNs
            capProfile.bytes = outBytes
        }
        return result ?? .failure(MacAppDriverError("window capture returned no result"))
    }
}
#endif
