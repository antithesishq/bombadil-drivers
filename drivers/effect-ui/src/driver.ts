import * as readline from "node:readline"
import type { Readable, Writable } from "node:stream"
import * as Cause from "effect/Cause"
import * as Context from "effect/Context"
import * as Duration from "effect/Duration"
import * as Effect from "effect/Effect"
import * as Exit from "effect/Exit"
import * as Layer from "effect/Layer"
import * as Logger from "effect/Logger"
import * as Schema from "effect/Schema"
import * as Scope from "effect/Scope"
import { TestClock } from "effect/testing"
import type * as Component from "effect/ui/Component"
import type * as View from "effect/ui/View"
import * as HtmlPlay from "effect/ui/html/testing/HtmlPlay"
import * as TestHtmlHost from "effect/ui/html/testing/TestHtmlHost"
import * as TestHost from "effect/ui/testing/TestHost"
import { type Action, parseAction, toLocator } from "./action.ts"
import {
  type Coverage,
  PROTOCOL_VERSION,
  type StateMessage,
  makeMonotonicTimestamp,
  parseRequest,
  writeMessage
} from "./protocol.ts"
import {
  type EffectUiState,
  makeTracker,
  snapshotElements,
  snapshotPending
} from "./snapshot.ts"

export interface DriverOptions<R = never> {
  readonly name: string
  readonly layer?: Layer.Layer<R, any, any> | undefined
  readonly budget?: number | undefined
  readonly logSize?: number | undefined
  readonly flush?: TestHost.Flush | undefined
  readonly allowDispatch?: boolean | undefined
  readonly stallTimeoutMs?: number | undefined
  readonly input?: Readable | undefined
  readonly output?: Writable | undefined
}

export interface Observation {
  readonly state: EffectUiState
  readonly settled: boolean
  readonly coverage: Coverage
}

export interface Session {
  readonly observe: () => Promise<Observation>
  readonly applyAction: (rawAction: unknown) => Promise<{
    readonly observation: Observation
    readonly notApplied?: string | undefined
  }>
  readonly close: () => Promise<void>
}

const formatError = (error: unknown): string => {
  if (error instanceof Error) return error.message
  if (typeof error === "object" && error !== null && "message" in error) {
    const message = (error as { readonly message?: unknown }).message
    if (typeof message === "string") return message
  }
  return String(error)
}

const isStepError = (
  error: unknown
): error is { readonly _tag: "SettleError" | "RootCrashed" | "ChildFailed" | "ProblemsError" } =>
  typeof error === "object" &&
  error !== null &&
  "_tag" in error &&
  (error._tag === "SettleError" ||
    error._tag === "RootCrashed" ||
    error._tag === "ChildFailed" ||
    error._tag === "ProblemsError")

const hasCoverage = (coverage: Coverage): boolean =>
  (coverage.edges !== undefined && coverage.edges.length > 0) ||
  (coverage.blocks !== undefined && coverage.blocks.length > 0)

export const createSession = async <
  Name extends string,
  Props,
  Model,
  Msg,
  Events,
  R,
  V extends View.Elements,
  RP = never
>(
  component: Component.Members<Name, Props, Model, Msg, Events, R, V, any>,
  props: Component.PropsInput<Props, never, RP>,
  options?: Pick<DriverOptions<R | RP>, "layer" | "budget" | "logSize" | "flush" | "allowDispatch">
): Promise<Session> => {
  const scope = Scope.makeUnsafe()
  const tracker = makeTracker(options?.logSize !== undefined ? { logSize: options.logSize } : undefined)
  const allowDispatch = options?.allowDispatch ?? false

  const testHostOptions: {
    readonly budget?: number | undefined
    readonly logSize?: number | undefined
    readonly flush?: TestHost.Flush | undefined
  } = {
    ...(options?.budget !== undefined ? { budget: options.budget } : {}),
    ...(options?.logSize !== undefined ? { logSize: options.logSize } : {}),
    ...(options?.flush !== undefined ? { flush: options.flush } : {})
  }

  const stderrLogger = Logger.make((logOptions) => {
    process.stderr.write(`${Logger.formatLogFmt.log(logOptions)}\n`)
  })

  const baseLayer = Layer.mergeAll(
    Logger.layer([stderrLogger]),
    TestHost.layer(testHostOptions),
    TestHtmlHost.layer(),
    TestClock.layer()
  )
  const fullLayer = options?.layer !== undefined
    ? Layer.provideMerge(options.layer, baseLayer)
    : baseLayer

  const context = await Effect.runPromise(
    Layer.buildWithScope(fullLayer as Layer.Layer<any, any, never>, scope)
  )

  const runInContext = <A, E>(effect: Effect.Effect<A, E, any>): Promise<Exit.Exit<A, E>> =>
    Effect.runPromiseExit(
      effect.pipe(
        Effect.provide(context),
        Effect.provideService(Scope.Scope, scope)
      )
    )

  const mountExit = await runInContext(HtmlPlay.make(component as any, props as any))
  if (Exit.isFailure(mountExit)) {
    await Effect.runPromise(Scope.close(scope, Exit.void))
    throw new Error(`failed to mount component: ${Cause.pretty(mountExit.cause)}`)
  }
  const play = mountExit.value
  const rootComponentName = play.root.path.replace(/^\//, "")
  const hostService = Context.get(context, TestHost.TestHost)
  const htmlHostService = Context.get(context, TestHtmlHost.TestHtmlHost)

  const settleAndTrack = async (): Promise<boolean> => {
    const exit = await runInContext(TestHost.settle)
    if (Exit.isSuccess(exit)) {
      return true
    }
    const err = Cause.squash(exit.cause)
    if (isStepError(err)) {
      if (err._tag === "SettleError") {
        return false
      }
      tracker.recordRuntimeFailure({
        seq: null,
        kind: err._tag,
        path: play.root.path,
        component: rootComponentName,
        in: null,
        message: formatError(err)
      })
      return true
    }
    tracker.recordRuntimeFailure({
      seq: null,
      kind: "RuntimeError",
      path: play.root.path,
      component: rootComponentName,
      in: null,
      message: Cause.pretty(exit.cause)
    })
    return true
  }

  const capture = (settled: boolean): Observation => {
    const coverage = tracker.ingest(play.root.log())
    const { elements, focusedIndex } = snapshotElements(
      play.root.container,
      htmlHostService.activeElement()
    )
    const state: EffectUiState = {
      elements,
      instances: tracker.instances(play.root.session),
      pending: snapshotPending(hostService.pending()),
      failures: tracker.failures(),
      text: play.root.text(),
      focusedIndex,
      lastSeq: tracker.lastSeq(),
      entryCount: tracker.entryCount()
    }
    return { state, settled, coverage }
  }

  const runInteraction = async (
    step: Effect.Effect<void, any, any>
  ): Promise<{ readonly settled: boolean; readonly notApplied?: string | undefined }> => {
    const beforeLogLen = play.root.log().length
    const exit = await runInContext(step)
    if (Exit.isSuccess(exit)) {
      if (play.root.log().length === beforeLogLen) {
        // Acknowledge interactions that produced no message so HtmlPlay stays ready.
        await runInContext(play.expectIgnored())
      }
      return { settled: true }
    }
    const err = Cause.squash(exit.cause)
    if (isStepError(err)) {
      if (err._tag === "SettleError") {
        return { settled: false }
      }
      tracker.recordRuntimeFailure({
        seq: null,
        kind: err._tag,
        path: play.root.path,
        component: rootComponentName,
        in: null,
        message: formatError(err)
      })
      return { settled: true }
    }
    return { settled: true, notApplied: formatError(err) }
  }

  const executeAction = async (
    action: Action
  ): Promise<{ readonly settled: boolean; readonly notApplied?: string | undefined }> => {
    if ("Click" in action) {
      return runInteraction(play.click(toLocator(action.Click)))
    }
    if ("TypeText" in action) {
      return runInteraction(play.type(toLocator(action.TypeText.target), action.TypeText.text))
    }
    if ("Change" in action) {
      const payload = action.Change.checked !== undefined
        ? {
          ...(action.Change.value !== undefined ? { value: action.Change.value } : {}),
          checked: action.Change.checked
        }
        : action.Change.value!
      return runInteraction(play.change(toLocator(action.Change.target), payload))
    }
    if ("KeyDown" in action) {
      return runInteraction(play.keydown(toLocator(action.KeyDown.target), action.KeyDown.key))
    }
    if ("Press" in action) {
      return runInteraction(play.press(action.Press.key))
    }
    if ("Submit" in action) {
      return runInteraction(play.submit(toLocator(action.Submit)))
    }
    if ("Focus" in action) {
      return runInteraction(play.focus(toLocator(action.Focus)))
    }
    if ("Blur" in action) {
      return runInteraction(play.blur(toLocator(action.Blur)))
    }
    if ("AdvanceClock" in action) {
      const exit = await runInContext(TestClock.adjust(Duration.millis(action.AdvanceClock.ms)))
      if (Exit.isFailure(exit)) {
        return { settled: true, notApplied: Cause.pretty(exit.cause) }
      }
      const settled = await settleAndTrack()
      return { settled }
    }
    if ("SetOnline" in action) {
      const exit = await runInContext(TestHost.setOnline(action.SetOnline.online))
      if (Exit.isFailure(exit)) {
        return { settled: true, notApplied: Cause.pretty(exit.cause) }
      }
      const settled = await settleAndTrack()
      return { settled }
    }
    if ("SetVisible" in action) {
      const exit = await runInContext(TestHost.setVisible(action.SetVisible.visible))
      if (Exit.isFailure(exit)) {
        return { settled: true, notApplied: Cause.pretty(exit.cause) }
      }
      const settled = await settleAndTrack()
      return { settled }
    }
    if (!allowDispatch) {
      return { settled: true, notApplied: "Dispatch action is disabled (enable allowDispatch)" }
    }
    const targetId = action.Dispatch.instance ??
      tracker.instances(play.root.session).find((inst) => inst.path === play.root.path && inst.mounted)?.instance
    if (targetId === undefined) {
      return { settled: true, notApplied: "no mounted target instance for Dispatch" }
    }
    const controlled = play.root.instance(targetId)
    if (controlled === undefined) {
      return { settled: true, notApplied: `no mounted instance with id ${targetId}` }
    }
    const decoded = Schema.decodeUnknownExit(controlled.message as Schema.Decoder<unknown>)(
      action.Dispatch.message
    )
    if (Exit.isFailure(decoded)) {
      return {
        settled: true,
        notApplied: `dispatch rejected: ${Cause.pretty(decoded.cause)}`
      }
    }
    const dispatchExit = await runInContext(controlled.dispatch(decoded.value))
    if (Exit.isFailure(dispatchExit)) {
      return {
        settled: true,
        notApplied: `dispatch rejected: ${Cause.pretty(dispatchExit.cause)}`
      }
    }
    if (
      dispatchExit.value._tag === "Ignored" &&
      dispatchExit.value.reason !== "unchanged"
    ) {
      return {
        settled: true,
        notApplied: `dispatch ignored (${dispatchExit.value.reason})`
      }
    }
    const settled = await settleAndTrack()
    return { settled }
  }

  let closed = false

  return {
    observe: async () => {
      const settled = await settleAndTrack()
      return capture(settled)
    },
    applyAction: async (rawAction) => {
      const parsed = parseAction(rawAction)
      if (!parsed.ok) {
        const settled = await settleAndTrack()
        return { observation: capture(settled), notApplied: parsed.reason }
      }
      const result = await executeAction(parsed.value)
      return {
        observation: capture(result.settled),
        ...(result.notApplied !== undefined ? { notApplied: result.notApplied } : {})
      }
    },
    close: async () => {
      if (closed) return
      closed = true
      await Effect.runPromise(Scope.close(scope, Exit.fail("driver-closed")))
    }
  }
}

export const run = async <
  Name extends string,
  Props,
  Model,
  Msg,
  Events,
  R,
  V extends View.Elements,
  RP = never
>(
  component: Component.Members<Name, Props, Model, Msg, Events, R, V, any>,
  props: Component.PropsInput<Props, never, RP>,
  options: DriverOptions<R | RP>
): Promise<void> => {
  const input = options.input ?? process.stdin
  const output = options.output ?? process.stdout
  const timestamp = makeMonotonicTimestamp()
  let session: Session | undefined

  const sendState = async (observation: Observation, notApplied?: string): Promise<void> => {
    const message: StateMessage<EffectUiState> = {
      type: "state",
      state: observation.state,
      ...(observation.settled ? {} : { settled: false }),
      ...(notApplied !== undefined ? { not_applied: notApplied } : {}),
      timestamp_us: timestamp.next(),
      ...(hasCoverage(observation.coverage) ? { coverage: observation.coverage } : {})
    }
    await writeMessage(output, message)
  }

  try {
    session = await createSession(component, props, options)
    await writeMessage(output, {
      type: "initialized",
      protocol: PROTOCOL_VERSION,
      name: options.name,
      ...(options.stallTimeoutMs !== undefined ? { stall_timeout_ms: options.stallTimeoutMs } : {})
    })
    await sendState(await session.observe())

    const lines = readline.createInterface({ input, crlfDelay: Infinity })
    try {
      for await (const line of lines) {
        if (line.trim().length === 0) continue
        const request = parseRequest(line)
        if (request.type === "terminate") {
          return
        }
        const result = await session.applyAction(request.action)
        await sendState(result.observation, result.notApplied)
      }
    } finally {
      lines.close()
    }
  } catch (error) {
    try {
      await writeMessage(output, { type: "error", message: formatError(error) })
    } catch {
      // Output stream may already be closed.
    }
    throw error
  } finally {
    if (session !== undefined) {
      await session.close()
    }
  }
}
