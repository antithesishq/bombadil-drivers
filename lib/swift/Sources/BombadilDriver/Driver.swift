import Dispatch
import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

/// Drives one app session for Bombadil.
///
/// States and actions are JSON values whose shape the driver and the
/// specification agree on.
public protocol BombadilDriver: AnyObject {
    /// Name reported to Bombadil in the handshake.
    var name: String { get }

    /// How long Bombadil waits for each state, the first included, before
    /// it considers the driver stalled. `nil` keeps Bombadil's default of
    /// 30 seconds.
    var stallTimeoutMs: Int? { get }

    /// Metadata sampled immediately after `start` or `apply` returns.
    var stateMetadata: StateMetadata { get }

    /// Launches the app and returns its first settled state.
    func start() throws -> JSONValue

    /// Performs `action` and returns the state the app settles into.
    func apply(_ action: JSONValue) throws -> JSONValue

    /// Optional PNG of the state just returned by `start` or `apply`.
    func screenshotPNG() -> Data?

    /// Optional screenshot blob (PNG or JPEG) of the state just returned by
    /// `start` or `apply`. Defaults to wrapping `screenshotPNG()`.
    func screenshotBlob() -> ScreenshotBlob?

    /// Shuts the app down.
    func stop()

    /// Whether `runDriver` should emit per-step IPC/serialization timings to
    /// stderr. Zero overhead when `false`.
    var profilingEnabled: Bool { get }
}

extension BombadilDriver {
    public var stallTimeoutMs: Int? { nil }
    public func screenshotPNG() -> Data? { nil }
    public func screenshotBlob() -> ScreenshotBlob? { screenshotPNG().map(ScreenshotBlob.png) }
    public var stateMetadata: StateMetadata { StateMetadata() }
    public var profilingEnabled: Bool { false }
}

private enum StateMetadataError: Error {
    case initialStateNotApplied
    case timestampDecreased
}

private func writeAllVector(fd: Int32, buffers: [(UnsafeRawPointer, Int)]) throws {
    var iovs: [iovec] = []
    iovs.reserveCapacity(buffers.count)
    for (ptr, len) in buffers where len > 0 {
        iovs.append(iovec(iov_base: UnsafeMutableRawPointer(mutating: ptr), iov_len: len))
    }
    var index = 0
    while index < iovs.count {
        let written = iovs.withUnsafeMutableBufferPointer { buf in
            writev(fd, buf.baseAddress!.advanced(by: index), Int32(buf.count - index))
        }
        if written < 0 {
            if errno == EINTR { continue }
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
        if written == 0 {
            throw POSIXError(.EPIPE)
        }
        var remaining = written
        while index < iovs.count && remaining > 0 {
            if remaining >= iovs[index].iov_len {
                remaining -= iovs[index].iov_len
                index += 1
            } else {
                iovs[index].iov_base = iovs[index].iov_base!.advanced(by: remaining)
                iovs[index].iov_len -= remaining
                remaining = 0
            }
        }
    }
}

private func writeStderr(_ string: String) {
    let bytes = Array(string.utf8)
    bytes.withUnsafeBytes { raw in
        guard let base = raw.baseAddress else { return }
        var offset = 0
        while offset < raw.count {
            let written = write(STDERR_FILENO, base.advanced(by: offset), raw.count - offset)
            if written < 0 {
                if errno == EINTR { continue }
                return
            }
            if written == 0 { return }
            offset += written
        }
    }
}

/// Runs `driver` for one Bombadil session, reading Bombadil's messages
/// with `readLine` and writing the driver's with `write` (stdin and
/// stdout by default), until Bombadil terminates it or closes the input.
///
/// When `write` is `nil` (the default), frames are written directly to
/// stdout with `writev` (zero-copy for screenshot blobs). When a custom
/// `write` callback is supplied, it receives each complete frame: JSON,
/// a newline, and any raw screenshot bytes.
///
/// Errors from the driver are reported to Bombadil and rethrown. Log to
/// stderr: stdout carries the protocol.
public func runDriver(
    _ driver: BombadilDriver,
    readLine: () -> String? = { Swift.readLine() },
    write: ((Data) throws -> Void)? = nil
) throws {
    #if canImport(Darwin) || canImport(Glibc)
    signal(SIGPIPE, SIG_IGN)
    #endif
    let profile = driver.profilingEnabled
    var stepIndex = 0
    var prevWriteEndNs: UInt64 = 0

    var prefixBuf: [UInt8] = []
    prefixBuf.reserveCapacity(256)
    var stateBuf: [UInt8] = []
    stateBuf.reserveCapacity(32 * 1024)
    var suffixBuf: [UInt8] = []
    suffixBuf.reserveCapacity(128)

    func writeBuffers(_ first: [UInt8], _ second: [UInt8] = [], _ third: [UInt8] = [], blob: Data? = nil) throws {
        if let customWrite = write {
            var frame = Data()
            frame.reserveCapacity(first.count + second.count + third.count + (blob?.count ?? 0))
            frame.append(contentsOf: first)
            if !second.isEmpty { frame.append(contentsOf: second) }
            if !third.isEmpty { frame.append(contentsOf: third) }
            if let blob { frame.append(blob) }
            try customWrite(frame)
            return
        }
        try first.withUnsafeBytes { p1 in
            try second.withUnsafeBytes { p2 in
                try third.withUnsafeBytes { p3 in
                    var parts: [(UnsafeRawPointer, Int)] = []
                    parts.reserveCapacity(4)
                    if let base = p1.baseAddress, p1.count > 0 { parts.append((base, p1.count)) }
                    if let base = p2.baseAddress, p2.count > 0 { parts.append((base, p2.count)) }
                    if let base = p3.baseAddress, p3.count > 0 { parts.append((base, p3.count)) }
                    if let blob, !blob.isEmpty {
                        try blob.withUnsafeBytes { p4 in
                            if let base = p4.baseAddress, p4.count > 0 {
                                parts.append((base, p4.count))
                            }
                            try writeAllVector(fd: STDOUT_FILENO, buffers: parts)
                        }
                    } else {
                        try writeAllVector(fd: STDOUT_FILENO, buffers: parts)
                    }
                }
            }
        }
    }

    func sendInitialized() throws {
        prefixBuf.removeAll(keepingCapacity: true)
        DriverMessage.writeInitialized(name: driver.name, stallTimeoutMs: driver.stallTimeoutMs, into: &prefixBuf)
        try writeBuffers(prefixBuf)
    }

    func sendError(_ message: String) throws {
        prefixBuf.removeAll(keepingCapacity: true)
        DriverMessage.writeError(message: message, into: &prefixBuf)
        try writeBuffers(prefixBuf)
    }

    var lastTimestamp: UInt64 = 0
    func sendState(
        _ state: JSONValue,
        initial: Bool = false,
        preReadGapNs: UInt64 = 0,
        readLineWaitNs: UInt64 = 0,
        actionBytes: Int = 0,
        decodeNs: UInt64 = 0,
        driverCallNs: UInt64 = 0
    ) throws {
        let tMetaStart = profile ? DispatchTime.now().uptimeNanoseconds : 0
        var metadata = driver.stateMetadata
        if initial && metadata.notApplied != nil { throw StateMetadataError.initialStateNotApplied }
        if let timestamp = metadata.timestampUs {
            guard timestamp >= lastTimestamp else { throw StateMetadataError.timestampDecreased }
        } else {
            metadata.timestampUs = max(lastTimestamp, UInt64(max(0, Date().timeIntervalSince1970 * 1_000_000)))
        }
        lastTimestamp = metadata.timestampUs!

        // Encode `state` JSON BEFORE awaiting `screenshotBlob()` so CPU
        // serialization overlaps with any in-flight async screenshot capture.
        let tStateEncStart = profile ? DispatchTime.now().uptimeNanoseconds : 0
        let metaNs = profile ? (tStateEncStart &- tMetaStart) : 0
        stateBuf.removeAll(keepingCapacity: true)
        try state.writeJSON(into: &stateBuf)
        let tSSStart = profile ? DispatchTime.now().uptimeNanoseconds : 0
        let stateEncNs = profile ? (tSSStart &- tStateEncStart) : 0

        let screenshot = driver.screenshotBlob()
        let tEnvStart = profile ? DispatchTime.now().uptimeNanoseconds : 0
        let screenshotCallNs = profile ? (tEnvStart &- tSSStart) : 0

        prefixBuf.removeAll(keepingCapacity: true)
        try DriverMessage.writeStatePrefix(screenshot: screenshot, metadata: metadata, into: &prefixBuf)
        suffixBuf.removeAll(keepingCapacity: true)
        DriverMessage.writeStateSuffix(metadata: metadata, into: &suffixBuf)

        let tWriteStart = profile ? DispatchTime.now().uptimeNanoseconds : 0
        let encodeNs = profile ? (stateEncNs &+ (tWriteStart &- tEnvStart)) : 0

        try writeBuffers(prefixBuf, stateBuf, suffixBuf, blob: screenshot?.data)

        if !profile { return }

        let tWriteEnd = DispatchTime.now().uptimeNanoseconds
        let writeNs = tWriteEnd &- tWriteStart
        let jsonBytes = prefixBuf.count + stateBuf.count + suffixBuf.count - 1 // excluding '\n'
        let blobBytes = screenshot?.data.count ?? 0
        let totalBytes = jsonBytes + 1 + blobBytes
        let cycleNs = prevWriteEndNs > 0 ? (tWriteEnd &- prevWriteEndNs) : 0
        prevWriteEndNs = tWriteEnd
        let line = "[\(driver.name)] profile phase=ipc_step step=\(stepIndex) initial=\(initial)"
            + " cycle_ns=\(cycleNs) pre_read_gap_ns=\(preReadGapNs) readline_wait_ns=\(readLineWaitNs)"
            + " decode_ns=\(decodeNs) driver_call_ns=\(driverCallNs) meta_ns=\(metaNs)"
            + " screenshot_call_ns=\(screenshotCallNs) encode_ns=\(encodeNs) append_ns=0"
            + " write_ns=\(writeNs) action_bytes=\(actionBytes) json_bytes=\(jsonBytes)"
            + " blob_bytes=\(blobBytes) total_bytes=\(totalBytes)"
            + " settled=\(metadata.settled) not_applied=\(metadata.notApplied != nil)"
            + " timestamp_us=\(metadata.timestampUs!)\n"
        writeStderr(line)
    }

    try sendInitialized()
    defer { driver.stop() }
    do {
        if !profile {
            try sendState(driver.start(), initial: true)
            while let line = readLine() {
                if line.allSatisfy(\.isWhitespace) { continue }
                switch try BombadilMessage.decode(from: Data(line.utf8)) {
                case .applyAction(let action):
                    try sendState(driver.apply(action))
                case .terminate:
                    return
                }
            }
        } else {
            let tStart0 = DispatchTime.now().uptimeNanoseconds
            let initialState = try driver.start()
            let tStart1 = DispatchTime.now().uptimeNanoseconds
            try sendState(initialState, initial: true, driverCallNs: tStart1 &- tStart0)
            while true {
                let tReadStart = DispatchTime.now().uptimeNanoseconds
                let preReadGapNs = prevWriteEndNs > 0 ? (tReadStart &- prevWriteEndNs) : 0
                guard let line = readLine() else { break }
                let tReadEnd = DispatchTime.now().uptimeNanoseconds
                if line.allSatisfy(\.isWhitespace) { continue }
                let readLineWaitNs = tReadEnd &- tReadStart
                let lineData = Data(line.utf8)
                let actionBytes = lineData.count
                let msg = try BombadilMessage.decode(from: lineData)
                let tDecodeEnd = DispatchTime.now().uptimeNanoseconds
                let decodeNs = tDecodeEnd &- tReadEnd
                switch msg {
                case .applyAction(let action):
                    stepIndex += 1
                    let tApplyStart = DispatchTime.now().uptimeNanoseconds
                    let nextState = try driver.apply(action)
                    let tApplyEnd = DispatchTime.now().uptimeNanoseconds
                    try sendState(
                        nextState,
                        initial: false,
                        preReadGapNs: preReadGapNs,
                        readLineWaitNs: readLineWaitNs,
                        actionBytes: actionBytes,
                        decodeNs: decodeNs,
                        driverCallNs: tApplyEnd &- tApplyStart
                    )
                case .terminate:
                    return
                }
            }
        }
    } catch {
        try? sendError("\(error)")
        throw error
    }
}
