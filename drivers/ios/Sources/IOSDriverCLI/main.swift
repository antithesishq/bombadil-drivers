import BombadilDriver
import BombadilIOS
import Foundation

let usage = """
    usage: bombadil-ios --bundle-id <installed app bundle ID> [options]

    Uses a dedicated WebDriverAgent runner; the target app is unmodified.
      --wda-url URL          WebDriverAgent endpoint (http://127.0.0.1:8100)
      --mjpeg-url URL        WDA MJPEG screencast endpoint (default: WDA host port 9100)
      --bundle-id ID         installed target application
      --arg VALUE            launch argument passed to the target app (repeatable)
      --env KEY=VALUE        launch environment variable for the target app (repeatable)
      --source-format FMT    WDA hierarchy format: json (default) or xml (xml emits isHittable)
      --max-depth N          WDA snapshotMaxDepth limit (50)
      --hang-threshold-ms N  main-thread hang threshold / WDA accessibilityDeadline ms (5000; 0 = disabled)
      --settle-timeout-ms N  observed-tree stability limit (3000; 0 = one snapshot)
      --settle-interval-ms N interval between tree reads / MJPEG quiet window (30)
      --request-timeout-ms N HTTP request deadline (30000)
      --stall-timeout-ms N   Bombadil response timeout (90000)
      --exclude-attributes LIST omit comma-separated visible,accessible,nativeAccessibilityElement,customActions,hittable,focused,traits,nativeFrame,frame,enabled,placeholderValue,minValue,maxValue (customActions excluded by default; hittable applies to --source-format xml)
      --include-custom-actions  include customActions in WDA page source snapshots
      --simulator-hid        opt-in direct SimulatorKit IndigoHID input for coordinate Tap/LongPress/Drag/Swipe (default: off)
      --no-simulator-hid     disable SimulatorKit IndigoHID and use WDA HTTP for all gestures (default)
      --simulator-udid UUID  target Simulator UDID for IndigoHID input and Simulator OS oracles
      --auto-dismiss-alerts [accept|dismiss] configure WDA defaultAlertAction for system alerts
      --screenshots          include device screenshots (may show system UI)
      --profile              log HTTP, HID, and action timings to stderr
    """

func fail(_ message: String) -> Never {
    FileHandle.standardError.write(Data("bombadil-ios: \(message)\n".utf8))
    exit(2)
}

let rawArgs = Array(CommandLine.arguments.dropFirst())
let configuration: IOSConfiguration
do {
    configuration = try IOSConfiguration.parseCLIArguments(rawArgs)
} catch IOSCLIParseError.helpRequested {
    print(usage)
    exit(0)
} catch {
    fail("\(error)\n\(usage)")
}

do {
    try runDriver(IOSDriver(configuration))
} catch {
    FileHandle.standardError.write(Data("bombadil-ios: \(error)\n".utf8))
    exit(1)
}
