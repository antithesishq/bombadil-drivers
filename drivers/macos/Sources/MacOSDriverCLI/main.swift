// bombadil-macos: a Bombadil external driver for any macOS app,
// built on the Accessibility API. See `MacAppDriver` and the README.
import Darwin
import Foundation
#if os(macOS)
import BombadilDriver
import BombadilMacOS
#endif

func writeStderr(_ message: String) {
    let bytes = Array(message.utf8)
    bytes.withUnsafeBytes { raw in
        guard let base = raw.baseAddress else { return }
        var offset = 0
        while offset < raw.count {
            let written = Darwin.write(STDERR_FILENO, base.advanced(by: offset), raw.count - offset)
            if written < 0 {
                if errno == EINTR { continue }
                return
            }
            if written == 0 { return }
            offset += written
        }
    }
}

func fail(_ message: String) -> Never {
    writeStderr("bombadil-macos: \(message)\n")
    exit(2)
}

#if os(macOS)

// Ignore SIGPIPE so a closed stdout pipe returns EPIPE to `runDriver` and
// runs `defer { driver.stop() }` instead of terminating and leaking the app.
signal(SIGPIPE, SIG_IGN)

let configuration: MacAppConfiguration
do {
    configuration = try MacAppConfiguration.parseCLIArguments(Array(CommandLine.arguments.dropFirst()))
} catch MacAppCLIParseError.helpRequested {
    print(MacAppConfiguration.cliUsage)
    exit(0)
} catch MacAppCLIParseError.checkAccessRequested {
    do {
        try MacAppDriver.requireAccessibility()
        print("Accessibility access granted")
        if MacAppDriver.hasScreenCapturePermission() {
            print("Screen Recording access granted")
        } else {
            writeStderr(
                "bombadil-macos: warning: Screen Recording access not granted; window screenshots will be omitted "
                + "(allow in System Settings > Privacy & Security > Screen Recording)\n"
            )
        }
        exit(0)
    } catch {
        fail("\(error)")
    }
} catch let error as MacAppCLIParseError {
    fail("\(error)\n\(MacAppConfiguration.cliUsage)")
} catch {
    fail("\(error)")
}

// Stop the app cleanly (SIGTERM -> SIGKILL fallback) when the driver is told
// to stop rather than leaving an orphan GUI process running.
var signalSources: [DispatchSourceSignal] = []
for signalNumber in [SIGTERM, SIGINT, SIGHUP] {
    signal(signalNumber, SIG_IGN)
    let source = DispatchSource.makeSignalSource(signal: signalNumber, queue: .global())
    source.setEventHandler {
        MacAppDriver.terminateLaunchedProcess(graceMs: 1500)
        exit(1)
    }
    source.resume()
    signalSources.append(source)
}

do {
    try runDriver(MacAppDriver(configuration))
} catch {
    writeStderr("bombadil-macos: \(error)\n")
    exit(1)
}
#else
fail("this driver needs macOS")
#endif
