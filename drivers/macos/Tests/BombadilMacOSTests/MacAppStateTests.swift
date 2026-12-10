#if os(macOS)
import BombadilDriver
import XCTest

@testable import BombadilMacOS

final class MacAppStateTests: XCTestCase {
    func testTimeoutDoesNotClaimSettled() {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleTimeout = 0
        let driver = MacAppDriver(configuration)
        _ = driver.settledState()
        XCTAssertFalse(driver.stateMetadata.settled)
        XCTAssertNil(driver.stateMetadata.notApplied)
    }

    func testEqualResponsiveReadsAreSettled() {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleInterval = 0.001
        let driver = MacAppDriver(configuration)
        _ = driver.settledState()
        XCTAssertTrue(driver.stateMetadata.settled)
    }

    func testActionOnStoppedAppIsKnownNotApplied() throws {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleInterval = 0.001
        let driver = MacAppDriver(configuration)
        _ = try driver.apply("Escape")
        XCTAssertEqual(driver.stateMetadata.notApplied, "the app is not running")
        XCTAssertTrue(driver.stateMetadata.settled)
    }

    func testMissingElementDoesNotReuseStaleState() throws {
        var configuration = MacAppConfiguration(executable: "/unused")
        configuration.settleInterval = 0.001
        let driver = MacAppDriver(configuration)
        // Seed a synthetic prior settled state with stale windows.
        driver.lastSettledState = [
            "running": true, "pid": 999999, "exit": nil, "actionError": nil,
            "statusItems": [], "windows": [["path": "windows/0", "role": "AXWindow"]],
            "menuBar": [], "truncated": false, "responsive": true,
        ]
        driver.lastSettled = true
        // Without a live running process, `apply` must re-read rather than reuse `lastSettledState`.
        let state = try driver.apply(["Press": ["path": "windows/0/99"]])
        XCTAssertNotNil(driver.stateMetadata.notApplied)
        XCTAssertFalse(driver.canReuseCachedScreenshot)
        if case .object(let fields) = state {
            XCTAssertEqual(fields["running"], .bool(false))
            XCTAssertEqual(fields["windows"], .array([]))
        } else {
            XCTFail("expected state object")
        }
    }

}
#endif
