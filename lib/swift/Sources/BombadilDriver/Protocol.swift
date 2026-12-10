import Foundation

/// Version of Bombadil's external driver protocol this package speaks.
public let protocolVersion = 0

/// Metadata for the most recently observed state, outside the specification's JSON.
public struct StateMetadata: Equatable {
    public var settled: Bool
    /// Only set when the action is known not to have been applied; never on the initial state.
    public var notApplied: String?
    /// Host epoch microseconds. If nil, the session supplies a nondecreasing host timestamp.
    public var timestampUs: UInt64?

    public init(settled: Bool = true, notApplied: String? = nil, timestampUs: UInt64? = nil) {
        self.settled = settled
        self.notApplied = notApplied
        self.timestampUs = timestampUs
    }
}

/// Screenshot image bytes and media type sent right after a `state` line.
public struct ScreenshotBlob: Equatable, Sendable {
    public let mediaType: String
    public let data: Data

    public init(mediaType: String, data: Data) {
        self.mediaType = mediaType
        self.data = data
    }

    public static func png(_ data: Data) -> ScreenshotBlob {
        ScreenshotBlob(mediaType: "image/png", data: data)
    }

    public static func jpeg(_ data: Data) -> ScreenshotBlob {
        ScreenshotBlob(mediaType: "image/jpeg", data: data)
    }

    func validate(codingPath: [CodingKey] = []) throws {
        let validSignature: Bool
        switch mediaType {
        case "image/png":
            validSignature = data.starts(with: [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
        case "image/jpeg":
            validSignature = data.starts(with: [0xff, 0xd8, 0xff])
        default:
            validSignature = false
        }
        guard data.count <= 256 * 1024 * 1024, validSignature else {
            throw EncodingError.invalidValue(data, .init(
                codingPath: codingPath,
                debugDescription: "Screenshot must be valid PNG or JPEG and at most 256 MiB"))
        }
    }
}

/// Binary payload declared on a `state` message, written raw right after the JSON newline.
private struct Blob: Encodable {
    let name: String
    let mediaType: String
    let bytes: Int

    private enum CodingKeys: String, CodingKey {
        case name
        case mediaType = "media_type"
        case bytes
    }
}

/// Messages the driver sends to Bombadil.
public enum DriverMessage: Equatable, Encodable {
    /// `stallTimeoutMs`, if set, replaces Bombadil's default stall timeout
    /// (30 seconds) for every `state`, the first included.
    case initialized(name: String, stallTimeoutMs: Int? = nil)
    case state(JSONValue, screenshot: ScreenshotBlob? = nil, metadata: StateMetadata = StateMetadata())
    case error(message: String)

    /// Convenience constructor for PNG screenshots.
    public static func state(
        _ state: JSONValue,
        screenshotPNG: Data?,
        metadata: StateMetadata = StateMetadata()
    ) -> DriverMessage {
        .state(state, screenshot: screenshotPNG.map(ScreenshotBlob.png), metadata: metadata)
    }

    private enum CodingKeys: String, CodingKey {
        case type, `protocol`, name, state, message, blobs
        case stallTimeoutMs = "stall_timeout_ms"
        case settled
        case notApplied = "not_applied"
        case timestampUs = "timestamp_us"
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        switch self {
        case .initialized(let name, let stallTimeoutMs):
            try container.encode("initialized", forKey: .type)
            try container.encode(protocolVersion, forKey: .protocol)
            try container.encode(name, forKey: .name)
            try container.encodeIfPresent(stallTimeoutMs, forKey: .stallTimeoutMs)
        case .state(let state, let screenshot, let metadata):
            let blobs: [Blob]?
            if let screenshot {
                try screenshot.validate(codingPath: encoder.codingPath)
                blobs = [Blob(name: "screenshot", mediaType: screenshot.mediaType, bytes: screenshot.data.count)]
            } else {
                blobs = nil
            }
            try container.encode("state", forKey: .type)
            try container.encode(state, forKey: .state)
            try container.encodeIfPresent(blobs, forKey: .blobs)
            try container.encode(metadata.settled, forKey: .settled)
            try container.encodeIfPresent(metadata.notApplied, forKey: .notApplied)
            try container.encodeIfPresent(metadata.timestampUs, forKey: .timestampUs)
        case .error(let message):
            try container.encode("error", forKey: .type)
            try container.encode(message, forKey: .message)
        }
    }

    static func writeInitialized(name: String, stallTimeoutMs: Int?, into buffer: inout [UInt8]) {
        buffer.append(contentsOf: #"{"name":"#.utf8)
        JSONValue.writeString(name, into: &buffer)
        buffer.append(contentsOf: #","protocol":"#.utf8)
        JSONValue.writeInt(protocolVersion, into: &buffer)
        if let stallTimeoutMs {
            buffer.append(contentsOf: #","stall_timeout_ms":"#.utf8)
            JSONValue.writeInt(stallTimeoutMs, into: &buffer)
        }
        buffer.append(contentsOf: #","type":"initialized"}"#.utf8)
        buffer.append(0x0a)
    }

    static func writeError(message: String, into buffer: inout [UInt8]) {
        buffer.append(contentsOf: #"{"message":"#.utf8)
        JSONValue.writeString(message, into: &buffer)
        buffer.append(contentsOf: #","type":"error"}"#.utf8)
        buffer.append(0x0a)
    }

    /// Writes the sorted-key JSON prefix before `"state":` (validates `screenshot` first).
    static func writeStatePrefix(
        screenshot: ScreenshotBlob?,
        metadata: StateMetadata,
        into buffer: inout [UInt8]
    ) throws {
        buffer.append(0x7b) // '{'
        if let screenshot {
            try screenshot.validate()
            buffer.append(contentsOf: #""blobs":[{"bytes":"#.utf8)
            JSONValue.writeInt(screenshot.data.count, into: &buffer)
            buffer.append(contentsOf: #","media_type":"#.utf8)
            JSONValue.writeString(screenshot.mediaType, into: &buffer)
            buffer.append(contentsOf: #","name":"screenshot"}],"#.utf8)
        }
        if let notApplied = metadata.notApplied {
            buffer.append(contentsOf: #""not_applied":"#.utf8)
            JSONValue.writeString(notApplied, into: &buffer)
            buffer.append(0x2c) // ','
        }
        buffer.append(contentsOf: #""settled":"#.utf8)
        buffer.append(contentsOf: (metadata.settled ? "true" : "false").utf8)
        buffer.append(contentsOf: #","state":"#.utf8)
    }

    /// Writes the sorted-key JSON suffix after the encoded state value, including trailing newline.
    static func writeStateSuffix(metadata: StateMetadata, into buffer: inout [UInt8]) {
        if let timestampUs = metadata.timestampUs {
            buffer.append(contentsOf: #","timestamp_us":"#.utf8)
            JSONValue.writeUInt64(timestampUs, into: &buffer)
        }
        buffer.append(contentsOf: #","type":"state"}"#.utf8)
        buffer.append(0x0a)
    }
}

/// Messages Bombadil sends to the driver.
public enum BombadilMessage: Equatable, Decodable {
    case applyAction(action: JSONValue)
    case terminate

    private enum CodingKeys: String, CodingKey {
        case type, action
    }

    /// Fast decode via `JSONSerialization` / `JSONValue.decode`.
    public static func decode(from data: Data) throws -> BombadilMessage {
        let value = try JSONValue.decode(from: data)
        guard case .object(let dict) = value, case .string(let type)? = dict["type"] else {
            throw DecodingError.dataCorrupted(.init(
                codingPath: [],
                debugDescription: "expected JSON object with string `type`"))
        }
        switch type {
        case "apply_action":
            guard let action = dict["action"] else {
                throw DecodingError.keyNotFound(
                    CodingKeys.action,
                    .init(codingPath: [], debugDescription: "missing `action` field"))
            }
            return .applyAction(action: action)
        case "terminate":
            return .terminate
        default:
            throw DecodingError.dataCorrupted(.init(
                codingPath: [CodingKeys.type],
                debugDescription: "unknown message type `\(type)`"))
        }
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        switch try container.decode(String.self, forKey: .type) {
        case "apply_action":
            self = .applyAction(action: try container.decode(JSONValue.self, forKey: .action))
        case "terminate":
            self = .terminate
        case let type:
            throw DecodingError.dataCorruptedError(
                forKey: .type, in: container,
                debugDescription: "unknown message type `\(type)`")
        }
    }
}
