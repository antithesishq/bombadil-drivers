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
/// Gracefully returns `nil` when running off macOS, when Simulator frameworks
/// are unavailable, or when no matching booted Simulator is found so callers
/// automatically fall back to WDA HTTP actions.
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
        UInt64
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

    let udid: String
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

        guard dlopen(coreSimPath, RTLD_NOW) != nil,
              let simKit = dlopen(simKitPath, RTLD_NOW),
              let mouseSym = dlsym(simKit, "IndigoHIDMessageForMouseNSEvent")
        else { return nil }

        guard let ctxCls = NSClassFromString("SimServiceContext"),
              let hidCls = NSClassFromString("_TtC12SimulatorKit24SimDeviceLegacyHIDClient")
        else { return nil }

        let sharedSel = NSSelectorFromString("sharedServiceContextForDeveloperDir:error:")
        guard let ctxMeta = object_getClass(ctxCls),
              let sharedImp = class_getMethodImplementation(ctxMeta, sharedSel)
        else { return nil }
        typealias SharedCtxFn = @convention(c) (AnyClass, Selector, NSString?, UnsafeMutablePointer<NSError?>?) -> NSObject?
        var error: NSError?
        guard let ctx = unsafeBitCast(sharedImp, to: SharedCtxFn.self)(ctxCls, sharedSel, devDir as NSString, &error)
        else { return nil }

        let setSel = NSSelectorFromString("defaultDeviceSetWithError:")
        guard let setImp = ctx.method(for: setSel) else { return nil }
        typealias DefaultSetFn = @convention(c) (NSObject, Selector, UnsafeMutablePointer<NSError?>?) -> NSObject?
        guard let deviceSet = unsafeBitCast(setImp, to: DefaultSetFn.self)(ctx, setSel, &error)
        else { return nil }

        let devices = (deviceSet.value(forKey: "devices") as? [NSObject]) ?? []
        let targetDevice: NSObject?
        if let requestedUDID {
            targetDevice = devices.first {
                ($0.value(forKey: "UDID") as? UUID)?.uuidString.caseInsensitiveCompare(requestedUDID) == .orderedSame
                    && ($0.value(forKey: "state") as? UInt64) == 3
            }
        } else {
            let booted = devices.filter { ($0.value(forKey: "state") as? UInt64) == 3 }
            // Only auto-bind when unambiguous (exactly one booted simulator) or prefer iPhone.
            targetDevice = booted.count == 1 ? booted[0] : booted.first {
                (($0.value(forKey: "deviceType") as? NSObject)?.value(forKey: "productFamilyID") as? Int) == 1
            } ?? booted.first
        }
        guard let device = targetDevice,
              let deviceUDID = (device.value(forKey: "UDID") as? UUID)?.uuidString,
              let deviceType = device.value(forKey: "deviceType") as? NSObject,
              let screenPixels = (deviceType.value(forKey: "mainScreenSize") as? NSValue)?.sizeValue,
              screenPixels.width > 0, screenPixels.height > 0
        else { return nil }

        let scale = max(1.0, (deviceType.value(forKey: "mainScreenScale") as? Double) ?? 2.0)
        let allocSel = NSSelectorFromString("alloc")
        let initSel = NSSelectorFromString("initWithDevice:error:")
        guard let hidMeta = object_getClass(hidCls),
              let allocImp = class_getMethodImplementation(hidMeta, allocSel),
              let initImp = class_getMethodImplementation(hidCls, initSel)
        else { return nil }
        typealias AllocFn = @convention(c) (AnyClass, Selector) -> AnyObject
        typealias InitHIDFn = @convention(c) (AnyObject, Selector, NSObject, UnsafeMutablePointer<NSError?>?) -> NSObject?
        let allocated = unsafeBitCast(allocImp, to: AllocFn.self)(hidCls, allocSel)
        guard let client = unsafeBitCast(initImp, to: InitHIDFn.self)(allocated, initSel, device, &error)
        else { return nil }

        let sendSelector = NSSelectorFromString("sendWithMessage:freeWhenDone:completionQueue:completion:")
        guard let sendImp = client.method(for: sendSelector) else { return nil }

        self.udid = deviceUDID
        self.screenSizePoints = CGSize(width: screenPixels.width / scale, height: screenPixels.height / scale)
        self.hidClient = client
        self.makeMouseMsg = unsafeBitCast(mouseSym, to: MouseMsgFn.self)
        self.sendSel = sendSelector
        self.sendMsg = unsafeBitCast(sendImp, to: SendMsgFn.self)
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

    func tap(x: Double, y: Double, holdSeconds: TimeInterval = 0.002) throws {
        try sendTouch(x: x, y: y, eventType: Self.eventLeftMouseDown)
        if holdSeconds > 0 { profileSleep(holdSeconds) }
        try sendTouch(x: x, y: y, eventType: Self.eventLeftMouseUp)
    }

    func drag(fromX: Double, fromY: Double, toX: Double, toY: Double, duration: TimeInterval, steps: Int = 10) throws {
        let clampedDuration = min(max(duration, 0.035), 5.0)
        // IndigoHIDMessageForMouseNSEvent rate-limits drag moves to 60 Hz (16 ms)
        // and returns NULL if two drag events arrive closer together than 16 ms.
        let maxStepsAt60Hz = max(2, Int(clampedDuration / 0.018))
        let clampedSteps = min(max(2, steps), maxStepsAt60Hz)
        let stepDelay = max(0.018, clampedDuration / Double(clampedSteps))
        try sendTouch(x: fromX, y: fromY, eventType: Self.eventLeftMouseDown)
        for step in 1...clampedSteps {
            profileSleep(stepDelay)
            let t = Double(step) / Double(clampedSteps)
            let x = fromX + (toX - fromX) * t
            let y = fromY + (toY - fromY) * t
            try sendTouch(x: x, y: y, eventType: Self.eventLeftMouseDragged, allowRateLimitedSkip: true)
        }
        try sendTouch(x: toX, y: toY, eventType: Self.eventLeftMouseUp)
    }

    func swipe(direction: String, duration: TimeInterval = 0.14) throws {
        let w = Double(screenSizePoints.width)
        let h = Double(screenSizePoints.height)
        let midX = w * 0.5
        let midY = h * 0.5
        switch direction {
        case "up":
            try drag(fromX: midX, fromY: h * 0.72, toX: midX, toY: h * 0.25, duration: duration)
        case "down":
            try drag(fromX: midX, fromY: h * 0.28, toX: midX, toY: h * 0.75, duration: duration)
        case "left":
            try drag(fromX: w * 0.80, fromY: midY, toX: w * 0.20, toY: midY, duration: duration)
        case "right":
            try drag(fromX: w * 0.20, fromY: midY, toX: w * 0.80, toY: midY, duration: duration)
        default:
            throw NSError(domain: "BombadilIOS.SimulatorHID", code: 2, userInfo: [
                NSLocalizedDescriptionKey: "unsupported swipe direction \(direction)",
            ])
        }
    }

    private func sendTouch(x: Double, y: Double, eventType: UInt64, allowRateLimitedSkip: Bool = false) throws {
        let t0 = profileEnabled ? DispatchTime.now().uptimeNanoseconds : 0
        var point = CGPoint(x: x, y: y)
        let message = makeMouseMsg(&point, nil, Self.digitizerTarget, eventType, screenSizePoints, 0)
        if profileEnabled {
            stats.buildNs += DispatchTime.now().uptimeNanoseconds - t0
        }
        guard let message else {
            if allowRateLimitedSkip {
                if profileEnabled { stats.skippedCount += 1 }
                return
            }
            throw NSError(domain: "BombadilIOS.SimulatorHID", code: 1, userInfo: [
                NSLocalizedDescriptionKey: "IndigoHIDMessageForMouseNSEvent returned null",
            ])
        }
        try dispatchMessage(message)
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
    init?(udid: String? = nil) { return nil }
    func tap(x: Double, y: Double, holdSeconds: TimeInterval = 0.002) throws {}
    func drag(fromX: Double, fromY: Double, toX: Double, toY: Double, duration: TimeInterval, steps: Int = 10) throws {}
    func swipe(direction: String, duration: TimeInterval = 0.14) throws {}
    #endif
}
