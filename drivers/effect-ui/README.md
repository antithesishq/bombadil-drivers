# Effect UI

A grey-box [Bombadil](https://github.com/antithesishq/bombadil) driver for
[Effect UI](https://github.com/Effect-TS/effect) (`effect/ui`) apps. It runs a
component tree headlessly on `TestHost` and `TestHtmlHost`, drives user actions
through `HtmlPlay`, reads the live `MessageLog` via `@effect/ui-devtools`'s
`Inspector`, and speaks Bombadil's version-0 JSONL RPC protocol over stdio.

No browser or desktop session is required.

Start with the [counter](examples/counter.ts) example and its
[specification](examples/counter.spec.ts), or [`run`](src/driver.ts) for the
library API.

## Run

Requires Node.js 22.6+ (tested on Node 24) and pnpm:

```sh
pnpm --dir drivers/effect-ui install
"$BOMBADIL" external test --exit-on-violation --time-limit 10s \
  --specification drivers/effect-ui/examples/counter.spec.ts \
  -- node drivers/effect-ui/examples/counter.ts
```

The [specification](examples/counter.spec.ts) checks that no `effect/ui`
failures occur, that the rendered DOM matches the `Counter` Model, and
deliberately fails at count four to demonstrate violation, shrinking, and
replay.

## Use in your app

Import `run` from `drivers/effect-ui/src/index.ts` in a test entrypoint, and
pass your root component, initial props, and any app `Layer`s:

```ts
import { run } from "../src/index.ts"
import { App, AppLayer } from "./App.ts"

await run(App, {}, {
  name: "my-effect-ui-app",
  layer: AppLayer
})
```

Keep stdout reserved for the JSONL protocol; send app logs to stderr. Provide
`TestHost`-compatible service layers so `TestHost.settle` and `TestClock`
control all background work deterministically.

## Input and observations

Actions use externally tagged JSON:

- `{"Click": <Target>}`
- `{"TypeText": {"target": <Target>, "text": "..."}}`
- `{"Change": {"target": <Target>, "value": "...", "checked": true}}`
- `{"KeyDown": {"target": <Target>, "key": "Enter"}}`
- `{"Press": {"key": "Escape"}}`
- `{"Submit": <Target>}`
- `{"Focus": <Target>}` / `{"Blur": <Target>}`
- `{"AdvanceClock": {"ms": 500}}` (advances `TestClock`)
- `{"SetOnline": {"online": false}}` / `{"SetVisible": {"visible": false}}`
- `{"Dispatch": {"instance": 1, "message": {...}}}` (disabled unless `allowDispatch: true`)

A `<Target>` selects one element by `{ "testId": "..." }`,
`{ "role": "button", "name": "..." }`, `{ "label": "..." }`,
`{ "text": "...", "exact": true }`, or `{ "index": 0 }` (document-order index
from `state.elements`).

Each observation includes:

- `elements`: rendered element tree with index, parent, tag, ARIA role,
  accessible name, `data-testid`, text, value, checked, disabled, hidden,
  focused, interactive flag, event handler names, and attributes
- `instances`: mounted component instances from `Inspector.Session` with Wire-
  encoded `model` and `props` (`Schema.Redacted` fields stay redacted as
  `{"~redacted": true}`) and Command run summaries
- `pending`: in-flight Commands, query fetches, and lazy loads
- `failures`: `Failed`, `LayerFailed`, `CommandDropped`, and host runtime
  errors
- `coverage`: incremental 32-bit `edges` and `blocks` derived from `MessageLog`
  component message transitions

## Settling

Each action settles via `TestHost.settle`. If `SettleError` triggers (scheduler
budget exhausted), the driver reports `settled: false`. Actions that cannot be
applied (missing or ambiguous target, disabled/inert control, invalid payload,
or rejected schema dispatch) report `not_applied` on the next state instead of
ending the session.

Headless runs exercise `effect/ui` logic, Commands, Subscriptions, routing,
focus, and `TestHtmlHost`, not browser layout, CSS, or native OS input. For
real-browser Bombadil integration with `@effect/ui-devtools`, see
[Effect-TS/effect#11851](https://github.com/Effect-TS/effect/issues/11851).

## Development

```sh
pnpm --dir drivers/effect-ui typecheck
pnpm --dir drivers/effect-ui test
```
