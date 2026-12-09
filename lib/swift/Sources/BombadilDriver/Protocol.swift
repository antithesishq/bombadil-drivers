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
    case state(JSONValue, screenshotPNG: Data? = nil, metadata: StateMetadata = StateMetadata())
    case error(message: String)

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
        case .state(let state, let screenshotPNG, let metadata):
            let blobs: [Blob]?
            if let screenshotPNG {
                guard screenshotPNG.count <= 256 * 1024 * 1024,
                    screenshotPNG.starts(with: [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
                else {
                    throw EncodingError.invalidValue(screenshotPNG, .init(
                        codingPath: encoder.codingPath,
                        debugDescription: "Screenshot must start with the PNG signature and be at most 256 MiB"))
                }
                blobs = [Blob(name: "screenshot", mediaType: "image/png", bytes: screenshotPNG.count)]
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
}

/// Messages Bombadil sends to the driver.
public enum BombadilMessage: Equatable, Decodable {
    case applyAction(action: JSONValue)
    case terminate

    private enum CodingKeys: String, CodingKey {
        case type, action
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
