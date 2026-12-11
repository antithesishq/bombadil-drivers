import Foundation
#if os(macOS)
import CoreGraphics
import ObjectiveC
#endif

/// Direct HID injector for local iOS Simulators.
///
/// Loads Apple's `CoreSimulator` and `SimulatorKit` frameworks dynamically at
/// runtime and sends `IndigoHID` digitizer events through
/// `SimDeviceLegacyHIDClient` — the same Mach HID path Simulator.app and `idb`
/// use. Touches and drags still travel through SpringBoard and UIKit hit-testing
/// identically to real finger input, without paying WDA/XCTest's ~380 ms
/// `XCEventGenerator` round-trip.
///
/// Gracefully returns `nil` (with a diagnostic warning on stderr) when running
/// off macOS, when Simulator frameworks are unavailable, when no matching booted
/// Simulator is found, or when multiple Simulators are booted without an
/// explicit UDID so callers automatically fall back to WDA HTTP actions.
struct HIDProfileStats {
    var buildNs: UInt64 = 0
    var sendNs: UInt64 = 0
    var sleepNs: UInt64 = 0
    var msgCount: Int = 0
    var skippedCount: Int = 0

    mutating func reset() {
        buildNs = 0
        sendNs = 0
        sleepNs = 0
        msgCount = 0
        skippedCount = 0
    }
}

final class SimulatorHIDClient {
    static let defaultTapHoldSeconds: TimeInterval = 0.04
    static let defaultLongPressSeconds: TimeInterval = 1.0
    static let edgeThresholdPoints: Double = 15.0

    // IndigoHIDEdge values expected by SimulatorKit's IndigoHIDMessageForMouseNSEvent
    // (maps to guest IOHIDDigitizerEventMask edge-swipe bits in SimHIDVirtualServiceManager).
    static let edgeNone: UInt32 = 0
    static let edgeTop: UInt32 = 1
    static let edgeLeft: UInt32 = 2
    static let edgeBottom: UInt32 = 3
    static let edgeRight: UInt32 = 4

    /// Computes the `IndigoHIDEdge` bit selector for a drag gesture.
    ///
    /// Returns a non-zero edge only when `from` starts within `edgeThresholdPoints`
    /// (15 pt) of a screen edge and travels inward toward the screen interior, so
    /// system edge gestures (interactive pop/Back from left edge, Home indicator from
    /// bottom edge, Notification/Control Center from top edge) work without
    /// misclassifying interior drags or vertical scrolls near the bezel.
    static func edgeForDrag(from: CGPoint, to: CGPoint, viewportSize: CGSize) -> UInt32 {
        let w = Double(viewportSize.width)
        let h = Double(viewportSize.height)
        guard w.isFinite, h.isFinite, w > 0, h > 0 else { return edgeNone }
        let fx = Double(from.x)
        let fy = Double(from.y)
        let tx = Double(to.x)
        let ty = Double(to.y)
        guard fx.isFinite, fy.isFinite, tx.isFinite, ty.isFinite else { return edgeNone }

        let dx = tx - fx
        let dy = ty - fy
        let threshold = edgeThresholdPoints

        let horizontalEdge: UInt32? = {
            if fx <= threshold && dx > 0 { return edgeLeft }
            if fx >= w - threshold && dx < 0 { return edgeRight }
            return nil
        }()
        let verticalEdge: UInt32? = {
            if fy <= threshold && dy > 0 { return edgeTop }
            if fy >= h - threshold && dy < 0 { return edgeBottom }
            return nil
        }()

        switch (horizontalEdge, verticalEdge) {
        case let (hEdge?, vEdge?):
            return abs(dx) >= abs(dy) ? hEdge : vEdge
        case let (hEdge?, nil):
            return hEdge
        case let (nil, vEdge?):
            return vEdge
        case (nil, nil):
            return edgeNone
        }
    }

    /// Resolves the active screen coordinate space in points, preferring the
    /// caller-supplied `viewportSize` (e.g. from the current root window rect
    /// in landscape orientation) over the cached portrait `fallback`.
    static func resolveViewportSize(_ viewportSize: CGSize?, fallback: CGSize) -> CGSize {
        if let viewportSize,
           viewportSize.width.isFinite,
           viewportSize.height.isFinite,
           viewportSize.width > 0,
           viewportSize.height > 0
        {
            return viewportSize
        }
        return fallback
    }

    private static func log(_ message: String) {
        FileHandle.standardError.write(Data("[bombadil-ios] simulator-hid: \(message)\n".utf8))
    }

    #if os(macOS)
    var profileEnabled = false
    private(set) var stats = HIDProfileStats()

    func resetStats() {
        stats.reset()
    }

    private typealias MouseMsgFn = @convention(c) (
        UnsafePointer<CGPoint>,
        UnsafePointer<CGPoint>?,
        UInt32,
        UInt64,
        CGSize,
        UInt32
    ) -> UnsafeMutableRawPointer?

    private typealias SendMsgFn = @convention(c) (
        NSObject,
        Selector,
        UnsafeMutableRawPointer,
        ObjCBool,
        DispatchQueue?,
        (@convention(block) (NSError?) -> Void)?
    ) -> Void

    private static let digitizerTarget: UInt32 = 0x32
    private static let eventLeftMouseDown: UInt64 = 1
    private static let eventLeftMouseUp: UInt64 = 2
    private static let eventLeftMouseDragged: UInt64 = 6
    private static let minDragStepInterval: TimeInterval = 0.018

    let udid: String
    let screenScale: Double
    let screenSizePoints: CGSize

    private let hidClient: NSObject
    private let makeMouseMsg: MouseMsgFn
    private let sendSel: Selector
    private let sendMsg: SendMsgFn
    private let replyQueue = DispatchQueue(label: "bombadil-ios.simulator-hid")

    init?(udid requestedUDID: String? = nil) {
        let devDir = Self.developerDirectory()
        let simKitPath = (devDir as NSString)
            .deletingLastPathComponent
            .appending("/SharedFrameworks/SimulatorKit.framework/SimulatorKit")
        let coreSimPath = "/Library/Developer/PrivateFrameworks/CoreSimulator.framework/CoreSimulator"

        guard dlopen(coreSimPath, RTLD_NOW) != nil else {
            Self.log("warning: failed to load CoreSimulator framework at \(coreSimPath); falling back to WDA HTTP")
            return nil
        }
        guard let simKit = dlopen(simKitPath, RTLD_NOW) else {
            Self.log("warning: failed to load SimulatorKit framework at \(simKitPath) (DEVELOPER_DIR=\(devDir)); falling back to WDA HTTP")
            return nil
        }
        guard let mouseSym = dlsym(simKit, "IndigoHIDMessageForMouseNSEvent") else {
            Self.log("warning: IndigoHIDMessageForMouseNSEvent symbol unavailable in SimulatorKit; falling back to WDA HTTP")
            return nil
        }

        guard let ctxCls = NSClassFromString("SimServiceContext"),
              let hidCls = NSClassFromString("_TtC12SimulatorKit24SimDeviceLegacyHIDClient")
        else {
            Self.log("warning: CoreSimulator/SimulatorKit classes unavailable; falling back to WDA HTTP")
            return nil
        }

        let sharedSel = NSSelectorFromString("sharedServiceContextForDeveloperDir:error:")
        guard let ctxMeta = object_getClass(ctxCls),
              let sharedImp = class_getMethodImplementation(ctxMeta, sharedSel)
        else {
            Self.log("warning: SimServiceContext selector unavailable; falling back to WDA HTTP")
            return nil
        }
        typealias SharedCtxFn = @convention(c) (AnyClass, Selector, NSString?, UnsafeMutablePointer<NSError?>?) -> NSObject?
        var error: NSError?
        guard let ctx = unsafeBitCast(sharedImp, to: SharedCtxFn.self)(ctxCls, sharedSel, devDir as NSString, &error) else {
            Self.log("warning: failed to acquire SimServiceContext (\(error?.localizedDescription ?? "unknown error")); falling back to WDA HTTP")
            return nil
        }

        let setSel = NSSelectorFromString("defaultDeviceSetWithError:")
        guard let setImp = ctx.method(for: setSel) else {
            Self.log("warning: defaultDeviceSetWithError: selector unavailable; falling back to WDA HTTP")
            return nil
        }
        typealias DefaultSetFn = @convention(c) (NSObject, Selector, UnsafeMutablePointer<NSError?>?) -> NSObject?
        guard let deviceSet = unsafeBitCast(setImp, to: DefaultSetFn.self)(ctx, setSel, &error) else {
            Self.log("warning: failed to load default Simulator device set (\(error?.localizedDescription ?? "unknown error")); falling back to WDA HTTP")
            return nil
        }

        let devices = (deviceSet.value(forKey: "devices") as? [NSObject]) ?? []
        let booted = devices.filter { ($0.value(forKey: "state") as? UInt64) == 3 }
        let targetDevice: NSObject?
        if let requestedUDID {
            targetDevice = booted.first {
                ($0.value(forKey: "UDID") as? UUID)?.uuidString.caseInsensitiveCompare(requestedUDID) == .orderedSame
            }
            if targetDevice == nil {
                Self.log("warning: requested simulator UDID \(requestedUDID) is not booted (booted=\(booted.count)); falling back to WDA HTTP")
                return nil
            }
        } else {
            if booted.isEmpty {
                Self.log("warning: no booted iOS Simulator found; falling back to WDA HTTP")
                return nil
            }
            if booted.count > 1 {
                let ids = booted.compactMap { ($0.value(forKey: "UDID") as? UUID)?.uuidString }.joined(separator: ", ")
                Self.log("warning: \(booted.count) booted Simulators found (\(ids)) without --simulator-udid; refusing ambiguous HID binding and falling back to WDA HTTP")
                return nil
            }
            targetDevice = booted[0]
        }

        guard let device = targetDevice,
              let deviceUDID = (device.value(forKey: "UDID") as? UUID)?.uuidString,
              let deviceType = device.value(forKey: "deviceType") as? NSObject,
              let screenPixels = (deviceType.value(forKey: "mainScreenSize") as? NSValue)?.sizeValue,
              screenPixels.width > 0, screenPixels.height > 0
        else {
            Self.log("warning: could not inspect booted Simulator deviceType/mainScreenSize; falling back to WDA HTTP")
            return nil
        }

        let rawScaleValue = deviceType.value(forKey: "mainScreenScale")
        let parsedScale: Double?
        if let number = rawScaleValue as? NSNumber {
            parsedScale = number.doubleValue
        } else if let doubleValue = rawScaleValue as? Double {
            parsedScale = doubleValue
        } else {
            parsedScale = nil
        }
        let scale: Double
        if let parsedScale, parsedScale.isFinite, parsedScale >= 1.0 {
            scale = parsedScale
        } else {
            scale = 2.0
            Self.log("warning: mainScreenScale KVC missing/invalid for simulator \(deviceUDID) (raw=\(String(describing: rawScaleValue))); falling back to scale=2.0")
        }

        let allocSel = NSSelectorFromString("alloc")
        let initSel = NSSelectorFromString("initWithDevice:error:")
        guard let hidMeta = object_getClass(hidCls),
              let allocImp = class_getMethodImplementation(hidMeta, allocSel),
              let initImp = class_getMethodImplementation(hidCls, initSel)
        else {
            Self.log("warning: SimDeviceLegacyHIDClient init selectors unavailable; falling back to WDA HTTP")
            return nil
        }
        typealias AllocFn = @convention(c) (AnyClass, Selector) -> AnyObject
        typealias InitHIDFn = @convention(c) (AnyObject, Selector, NSObject, UnsafeMutablePointer<NSError?>?) -> NSObject?
        let allocated = unsafeBitCast(allocImp, to: AllocFn.self)(hidCls, allocSel)
        guard let client = unsafeBitCast(initImp, to: InitHIDFn.self)(allocated, initSel, device, &error) else {
            Self.log("warning: SimDeviceLegacyHIDClient initWithDevice: failed for \(deviceUDID) (\(error?.localizedDescription ?? "unknown error")); falling back to WDA HTTP")
            return nil
        }

        let sendSelector = NSSelectorFromString("sendWithMessage:freeWhenDone:completionQueue:completion:")
        guard let sendImp = client.method(for: sendSelector) else {
            Self.log("warning: SimDeviceLegacyHIDClient send selector unavailable; falling back to WDA HTTP")
            return nil
        }

        let points = CGSize(width: screenPixels.width / scale, height: screenPixels.height / scale)
        self.udid = deviceUDID
        self.screenScale = scale
        self.screenSizePoints = points
        self.hidClient = client
        self.makeMouseMsg = unsafeBitCast(mouseSym, to: MouseMsgFn.self)
        self.sendSel = sendSelector
        self.sendMsg = unsafeBitCast(sendImp, to: SendMsgFn.self)

        Self.log(
            "initialized udid=\(deviceUDID) scale=\(String(format: "%.2f", scale)) "
                + "screen_points=\(String(format: "%.1fx%.1f", Double(points.width), Double(points.height))) "
                + "screen_pixels=\(Int(screenPixels.width))x\(Int(screenPixels.height))"
        )
    }

    private func profileSleep(_ interval: TimeInterval) {
        if profileEnabled {
            let t0 = DispatchTime.now().uptimeNanoseconds
            Thread.sleep(forTimeInterval: interval)
            stats.sleepNs += DispatchTime.now().uptimeNanoseconds - t0
        } else {
            Thread.sleep(forTimeInterval: interval)
        }
    }

    func tap(
        at point: CGPoint,
        holdSeconds: TimeInterval = SimulatorHIDClient.defaultTapHoldSeconds,
        viewportSize: CGSize? = nil
    ) throws {
        let effectiveSize = Self.resolveViewportSize(viewportSize, fallback: screenSizePoints)
        try sendTouch(
            at: point,
            eventType: Self.eventLeftMouseDown,
            viewportSize: effectiveSize,
            edge: Self.edgeNone
        )
        if holdSeconds > 0 { profileSleep(holdSeconds) }
        try sendTouch(
            at: point,
            eventType: Self.eventLeftMouseUp,
            viewportSize: effectiveSize,
            edge: Self.edgeNone
        )
    }

    func tap(
        x: Double,
        y: Double,
        holdSeconds: TimeInterval = SimulatorHIDClient.defaultTapHoldSeconds,
        viewportSize: CGSize? = nil
    ) throws {
        try tap(at: CGPoint(x: x, y: y), holdSeconds: holdSeconds, viewportSize: viewportSize)
    }

    func longPress(
        at point: CGPoint,
        durationSeconds: TimeInterval = SimulatorHIDClient.defaultLongPressSeconds,
        viewportSize: CGSize? = nil
    ) throws {
        let clampedHold = min(max(durationSeconds, Self.defaultTapHoldSeconds), 10.0)
        try tap(at: point, holdSeconds: clampedHold, viewportSize: viewportSize)
    }

    func longPress(
        x: Double,
        y: Double,
        durationSeconds: TimeInterval = SimulatorHIDClient.defaultLongPressSeconds,
        viewportSize: CGSize? = nil
    ) throws {
        try longPress(at: CGPoint(x: x, y: y), durationSeconds: durationSeconds, viewportSize: viewportSize)
    }

    func drag(
        from: CGPoint,
        to: CGPoint,
        durationSeconds: TimeInterval,
        steps: Int = 10,
        viewportSize: CGSize? = nil
    ) throws {
        let effectiveSize = Self.resolveViewportSize(viewportSize, fallback: screenSizePoints)
        let edge = Self.edgeForDrag(from: from, to: to, viewportSize: effectiveSize)
        let clampedDuration = min(max(durationSeconds, 0.035), 5.0)
        // IndigoHIDMessageForMouseNSEvent rate-limits drag moves to 60 Hz (16 ms)
        // and returns NULL if two drag events arrive closer together than 16 ms.
        let maxStepsAt60Hz = max(2, Int(clampedDuration / Self.minDragStepInterval))
        let clampedSteps = min(max(2, steps), maxStepsAt60Hz)
        let stepDelay = max(Self.minDragStepInterval, clampedDuration / Double(clampedSteps))

        try sendTouch(
            at: from,
            eventType: Self.eventLeftMouseDown,
            viewportSize: effectiveSize,
            edge: edge
        )
        for step in 1...clampedSteps {
            profileSleep(stepDelay)
            let t = CGFloat(step) / CGFloat(clampedSteps)
            let point = CGPoint(
                x: from.x + (to.x - from.x) * t,
                y: from.y + (to.y - from.y) * t
            )
            let isFinalStep = (step == clampedSteps)
            if isFinalStep {
                // Never drop the final move at the target coordinate: if the 60 Hz
                // rate limiter rejects it, wait one frame interval and require delivery.
                let delivered = try sendTouch(
                    at: point,
                    eventType: Self.eventLeftMouseDragged,
                    viewportSize: effectiveSize,
                    edge: edge,
                    allowRateLimitedSkip: true
                )
                if !delivered {
                    profileSleep(Self.minDragStepInterval)
                    try sendTouch(
                        at: point,
                        eventType: Self.eventLeftMouseDragged,
                        viewportSize: effectiveSize,
                        edge: edge,
                        allowRateLimitedSkip: false
                    )
                }
            } else {
                _ = try sendTouch(
                    at: point,
                    eventType: Self.eventLeftMouseDragged,
                    viewportSize: effectiveSize,
                    edge: edge,
                    allowRateLimitedSkip: true
                )
            }
        }
        try sendTouch(
            at: to,
            eventType: Self.eventLeftMouseUp,
            viewportSize: effectiveSize,
            edge: edge,
            allowRateLimitedSkip: false
        )
    }

    func drag(
        fromX: Double,
        fromY: Double,
        toX: Double,
        toY: Double,
        duration: TimeInterval,
        steps: Int = 10,
        viewportSize: CGSize? = nil
    ) throws {
        try drag(
            from: CGPoint(x: fromX, y: fromY),
            to: CGPoint(x: toX, y: toY),
            durationSeconds: duration,
            steps: steps,
            viewportSize: viewportSize
        )
    }

    func swipe(
        direction: String,
        duration: TimeInterval = 0.14,
        viewportSize: CGSize? = nil
    ) throws {
        let effectiveSize = Self.resolveViewportSize(viewportSize, fallback: screenSizePoints)
        let w = Double(effectiveSize.width)
        let h = Double(effectiveSize.height)
        let midX = w * 0.5
        let midY = h * 0.5
        switch direction {
        case "up":
            try drag(
                from: CGPoint(x: midX, y: h * 0.72),
                to: CGPoint(x: midX, y: h * 0.25),
                durationSeconds: duration,
                viewportSize: effectiveSize
            )
        case "down":
            try drag(
                from: CGPoint(x: midX, y: h * 0.28),
                to: CGPoint(x: midX, y: h * 0.75),
                durationSeconds: duration,
                viewportSize: effectiveSize
            )
        case "left":
            try drag(
                from: CGPoint(x: w * 0.80, y: midY),
                to: CGPoint(x: w * 0.20, y: midY),
                durationSeconds: duration,
                viewportSize: effectiveSize
            )
        case "right":
            try drag(
                from: CGPoint(x: w * 0.20, y: midY),
                to: CGPoint(x: w * 0.80, y: midY),
                durationSeconds: duration,
                viewportSize: effectiveSize
            )
        default:
            throw NSError(domain: "BombadilIOS.SimulatorHID", code: 2, userInfo: [
                NSLocalizedDescriptionKey: "unsupported swipe direction \(direction)",
            ])
        }
    }

    @discardableResult
    private func sendTouch(
        at point: CGPoint,
        eventType: UInt64,
        viewportSize: CGSize,
        edge: UInt32,
        allowRateLimitedSkip: Bool = false
    ) throws -> Bool {
        guard point.x.isFinite, point.y.isFinite,
              viewportSize.width.isFinite, viewportSize.height.isFinite,
              viewportSize.width > 0, viewportSize.height > 0
        else {
            throw NSError(domain: "BombadilIOS.SimulatorHID", code: 4, userInfo: [
                NSLocalizedDescriptionKey: "invalid HID touch coordinates or viewport size",
            ])
        }
        let t0 = profileEnabled ? DispatchTime.now().uptimeNanoseconds : 0
        var mutablePoint = point
        let message = makeMouseMsg(&mutablePoint, nil, Self.digitizerTarget, eventType, viewportSize, edge)
        if profileEnabled {
            stats.buildNs += DispatchTime.now().uptimeNanoseconds - t0
        }
        guard let message else {
            if allowRateLimitedSkip {
                if profileEnabled { stats.skippedCount += 1 }
                return false
            }
            throw NSError(domain: "BombadilIOS.SimulatorHID", code: 1, userInfo: [
                NSLocalizedDescriptionKey: "IndigoHIDMessageForMouseNSEvent returned null (eventType=\(eventType) edge=\(edge))",
            ])
        }
        try dispatchMessage(message)
        return true
    }

    private func dispatchMessage(_ message: UnsafeMutableRawPointer) throws {
        let t0 = profileEnabled ? DispatchTime.now().uptimeNanoseconds : 0
        let semaphore = DispatchSemaphore(value: 0)
        var sendError: NSError?
        sendMsg(hidClient, sendSel, message, true, replyQueue) { err in
            sendError = err
            semaphore.signal()
        }
        let timedOut = semaphore.wait(timeout: .now() + 5) == .timedOut
        if profileEnabled {
            stats.sendNs += DispatchTime.now().uptimeNanoseconds - t0
            stats.msgCount += 1
        }
        if timedOut {
            throw NSError(domain: "BombadilIOS.SimulatorHID", code: 3, userInfo: [
                NSLocalizedDescriptionKey: "Simulator HID send timed out",
            ])
        }
        if let sendError { throw sendError }
    }

    private static func developerDirectory() -> String {
        if let env = ProcessInfo.processInfo.environment["DEVELOPER_DIR"], !env.isEmpty {
            return env
        }
        let defaultPath = "/Applications/Xcode.app/Contents/Developer"
        if FileManager.default.fileExists(atPath: defaultPath) { return defaultPath }
        return "/Library/Developer/CommandLineTools"
    }
    #else
    var profileEnabled = false
    private(set) var stats = HIDProfileStats()
    func resetStats() { stats.reset() }
    let udid = ""
    let screenScale: Double = 1.0
    let screenSizePoints = CGSize.zero

    init?(udid requestedUDID: String? = nil) {
        Self.log("warning: SimulatorKit IndigoHID is only supported on macOS; falling back to WDA HTTP")
        return nil
    }

    func tap(
        at point: CGPoint,
        holdSeconds: TimeInterval = SimulatorHIDClient.defaultTapHoldSeconds,
        viewportSize: CGSize? = nil
    ) throws {}

    func tap(
        x: Double,
        y: Double,
        holdSeconds: TimeInterval = SimulatorHIDClient.defaultTapHoldSeconds,
        viewportSize: CGSize? = nil
    ) throws {}

    func longPress(
        at point: CGPoint,
        durationSeconds: TimeInterval = SimulatorHIDClient.defaultLongPressSeconds,
        viewportSize: CGSize? = nil
    ) throws {}

    func longPress(
        x: Double,
        y: Double,
        durationSeconds: TimeInterval = SimulatorHIDClient.defaultLongPressSeconds,
        viewportSize: CGSize? = nil
    ) throws {}

    func drag(
        from: CGPoint,
        to: CGPoint,
        durationSeconds: TimeInterval,
        steps: Int = 10,
        viewportSize: CGSize? = nil
    ) throws {}

    func drag(
        fromX: Double,
        fromY: Double,
        toX: Double,
        toY: Double,
        duration: TimeInterval,
        steps: Int = 10,
        viewportSize: CGSize? = nil
    ) throws {}

    func swipe(
        direction: String,
        duration: TimeInterval = 0.14,
        viewportSize: CGSize? = nil
    ) throws {}
    #endif
}
