import BombadilDriver
import Foundation
#if canImport(FoundationXML)
import FoundationXML
#endif

enum IOSXMLSourceError: Error, CustomStringConvertible {
    case emptyDocument
    case parseFailed(String)

    var description: String {
        switch self {
        case .emptyDocument:
            return "WebDriverAgent returned an empty XML hierarchy"
        case .parseFailed(let detail):
            return "failed to parse WebDriverAgent XML hierarchy: \(detail)"
        }
    }
}

/// Parses WebDriverAgent `GET /source?format=xml` into the same `JSONValue` tree
/// shape produced by `GET /source?format=json`, preserving XML-only attributes
/// such as `hittable` (mapped to `isHittable`) and `bundleId`.
enum IOSXMLSource {
    private static let typePrefix = "XCUIElementType"

    private static let boolAttributeMap: [String: String] = [
        "enabled": "isEnabled",
        "visible": "isVisible",
        "accessible": "isAccessible",
        "hittable": "isHittable",
        "focused": "isFocused",
        "nativeAccessibilityElement": "isNativeAccessibilityElement",
    ]

    private static let passthroughAttributes: Set<String> = [
        "bundleId",
        "rawIdentifier",
        "placeholderValue",
        "traits",
        "nativeFrame",
        "minValue",
        "maxValue",
        "customActions",
        "index",
    ]

    static func parse(_ xml: String) throws -> JSONValue {
        try parse(Data(xml.utf8))
    }

    static func parse(_ data: Data) throws -> JSONValue {
        guard !data.isEmpty else { throw IOSXMLSourceError.emptyDocument }
        let delegate = BuilderDelegate()
        let parser = XMLParser(data: data)
        parser.delegate = delegate
        parser.shouldProcessNamespaces = false
        parser.shouldReportNamespacePrefixes = false
        parser.shouldResolveExternalEntities = false
        guard parser.parse() else {
            let reason = delegate.parseError?.localizedDescription
                ?? parser.parserError?.localizedDescription
                ?? "unknown XML error"
            throw IOSXMLSourceError.parseFailed(reason)
        }
        guard let root = delegate.root else {
            throw IOSXMLSourceError.emptyDocument
        }
        // Unwrap optional <AppiumAUT> scope wrapper when present.
        if root.rawTag == "AppiumAUT", root.children.count == 1 {
            return root.children[0].toJSONValue()
        }
        return root.toJSONValue()
    }

    private final class Node {
        let rawTag: String
        var fields: [String: JSONValue]
        var children: [Node] = []

        init(rawTag: String, fields: [String: JSONValue]) {
            self.rawTag = rawTag
            self.fields = fields
        }

        func toJSONValue() -> JSONValue {
            var dict = fields
            if !children.isEmpty {
                dict["children"] = .array(children.map { $0.toJSONValue() })
            }
            return .object(dict)
        }
    }

    private final class BuilderDelegate: NSObject, XMLParserDelegate {
        var root: Node?
        var parseError: Error?
        private var stack: [Node] = []

        func parser(
            _ parser: XMLParser,
            didStartElement elementName: String,
            namespaceURI: String?,
            qualifiedName qName: String?,
            attributes attributeDict: [String: String]
        ) {
            let fields = Self.buildFields(elementName: elementName, attributes: attributeDict)
            let node = Node(rawTag: elementName, fields: fields)
            if let parent = stack.last {
                parent.children.append(node)
            } else {
                root = node
            }
            stack.append(node)
        }

        func parser(
            _ parser: XMLParser,
            didEndElement elementName: String,
            namespaceURI: String?,
            qualifiedName qName: String?
        ) {
            _ = stack.popLast()
        }

        func parser(_ parser: XMLParser, parseErrorOccurred error: Error) {
            parseError = error
        }

        private static func buildFields(
            elementName: String,
            attributes: [String: String]
        ) -> [String: JSONValue] {
            var fields: [String: JSONValue] = Dictionary(minimumCapacity: attributes.count + 4)

            let rawType = attributes["type"] ?? elementName
            fields["type"] = .string(stripTypePrefix(rawType))
            fields["name"] = attributes["name"].map(JSONValue.string) ?? .null
            fields["label"] = attributes["label"].map(JSONValue.string) ?? .null
            fields["value"] = attributes["value"].map(JSONValue.string) ?? .null

            if attributes["x"] != nil || attributes["y"] != nil
                || attributes["width"] != nil || attributes["height"] != nil
            {
                fields["rect"] = .object([
                    "x": parseNumber(attributes["x"]),
                    "y": parseNumber(attributes["y"]),
                    "width": parseNumber(attributes["width"]),
                    "height": parseNumber(attributes["height"]),
                ])
            }

            for (key, val) in attributes {
                if let mapped = boolAttributeMap[key] {
                    fields[mapped] = .string(normalizeBoolString(val))
                } else if passthroughAttributes.contains(key) {
                    fields[key] = .string(val)
                }
            }

            return fields
        }

        private static func stripTypePrefix(_ raw: String) -> String {
            if raw.hasPrefix(typePrefix) {
                return String(raw.dropFirst(typePrefix.count))
            }
            return raw
        }

        private static func normalizeBoolString(_ raw: String) -> String {
            switch raw.lowercased() {
            case "true", "1", "yes":
                return "1"
            case "false", "0", "no":
                return "0"
            default:
                return raw
            }
        }

        private static func parseNumber(_ raw: String?) -> JSONValue {
            guard let raw else { return .int(0) }
            if let intVal = Int(raw) {
                return .int(intVal)
            }
            if let doubleVal = Double(raw), doubleVal.isFinite {
                return .double(doubleVal)
            }
            return .int(0)
        }
    }
}
