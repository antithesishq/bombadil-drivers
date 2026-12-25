import { spawn } from "node:child_process"
import { fileURLToPath } from "node:url"
import * as readline from "node:readline"
import { Effect, Redacted, Schema } from "effect"
import { Command, UiSchema } from "effect/ui"
import { Html } from "effect/ui/html"
import { describe, expect, it } from "vitest"
import { Counter } from "../examples/counter.ts"
import { createSession } from "../src/index.ts"

const counterScriptPath = fileURLToPath(new URL("../examples/counter.ts", import.meta.url))

describe("effect-ui Bombadil driver", () => {
  it("observes elements, models, coverage, and applies Click actions", async () => {
    const session = await createSession(Counter, {})
    try {
      const initial = await session.observe()
      expect(initial.settled).toBe(true)
      expect(initial.state.failures).toEqual([])
      expect(initial.state.elements.find((e) => e.testId === "count")?.text).toBe("Count: 0")
      expect(initial.state.instances).toHaveLength(1)
      expect(initial.state.instances[0]?.path).toBe("/Counter")
      expect(initial.state.instances[0]?.model).toEqual({ count: 0 })
      expect(initial.coverage.blocks?.length ?? 0).toBeGreaterThan(0)

      const step1 = await session.applyAction({ Click: { testId: "increment" } })
      expect(step1.notApplied).toBeUndefined()
      expect(step1.observation.state.elements.find((e) => e.testId === "count")?.text).toBe("Count: 1")
      expect(step1.observation.state.instances[0]?.model).toEqual({ count: 1 })
      expect(step1.observation.coverage.edges?.length ?? 0).toBeGreaterThan(0)

      const step2 = await session.applyAction({ Click: { role: "button", name: "Increment" } })
      expect(step2.notApplied).toBeUndefined()
      expect(step2.observation.state.instances[0]?.model).toEqual({ count: 2 })

      const resetIndex = step2.observation.state.elements.find((e) => e.testId === "reset")?.index
      expect(resetIndex).toBeTypeOf("number")
      const step3 = await session.applyAction({ Click: { index: resetIndex! } })
      expect(step3.notApplied).toBeUndefined()
      expect(step3.observation.state.instances[0]?.model).toEqual({ count: 0 })
    } finally {
      await session.close()
    }
  })

  it("reports not_applied for invalid or missing actions without breaking the session", async () => {
    const session = await createSession(Counter, {})
    try {
      await session.observe()

      const missing = await session.applyAction({ Click: { testId: "does-not-exist" } })
      expect(missing.notApplied).toBeTypeOf("string")
      expect(missing.observation.settled).toBe(true)

      const unknown = await session.applyAction({ UnknownOp: {} })
      expect(unknown.notApplied).toContain("unsupported action variant")

      const stillWorks = await session.applyAction({ Click: { testId: "increment" } })
      expect(stillWorks.notApplied).toBeUndefined()
      expect(stillWorks.observation.state.instances[0]?.model).toEqual({ count: 1 })
    } finally {
      await session.close()
    }
  })

  it("handles inputs, async Commands with TestClock, and redacts Schema.Redacted fields", async () => {
    const Msg = UiSchema.TaggedEnum({
      Typed: { text: Schema.String },
      Submitted: {},
      Saved: { value: Schema.String }
    })

    class SaveDelayed extends Command.Service<SaveDelayed>()("test/SaveDelayed", {
      args: { value: Schema.String },
      success: Msg
    }) {
      static readonly layer = this.toLayer(({ value }) =>
        Effect.sleep("500 millis").pipe(Effect.as(Msg.Saved({ value })))
      )
    }

    const Form = Html.component({
      name: "SecretForm",
      model: Schema.Struct({
        draft: Schema.String,
        saved: Schema.NullOr(Schema.String),
        secret: Schema.Redacted(Schema.String)
      }),
      message: Msg
    }).make({
      init: () => ({
        draft: "",
        saved: null,
        secret: Redacted.make("top-secret-token")
      }),
      update: {
        Typed: ($, { text }) => $.evolve({ draft: text }),
        Submitted: ($) => $.run(SaveDelayed.make({ value: $.model.draft })),
        Saved: ($, { value }) => $.evolve({ saved: value })
      },
      view: (h, model) =>
        h.div(
          h.input
            .attr("data-testid", "field")
            .prop("value", model.draft)
            .on("input", (event) => Msg.Typed({ text: event.value })),
          h.button
            .attr("data-testid", "save")
            .on("click", Msg.Submitted())
            .children("Save"),
          h.p.attr("data-testid", "saved").children(model.saved ?? "none")
        )
    })

    const session = await createSession(Form, {}, { layer: SaveDelayed.layer })
    try {
      const init = await session.observe()
      const model = init.state.instances[0]?.model as Record<string, unknown>
      expect(model.secret).toEqual({ "~redacted": true })
      expect(JSON.stringify(init.state)).not.toContain("top-secret-token")

      const typed = await session.applyAction({
        TypeText: { target: { testId: "field" }, text: "hello" }
      })
      expect(typed.notApplied).toBeUndefined()

      const submitted = await session.applyAction({ Click: { testId: "save" } })
      expect(submitted.notApplied).toBeUndefined()
      expect(submitted.observation.state.pending).toHaveLength(1)
      expect(submitted.observation.state.elements.find((e) => e.testId === "saved")?.text).toBe("none")

      const advanced = await session.applyAction({ AdvanceClock: { ms: 500 } })
      expect(advanced.notApplied).toBeUndefined()
      expect(advanced.observation.state.pending).toHaveLength(0)
      expect(advanced.observation.state.elements.find((e) => e.testId === "saved")?.text).toBe("hello")
    } finally {
      await session.close()
    }
  })

  it("gates Dispatch behind allowDispatch and validates schemas", async () => {
    const blocked = await createSession(Counter, {})
    try {
      await blocked.observe()
      const res = await blocked.applyAction({ Dispatch: { message: { _tag: "Incremented" } } })
      expect(res.notApplied).toContain("disabled")
    } finally {
      await blocked.close()
    }

    const enabled = await createSession(Counter, {}, { allowDispatch: true })
    try {
      const init = await enabled.observe()
      const rootId = init.state.instances[0]?.instance
      expect(rootId).toBeTypeOf("number")

      const ok = await enabled.applyAction({
        Dispatch: { instance: rootId!, message: { _tag: "Incremented" } }
      })
      expect(ok.notApplied).toBeUndefined()
      expect(ok.observation.state.instances[0]?.model).toEqual({ count: 1 })

      const bad = await enabled.applyAction({
        Dispatch: { instance: rootId!, message: { _tag: "Bogus" } }
      })
      expect(bad.notApplied).toContain("dispatch rejected")
    } finally {
      await enabled.close()
    }
  })

  it("captures update failures in state.failures and closes cleanly", async () => {
    const Msg = UiSchema.TaggedEnum({ Explode: {} })
    const Crashing = Html.component({
      name: "Crashing",
      model: Schema.Number,
      message: Msg
    }).make({
      init: () => 0,
      update: {
        Explode: () => {
          throw new Error("boom in update")
        }
      },
      view: (h, n) =>
        h.button.attr("data-testid", "boom").on("click", Msg.Explode()).children(String(n))
    })

    const session = await createSession(Crashing, {})
    try {
      await session.observe()
      const res = await session.applyAction({ Click: { testId: "boom" } })
      expect(res.notApplied).toBeUndefined()
      expect(res.observation.state.failures.length).toBeGreaterThan(0)
      expect(res.observation.state.failures.some((f) => f.message.includes("boom in update"))).toBe(true)
    } finally {
      await session.close()
    }
  })

  it("speaks Bombadil version-0 JSONL RPC over stdio", async () => {
    const child = spawn(process.execPath, [counterScriptPath], {
      stdio: ["pipe", "pipe", "pipe"]
    })

    const lines = readline.createInterface({ input: child.stdout, crlfDelay: Infinity })
    const iterator = lines[Symbol.asyncIterator]()
    const nextMessage = async (): Promise<Record<string, unknown>> => {
      const next = await iterator.next()
      if (next.done) throw new Error("unexpected EOF from driver")
      return JSON.parse(next.value) as Record<string, unknown>
    }

    try {
      const initialized = await nextMessage()
      expect(initialized).toEqual({
        type: "initialized",
        protocol: 0,
        name: "effect-ui-counter"
      })

      const state0 = await nextMessage()
      expect(state0.type).toBe("state")
      expect(typeof state0.timestamp_us).toBe("number")
      const ts0 = state0.timestamp_us as number

      child.stdin.write(JSON.stringify({ type: "apply_action", action: { Click: { testId: "increment" } } }) + "\n")
      const state1 = await nextMessage()
      expect(state1.type).toBe("state")
      expect(state1.not_applied).toBeUndefined()
      expect(state1.timestamp_us as number).toBeGreaterThanOrEqual(ts0)
      expect((state1.state as { instances: Array<{ model: { count: number } }> }).instances[0]?.model.count).toBe(1)

      child.stdin.write(JSON.stringify({ type: "apply_action", action: { Click: { testId: "missing" } } }) + "\n")
      const state2 = await nextMessage()
      expect(state2.type).toBe("state")
      expect(typeof state2.not_applied).toBe("string")
      expect(state2.timestamp_us as number).toBeGreaterThanOrEqual(state1.timestamp_us as number)

      child.stdin.write(JSON.stringify({ type: "terminate" }) + "\n")
      child.stdin.end()

      const exitCode = await new Promise<number | null>((resolve) => {
        child.once("exit", resolve)
      })
      expect(exitCode).toBe(0)
    } finally {
      lines.close()
      child.kill()
    }
  })

  it("emits an error message on malformed RPC requests", async () => {
    const child = spawn(process.execPath, [counterScriptPath], {
      stdio: ["pipe", "pipe", "pipe"]
    })

    const lines = readline.createInterface({ input: child.stdout, crlfDelay: Infinity })
    const iterator = lines[Symbol.asyncIterator]()
    const nextMessage = async (): Promise<Record<string, unknown>> => {
      const next = await iterator.next()
      if (next.done) throw new Error("unexpected EOF from driver")
      return JSON.parse(next.value) as Record<string, unknown>
    }

    try {
      await nextMessage() // initialized
      await nextMessage() // initial state

      child.stdin.write("not json\n")
      const errorMsg = await nextMessage()
      expect(errorMsg.type).toBe("error")
      expect(typeof errorMsg.message).toBe("string")

      const exitCode = await new Promise<number | null>((resolve) => {
        child.once("exit", resolve)
      })
      expect(exitCode).not.toBe(0)
    } finally {
      lines.close()
      child.kill()
    }
  })
})
