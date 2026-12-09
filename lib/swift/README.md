# Swift RPC SDK

Swift RPC library for [Bombadil](https://github.com/antithesishq/bombadil).
Shared by platform drivers and usable by instrumented framework drivers.
It has no dependency on SwiftUI, Accessibility, or XCTest.

Implement `BombadilDriver` and call `runDriver` to exchange protocol messages
over stdin/stdout. States and actions are driver-specific JSON values.
Each stdout message is a JSON line. If a state includes a screenshot,
`blobs` declares `[{"name":"screenshot","media_type":"image/png","bytes":N}]`
and the raw PNG bytes follow immediately after the newline. The next message
follows the PNG with no separator.
Screenshots must start with the PNG signature and be at most 256 MiB.
The library writes each complete frame through one binary writer; custom
`write` callbacks must preserve the bytes and flush after the complete frame.
Send logs to stderr, never stdout.

See the [driver library](Sources/BombadilDriver/Driver.swift),
[counter example](Examples/CounterExample/main.swift), and
[specification](Examples/counter.spec.ts). Build and test with `swift build`
and `swift test` from this directory.
