import Foundation

/// A JSON value: the type of states and actions exchanged with Bombadil.
public enum JSONValue: Equatable, Sendable {
    case null
    case bool(Bool)
    case int(Int)
    case double(Double)
    case string(String)
    case array([JSONValue])
    case object([String: JSONValue])

    /// Fast JSON decoding via `JSONSerialization` without throwing/catching
    /// multiple `DecodingError`s per node as `Codable` union decoding does.
    public static func decode(from data: Data) throws -> JSONValue {
        let object = try JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])
        return try fromFoundation(object)
    }

    private static func fromFoundation(_ object: Any) throws -> JSONValue {
        switch object {
        case is NSNull:
            return .null
        case let string as String:
            return .string(string)
        case let array as [Any]:
            return .array(try array.map(fromFoundation))
        case let dict as [String: Any]:
            var result: [String: JSONValue] = Dictionary(minimumCapacity: dict.count)
            for (key, value) in dict {
                result[key] = try fromFoundation(value)
            }
            return .object(result)
        case let number as NSNumber:
            #if canImport(CoreFoundation)
            if CFGetTypeID(number) == CFBooleanGetTypeID() {
                return .bool(number.boolValue)
            }
            if CFNumberIsFloatType(number) {
                return .double(number.doubleValue)
            }
            return .int(number.intValue)
            #else
            if type(of: number) == type(of: NSNumber(value: true)) {
                return .bool(number.boolValue)
            }
            let doubleValue = number.doubleValue
            if doubleValue.rounded() == doubleValue, let intValue = Int(exactly: doubleValue) {
                return .int(intValue)
            }
            return .double(doubleValue)
            #endif
        default:
            throw DecodingError.dataCorrupted(.init(
                codingPath: [],
                debugDescription: "Unsupported JSON value type: \(type(of: object))"))
        }
    }

    /// Direct UTF-8 JSON serializer avoiding `Codable` reflection and `.sortedKeys`.
    public func encodeUTF8() throws -> Data {
        var buffer: [UInt8] = []
        buffer.reserveCapacity(256)
        try writeJSON(into: &buffer)
        return Data(buffer)
    }

    /// Appends this value's compact RFC 8259 UTF-8 JSON encoding into `buffer`.
    public func writeJSON(into buffer: inout [UInt8]) throws {
        switch self {
        case .null:
            buffer.append(contentsOf: Self.nullBytes)
        case .bool(let value):
            buffer.append(contentsOf: value ? Self.trueBytes : Self.falseBytes)
        case .int(let value):
            Self.writeInt(value, into: &buffer)
        case .double(let value):
            guard value.isFinite else {
                throw EncodingError.invalidValue(value, .init(
                    codingPath: [],
                    debugDescription: "JSON does not support non-finite numbers"))
            }
            buffer.append(contentsOf: String(value).utf8)
        case .string(let value):
            Self.writeString(value, into: &buffer)
        case .array(let elements):
            buffer.append(0x5b) // '['
            var first = true
            for element in elements {
                if !first { buffer.append(0x2c) } // ','
                first = false
                try element.writeJSON(into: &buffer)
            }
            buffer.append(0x5d) // ']'
        case .object(let dict):
            buffer.append(0x7b) // '{'
            var first = true
            for (key, value) in dict {
                if !first { buffer.append(0x2c) } // ','
                first = false
                Self.writeString(key, into: &buffer)
                buffer.append(0x3a) // ':'
                try value.writeJSON(into: &buffer)
            }
            buffer.append(0x7d) // '}'
        }
    }

    private static let nullBytes: [UInt8] = [0x6e, 0x75, 0x6c, 0x6c] // null
    private static let trueBytes: [UInt8] = [0x74, 0x72, 0x75, 0x65] // true
    private static let falseBytes: [UInt8] = [0x66, 0x61, 0x6c, 0x73, 0x65] // false
    private static let hexDigits: [UInt8] = [
        0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37,
        0x38, 0x39, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66,
    ]

    static func writeInt(_ value: Int, into buffer: inout [UInt8]) {
        if value < 0 {
            buffer.append(0x2d) // '-'
            writeUInt64(value.magnitude == 0 ? 0 : UInt64(value.magnitude), into: &buffer)
        } else {
            writeUInt64(UInt64(value), into: &buffer)
        }
    }

    static func writeUInt64(_ value: UInt64, into buffer: inout [UInt8]) {
        if value < 10 {
            buffer.append(0x30 &+ UInt8(value))
            return
        }
        var digits: (
            UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8,
            UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8, UInt8
        ) = (0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        var n = value
        var count = 0
        withUnsafeMutableBytes(of: &digits) { raw in
            let ptr = raw.bindMemory(to: UInt8.self)
            while n > 0 {
                let (q, r) = n.quotientAndRemainder(dividingBy: 10)
                ptr[count] = 0x30 &+ UInt8(r)
                count &+= 1
                n = q
            }
            var i = count &- 1
            while i >= 0 {
                buffer.append(ptr[i])
                i &-= 1
            }
        }
    }

    static func writeString(_ string: String, into buffer: inout [UInt8]) {
        buffer.append(0x22) // '"'
        let utf8 = string.utf8
        var spanStart = utf8.startIndex
        var idx = spanStart
        while idx < utf8.endIndex {
            let byte = utf8[idx]
            if byte >= 0x20 && byte != 0x22 && byte != 0x5c {
                idx = utf8.index(after: idx)
                continue
            }
            if spanStart < idx {
                buffer.append(contentsOf: utf8[spanStart..<idx])
            }
            switch byte {
            case 0x22: buffer.append(contentsOf: [0x5c, 0x22]) // \"
            case 0x5c: buffer.append(contentsOf: [0x5c, 0x5c]) // \\
            case 0x08: buffer.append(contentsOf: [0x5c, 0x62]) // \b
            case 0x0c: buffer.append(contentsOf: [0x5c, 0x66]) // \f
            case 0x0a: buffer.append(contentsOf: [0x5c, 0x6e]) // \n
            case 0x0d: buffer.append(contentsOf: [0x5c, 0x72]) // \r
            case 0x09: buffer.append(contentsOf: [0x5c, 0x74]) // \t
            default:
                buffer.append(contentsOf: [
                    0x5c, 0x75, 0x30, 0x30,
                    hexDigits[Int(byte >> 4)],
                    hexDigits[Int(byte & 0x0f)],
                ])
            }
            idx = utf8.index(after: idx)
            spanStart = idx
        }
        if spanStart < utf8.endIndex {
            buffer.append(contentsOf: utf8[spanStart..<utf8.endIndex])
        }
        buffer.append(0x22) // '"'
    }
}

extension JSONValue: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
        } else if let value = try? container.decode(Bool.self) {
            self = .bool(value)
        } else if let value = try? container.decode(Int.self) {
            self = .int(value)
        } else if let value = try? container.decode(Double.self) {
            self = .double(value)
        } else if let value = try? container.decode(String.self) {
            self = .string(value)
        } else if let value = try? container.decode([JSONValue].self) {
            self = .array(value)
        } else {
            self = .object(try container.decode([String: JSONValue].self))
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .null: try container.encodeNil()
        case .bool(let value): try container.encode(value)
        case .int(let value): try container.encode(value)
        case .double(let value): try container.encode(value)
        case .string(let value): try container.encode(value)
        case .array(let value): try container.encode(value)
        case .object(let value): try container.encode(value)
        }
    }
}

extension JSONValue: ExpressibleByNilLiteral, ExpressibleByBooleanLiteral,
    ExpressibleByIntegerLiteral, ExpressibleByFloatLiteral,
    ExpressibleByStringLiteral, ExpressibleByArrayLiteral,
    ExpressibleByDictionaryLiteral
{
    public init(nilLiteral: ()) { self = .null }
    public init(booleanLiteral value: Bool) { self = .bool(value) }
    public init(integerLiteral value: Int) { self = .int(value) }
    public init(floatLiteral value: Double) { self = .double(value) }
    public init(stringLiteral value: String) { self = .string(value) }
    public init(arrayLiteral elements: JSONValue...) { self = .array(elements) }
    public init(dictionaryLiteral elements: (String, JSONValue)...) {
        self = .object(Dictionary(uniqueKeysWithValues: elements))
    }
}
