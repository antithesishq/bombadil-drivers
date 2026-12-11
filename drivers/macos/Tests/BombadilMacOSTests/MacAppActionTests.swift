import BombadilDriver
import XCTest

@testable import BombadilMacOS

final class MacAppActionTests: XCTestCase {
    func testParsesActionsFromTheirJSON() throws {
        XCTAssertEqual(
            try MacAppAction(json: ["Press": ["path": "statusItems/0/0/3", "title": "Settings…"]]),
            .press(ElementQuery(path: "statusItems/0/0/3", title: "Settings…")))
        XCTAssertEqual(
            try MacAppAction(json: ["Click": ["x": 120, "y": 240.5]]),
            .click(x: 120, y: 240.5))
        XCTAssertEqual(
            try MacAppAction(json: ["Click": ["x": 10, "y": 20, "modifiers": ["command", "shift"]]]),
            .modifiedClick(x: 10, y: 20, modifiers: ["command", "shift"]))
        XCTAssertEqual(
            try MacAppAction(json: ["DoubleClick": ["x": 50, "y": 60]]),
            .doubleClick(.point(x: 50, y: 60)))
        XCTAssertEqual(
            try MacAppAction(json: ["DoubleClick": ["path": "windows/0/1", "role": "AXRow"]]),
            .doubleClick(.element(ElementQuery(path: "windows/0/1", role: "AXRow"))))
        XCTAssertEqual(
            try MacAppAction(json: ["RightClick": ["title": "Inbox"]]),
            .rightClick(.element(ElementQuery(title: "Inbox"))))
        XCTAssertEqual(
            try MacAppAction(json: ["Hover": ["x": 12.5, "y": 34.5]]),
            .hover(.point(x: 12.5, y: 34.5)))
        XCTAssertEqual(
            try MacAppAction(json: ["Scroll": ["deltaY": -120]]),
            .scroll(x: nil, y: nil, deltaX: 0, deltaY: -120, into: nil))
        XCTAssertEqual(
            try MacAppAction(json: ["Scroll": ["deltaX": 10, "deltaY": -20, "path": "windows/0/2"]]),
            .scroll(x: nil, y: nil, deltaX: 10, deltaY: -20, into: ElementQuery(path: "windows/0/2")))
        XCTAssertEqual(
            try MacAppAction(json: ["Drag": ["fromX": 10, "fromY": 20, "toX": 100, "toY": 200, "durationMs": 350]]),
            .drag(fromX: 10, fromY: 20, toX: 100, toY: 200, durationMs: 350))
        XCTAssertEqual(
            try MacAppAction(json: ["Drag": ["fromX": 0, "fromY": 0, "toX": 50, "toY": 50, "durationMs": 99_999]]),
            .drag(fromX: 0, fromY: 0, toX: 50, toY: 50, durationMs: 5_000))
        XCTAssertEqual(
            try MacAppAction(json: ["SetValue": ["value": "hello", "identifier": "search"]]),
            .setValue(.string("hello"), into: ElementQuery(identifier: "search")))
        XCTAssertEqual(
            try MacAppAction(json: ["SetValue": ["value": 42, "path": "windows/0/3"]]),
            .setValue(.int(42), into: ElementQuery(path: "windows/0/3")))
        XCTAssertEqual(try MacAppAction(json: "OpenStatusItem"), .openStatusItem(index: 0))
        XCTAssertEqual(try MacAppAction(json: ["OpenStatusItem": ["index": 1]]), .openStatusItem(index: 1))
        XCTAssertEqual(try MacAppAction(json: "Escape"), .escape)
        XCTAssertEqual(try MacAppAction(json: "Activate"), .activate)
        XCTAssertEqual(try MacAppAction(json: ["Activate": [:]]), .activate)
        XCTAssertEqual(
            try MacAppAction(json: ["RaiseWindow": ["path": "windows/1"]]),
            .raiseWindow(ElementQuery(path: "windows/1")))
        XCTAssertEqual(
            try MacAppAction(json: ["TypeText": ["text": "hi"]]), .typeText("hi", into: nil))
        XCTAssertEqual(
            try MacAppAction(json: ["TypeText": ["text": "hi", "identifier": "name"]]),
            .typeText("hi", into: ElementQuery(identifier: "name")))
        XCTAssertEqual(
            try MacAppAction(json: ["Key": ["key": "w", "modifiers": ["command"]]]),
            .key("w", modifiers: ["command"]))
        XCTAssertEqual(
            try MacAppAction(json: ["CloseWindow": ["path": "windows/0"]]),
            .closeWindow(ElementQuery(path: "windows/0")))
        XCTAssertEqual(try MacAppAction(json: ["Wait": ["ms": 60_000]]), .wait(milliseconds: 10_000))
    }

    func testRejectsMalformedActions() {
        for action: JSONValue in [
            "Explode", ["Press": [:]], ["Press": "windows/0"], ["Press": ["path": 3]],
            ["Click": ["x": 10]], ["Click": ["x": "bad", "y": 20]],
            ["Click": ["x": 10, "y": 20, "modifiers": "command"]],
            ["DoubleClick": [:]], ["DoubleClick": ["x": 10]],
            ["RightClick": [:]], ["Hover": [:]],
            ["Scroll": [:]], ["Scroll": ["deltaX": 0, "deltaY": 0]],
            ["Scroll": ["deltaY": -10, "x": 50]],
            ["Drag": ["fromX": 1, "fromY": 2, "toX": 3]],
            ["SetValue": ["path": "windows/0"]],
            ["SetValue": ["value": [1, 2], "path": "windows/0"]],
            ["SetValue": ["value": "x"]],
            ["RaiseWindow": [:]],
            ["TypeText": ["path": "windows/0"]], ["Key": ["key": "a", "modifiers": "command"]],
            ["Press": ["path": "windows/0"], "Escape": [:]],
        ] {
            XCTAssertThrowsError(try MacAppAction(json: action), "\(action)")
        }
    }

    func testMatchesOnlyTheGivenAttributes() {
        let query = ElementQuery(path: "windows/0", role: "AXButton")
        XCTAssertTrue(query.matches(role: "AXButton", title: "OK", identifier: nil))
        XCTAssertFalse(query.matches(role: "AXMenuItem", title: "OK", identifier: nil))
    }

    func testSplitsPathsIntoARootAndIndices() {
        XCTAssertEqual(parseElementPath("windows/0/3/1")?.root, "windows")
        XCTAssertEqual(parseElementPath("windows/0/3/1")?.indices, [0, 3, 1])
        for path in ["windows", "windows/", "/0", "windows/x", "windows/-1"] {
            XCTAssertNil(parseElementPath(path), path)
        }
    }
}
