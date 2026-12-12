import { Schema } from "effect"
import { UiSchema } from "effect/ui"
import { Html } from "effect/ui/html"
import { run } from "../src/index.ts"

const CounterModel = Schema.Struct({
  count: Schema.Number
})

export const CounterMessage = UiSchema.TaggedEnum({
  Incremented: {},
  Decremented: {},
  Reset: {}
})

export const Counter = Html.component({
  name: "Counter",
  model: CounterModel,
  message: CounterMessage
}).make({
  init: () => ({ count: 0 }),
  update: {
    Incremented: ($) => $.evolve({ count: (n) => n + 1 }),
    Decremented: ($) => $.evolve({ count: (n) => Math.max(0, n - 1) }),
    Reset: ($) => $.evolve({ count: 0 })
  },
  view: (h, model) =>
    h.main(
      h.p.attr("data-testid", "count").children(`Count: ${model.count}`),
      h.button
        .attr("data-testid", "increment")
        .on("click", CounterMessage.Incremented())
        .children("Increment"),
      h.button
        .attr("data-testid", "decrement")
        .on("click", CounterMessage.Decremented())
        .children("Decrement"),
      h.button
        .attr("data-testid", "reset")
        .on("click", CounterMessage.Reset())
        .children("Reset")
    )
})

const isEntrypoint =
  process.argv[1] !== undefined &&
  import.meta.url.endsWith(process.argv[1].replace(/\\/g, "/"))

if (isEntrypoint) {
  run(Counter, {}, { name: "effect-ui-counter" }).catch((error) => {
    process.stderr.write(`${error instanceof Error ? error.stack ?? error.message : String(error)}\n`)
    process.exitCode = 1
  })
}
