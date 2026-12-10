import Foundation
import XCTest

@testable import BombadilDriver

final class FakeDriver: BombadilDriver {
    var applied: [JSONValue] = []
    var stopped = false
    var screenshots: [Data?] = []
    var stateMetadata = StateMetadata()
    var appliedMetadata: StateMetadata?

    let name = "fake"

    func start() throws -> JSONValue { ["applied": 0] }

    func apply(_ action: JSONValue) throws -> JSONValue {
        if action == "Crash" { throw CocoaError(.featureUnsupported) }
        applied.append(action)
        if let appliedMetadata { stateMetadata = appliedMetadata }
        return ["applied": .int(applied.count)]
    }

    func screenshotPNG() -> Data? {
        screenshots.indices.contains(applied.count) ? screenshots[applied.count] : nil
    }

    func stop() { stopped = true }
}

/// Runs `driver` on `input` lines, returning the lines it wrote and the
/// error it failed with.
func session(_ driver: BombadilDriver, _ input: [String]) -> ([String], Error?) {
    var input = input.makeIterator()
    var output: [String] = []
    do {
        try runDriver(driver, readLine: { input.next() }, write: {
            output.append(String(decoding: $0.dropLast(), as: UTF8.self))
        })
        return (output, nil)
    } catch {
        return (output, error)
    }
}

final class DriverTests: XCTestCase {
    func testScreenshotsRoundTripBeforeTheNextInputWithoutReusingMissingCaptures() throws {
        let png = try XCTUnwrap(Data(base64Encoded:
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/l9sAAAAASUVORK5CYII="))
        let driver = FakeDriver()
        driver.screenshots = [png, nil, png]
        driver.stateMetadata.timestampUs = 123
        var output = Data()
        var frames = 0
        var input = [
            #"{"type":"apply_action","action":"First"}"#,
            #"{"type":"apply_action","action":"Second"}"#,
            #"{"type":"terminate"}"#,
        ].makeIterator()
        var reads = 0
        try runDriver(driver, readLine: {
            XCTAssertEqual(frames, reads + 2, "state and capture must precede the next input")
            reads += 1
            return input.next()
        }, write: {
            frames += 1
            output.append($0)
        })
        var expected = Data((#"{"name":"fake","protocol":0,"type":"initialized"}"# + "\n").utf8)
        for index in 0..<3 {
            let blobsField = index == 1
                ? ""
                : "\"blobs\":[{\"bytes\":\(png.count),\"media_type\":\"image/png\",\"name\":\"screenshot\"}],"
            expected.append(Data(("{\(blobsField)\"settled\":true,\"state\":{\"applied\":\(index)},\"timestamp_us\":123,\"type\":\"state\"}\n").utf8))
            if index != 1 { expected.append(png) }
        }
        XCTAssertEqual(output, expected, "PNG bytes must be followed immediately by the next JSON frame")
        XCTAssertTrue(driver.stopped)
    }

    func testRejectsInvalidScreenshotsBeforeWritingTheState() {
        for png in [Data(), Data([0x89, 0x50, 0x4e, 0x47]), Data("not PNG".utf8)] {
            let driver = FakeDriver()
            driver.screenshots = [png]
            let (output, error) = session(driver, [])
            XCTAssertNotNil(error)
            XCTAssertEqual(output.count, 2) // initialized and error, never a partial state
            XCTAssertTrue(output.last?.contains(#""type":"error""#) == true)
            XCTAssertTrue(driver.stopped)
        }
    }

    func testScreenshotSizeLimitIs256MiBInclusive() throws {
        var png = Data([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
        png.count = 256 * 1024 * 1024
        let encoded = try JSONEncoder().encode(DriverMessage.state(nil, screenshotPNG: png))
        XCTAssertEqual(try JSONDecoder().decode(JSONValue.self, from: encoded), [
            "type": "state", "state": nil, "settled": true,
            "blobs": [["name": "screenshot", "media_type": "image/png", "bytes": .int(png.count)]],
        ])
        png.append(0)
        XCTAssertThrowsError(try JSONEncoder().encode(DriverMessage.state(nil, screenshotPNG: png)))
    }

    func testReportsAStateForTheStartAndEveryAppliedAction() {
        let driver = FakeDriver()
        driver.stateMetadata.timestampUs = 123
        let (output, error) = session(driver, [
            #"{"type":"apply_action","action":{"Tap":{"id":"ok"}}}"#,
            #"{"type":"apply_action","action":"Back"}"#,
            #"{"type":"terminate"}"#,
            #"{"type":"apply_action","action":"AfterTerminate"}"#,
        ])
        XCTAssertNil(error)
        XCTAssertEqual(output, [
            #"{"name":"fake","protocol":0,"type":"initialized"}"#,
            #"{"settled":true,"state":{"applied":0},"timestamp_us":123,"type":"state"}"#,
            #"{"settled":true,"state":{"applied":1},"timestamp_us":123,"type":"state"}"#,
            #"{"settled":true,"state":{"applied":2},"timestamp_us":123,"type":"state"}"#,
        ])
        XCTAssertEqual(driver.applied, [["Tap": ["id": "ok"]], "Back"])
        XCTAssertTrue(driver.stopped)
    }

    func testRejectsLegacyApplyWithoutApplyingTheAction() throws {
        let driver = FakeDriver()
        let (output, error) = session(driver, [#"{"type":"apply","action":"Tap"}"#])
        XCTAssertNotNil(error)
        let message = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(try XCTUnwrap(output.last).utf8)) as? [String: Any])
        XCTAssertEqual(message["type"] as? String, "error")
        XCTAssertTrue(driver.applied.isEmpty)
        XCTAssertTrue(driver.stopped)
    }

    func testEncodesMetadataOutsideTheState() throws {
        let message = DriverMessage.state(["settled": "application data"], metadata: StateMetadata(
            settled: false, notApplied: "missing element", timestampUs: 456))
        let encoded = try JSONEncoder().encode(message)
        let json = try JSONDecoder().decode(JSONValue.self, from: encoded)
        XCTAssertEqual(json, [
            "type": "state", "state": ["settled": "application data"],
            "settled": false, "not_applied": "missing element", "timestamp_us": 456,
        ])
    }

    func testStateMessageDefaultsAndAbsentOptionalMetadata() throws {
        let encoded = try JSONEncoder().encode(DriverMessage.state(nil))
        XCTAssertEqual(try JSONDecoder().decode(JSONValue.self, from: encoded), [
            "type": "state", "state": nil, "settled": true,
        ])
    }

    func testGeneratedTimestampNeverGoesBelowPreviousExplicitTimestamp() {
        let driver = FakeDriver()
        driver.stateMetadata.timestampUs = 9_000_000_000_000_000
        driver.appliedMetadata = StateMetadata()
        let (output, error) = session(driver, [#"{"type":"apply_action","action":"Tap"}"#])
        XCTAssertNil(error)
        XCTAssertEqual(output.last,
            #"{"settled":true,"state":{"applied":1},"timestamp_us":9000000000000000,"type":"state"}"#)
    }

    func testSessionForwardsActionMetadata() {
        let driver = FakeDriver()
        driver.stateMetadata.timestampUs = 123
        driver.appliedMetadata = StateMetadata(settled: false, notApplied: "stale path", timestampUs: 124)
        let (output, error) = session(driver, [#"{"type":"apply_action","action":"Tap"}"#])
        XCTAssertNil(error)
        XCTAssertEqual(output.last,
            #"{"not_applied":"stale path","settled":false,"state":{"applied":1},"timestamp_us":124,"type":"state"}"#)
    }

    func testRejectsNotAppliedOnInitialState() {
        let driver = FakeDriver()
        driver.stateMetadata.notApplied = "invalid initial outcome"
        let (output, error) = session(driver, [])
        XCTAssertNotNil(error)
        XCTAssertEqual(output.count, 2) // initialized and error, no invalid state
        XCTAssertTrue(driver.stopped)
    }

    func testRejectsDecreasingExplicitTimestamp() {
        let driver = FakeDriver()
        driver.stateMetadata.timestampUs = 123
        driver.appliedMetadata = StateMetadata(timestampUs: 122)
        let (output, error) = session(driver, [#"{"type":"apply_action","action":"Tap"}"#])
        XCTAssertNotNil(error)
        XCTAssertEqual(output.count, 3) // initialized, initial state, error
        XCTAssertTrue(driver.stopped)
    }

    func testDefaultTimestampsAreHostEpochMicrosecondsAndNondecreasing() throws {
        let before = UInt64(Date().timeIntervalSince1970 * 1_000_000)
        let (output, error) = session(FakeDriver(), [#"{"type":"apply_action","action":"Tap"}"#])
        let after = UInt64(Date().timeIntervalSince1970 * 1_000_000)
        XCTAssertNil(error)
        let states = try output.dropFirst().map {
            try XCTUnwrap(JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any])
        }
        let timestamps = try states.map { try XCTUnwrap($0["timestamp_us"] as? UInt64) }
        XCTAssertGreaterThanOrEqual(timestamps[0], before)
        XCTAssertGreaterThanOrEqual(timestamps[1], timestamps[0])
        XCTAssertLessThanOrEqual(timestamps[1], after)
        XCTAssertTrue(states.allSatisfy { $0["not_applied"] == nil && ($0["settled"] as? Bool) == true })
    }

    func testReportsDriverErrorsToBombadilAndStopsTheApp() {
        let driver = FakeDriver()
        let (output, error) = session(driver, [#"{"type":"apply_action","action":"Crash"}"#])
        XCTAssertNotNil(error)
        XCTAssertTrue(output.last?.hasPrefix(#"{"message":"#) ?? false, "\(output)")
        XCTAssertTrue(output.last?.hasSuffix(#""type":"error"}"#) ?? false, "\(output)")
        XCTAssertTrue(driver.stopped)
    }

    func testAnnouncesTheStallTimeoutInInitialized() {
        final class SlowDriver: BombadilDriver {
            let name = "slow"
            let stallTimeoutMs: Int? = 90_000
            func start() throws -> JSONValue { nil }
            func apply(_ action: JSONValue) throws -> JSONValue { nil }
            func stop() {}
        }
        let (output, error) = session(SlowDriver(), [#"{"type":"terminate"}"#])
        XCTAssertNil(error)
        XCTAssertEqual(
            output.first, #"{"name":"slow","protocol":0,"stall_timeout_ms":90000,"type":"initialized"}"#)
    }

    func testDecodesIntegersAsIntegers() throws {
        let action = try JSONDecoder().decode(JSONValue.self, from: Data(#"{"by":2,"x":0.5}"#.utf8))
        XCTAssertEqual(action, ["by": .int(2), "x": .double(0.5)])
        let fast = try JSONValue.decode(from: Data(#"{"by":2,"x":0.5,"ok":true,"n":null,"s":"hi","a":[1,false]}"#.utf8))
        XCTAssertEqual(fast, ["by": .int(2), "x": .double(0.5), "ok": .bool(true), "n": .null, "s": .string("hi"), "a": [.int(1), .bool(false)]])
    }

    func testAcceptsJPEGScreenshotsAndRejectsInvalidJPEG() throws {
        let jpeg = Data([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46])
        let encoded = try JSONEncoder().encode(DriverMessage.state(nil, screenshot: .jpeg(jpeg)))
        XCTAssertEqual(try JSONValue.decode(from: encoded), [
            "type": "state", "state": nil, "settled": true,
            "blobs": [["name": "screenshot", "media_type": "image/jpeg", "bytes": .int(jpeg.count)]],
        ])
        XCTAssertThrowsError(try JSONEncoder().encode(DriverMessage.state(nil, screenshot: .jpeg(Data("not jpeg".utf8)))))
    }

    func testDirectUTF8EncoderRoundTripsEscapesNumbersAndRejectsNonFinite() throws {
        let sample: JSONValue = [
            "path": "windows/0/1",
            "escaped": "a\"b\\c\n\t\r\u{08}\u{0c}\u{01}é🎉",
            "neg": .int(-42),
            "zero": .int(0),
            "big": .int(Int.max),
            "minInt": .int(Int.min),
            "flt": .double(0.25),
            "flag": .bool(false),
            "empty": .null,
            "arr": [.bool(true), .int(7), []],
        ]
        let encoded = try sample.encodeUTF8()
        // Must not escape forward slashes.
        XCTAssertTrue(String(decoding: encoded, as: UTF8.self).contains(#""windows/0/1""#))
        XCTAssertEqual(try JSONValue.decode(from: encoded), sample)
        XCTAssertThrowsError(try JSONValue.double(.nan).encodeUTF8())
        XCTAssertThrowsError(try JSONValue.double(.infinity).encodeUTF8())
    }
}
