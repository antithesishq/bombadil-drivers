import type * as Html from "effect/ui/html/Html"
import * as HtmlLocator from "effect/ui/html/testing/HtmlLocator"
import * as Locator from "effect/ui/testing/Locator"
import type * as TestHost from "effect/ui/testing/TestHost"

export type Target =
  | { readonly testId: string }
  | { readonly role: Html.AriaRole; readonly name?: string | undefined }
  | { readonly label: string }
  | { readonly text: string; readonly exact?: boolean | undefined }
  | { readonly index: number }

export type Action =
  | { readonly Click: Target }
  | { readonly TypeText: { readonly target: Target; readonly text: string } }
  | {
    readonly Change: {
      readonly target: Target
      readonly value?: string | undefined
      readonly checked?: boolean | undefined
    }
  }
  | { readonly KeyDown: { readonly target: Target; readonly key: string } }
  | { readonly Press: { readonly key: string } }
  | { readonly Submit: Target }
  | { readonly Focus: Target }
  | { readonly Blur: Target }
  | { readonly AdvanceClock: { readonly ms: number } }
  | { readonly SetOnline: { readonly online: boolean } }
  | { readonly SetVisible: { readonly visible: boolean } }
  | { readonly Dispatch: { readonly instance?: number | undefined; readonly message: unknown } }

export type ParseResult<A> =
  | { readonly ok: true; readonly value: A }
  | { readonly ok: false; readonly reason: string }

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value)

const parseTarget = (raw: unknown): ParseResult<Target> => {
  if (!isRecord(raw)) {
    return { ok: false, reason: "target must be a JSON object" }
  }
  const keys = Object.keys(raw)
  if ("testId" in raw) {
    if (typeof raw.testId !== "string" || keys.some((k) => k !== "testId")) {
      return { ok: false, reason: "testId target requires only a string testId" }
    }
    return { ok: true, value: { testId: raw.testId } }
  }
  if ("role" in raw) {
    if (
      typeof raw.role !== "string" ||
      ("name" in raw && raw.name !== undefined && typeof raw.name !== "string") ||
      keys.some((k) => k !== "role" && k !== "name")
    ) {
      return { ok: false, reason: "role target requires string role and optional string name" }
    }
    return {
      ok: true,
      value: typeof raw.name === "string"
        ? { role: raw.role as Html.AriaRole, name: raw.name }
        : { role: raw.role as Html.AriaRole }
    }
  }
  if ("label" in raw) {
    if (typeof raw.label !== "string" || keys.some((k) => k !== "label")) {
      return { ok: false, reason: "label target requires only a string label" }
    }
    return { ok: true, value: { label: raw.label } }
  }
  if ("text" in raw) {
    if (
      typeof raw.text !== "string" ||
      ("exact" in raw && raw.exact !== undefined && typeof raw.exact !== "boolean") ||
      keys.some((k) => k !== "text" && k !== "exact")
    ) {
      return { ok: false, reason: "text target requires string text and optional boolean exact" }
    }
    return {
      ok: true,
      value: typeof raw.exact === "boolean" ? { text: raw.text, exact: raw.exact } : { text: raw.text }
    }
  }
  if ("index" in raw) {
    if (
      typeof raw.index !== "number" ||
      !Number.isInteger(raw.index) ||
      raw.index < 0 ||
      keys.some((k) => k !== "index")
    ) {
      return { ok: false, reason: "index target requires only a non-negative integer index" }
    }
    return { ok: true, value: { index: raw.index } }
  }
  return { ok: false, reason: "target must specify testId, role, label, text, or index" }
}

export const parseAction = (raw: unknown): ParseResult<Action> => {
  if (!isRecord(raw)) {
    return { ok: false, reason: "action must be a JSON object" }
  }
  const keys = Object.keys(raw)
  if (keys.length !== 1) {
    return { ok: false, reason: "action must have exactly one variant key" }
  }
  const variant = keys[0]!
  const payload = raw[variant]

  switch (variant) {
    case "Click":
    case "Submit":
    case "Focus":
    case "Blur": {
      const target = parseTarget(payload)
      if (!target.ok) return { ok: false, reason: `${variant}: ${target.reason}` }
      return { ok: true, value: { [variant]: target.value } as Action }
    }
    case "TypeText": {
      if (!isRecord(payload) || typeof payload.text !== "string") {
        return { ok: false, reason: "TypeText requires target and string text" }
      }
      if (Object.keys(payload).some((k) => k !== "target" && k !== "text")) {
        return { ok: false, reason: "TypeText contains unexpected fields" }
      }
      const target = parseTarget(payload.target)
      if (!target.ok) return { ok: false, reason: `TypeText: ${target.reason}` }
      return { ok: true, value: { TypeText: { target: target.value, text: payload.text } } }
    }
    case "Change": {
      if (!isRecord(payload)) {
        return { ok: false, reason: "Change requires an object payload" }
      }
      if (Object.keys(payload).some((k) => k !== "target" && k !== "value" && k !== "checked")) {
        return { ok: false, reason: "Change contains unexpected fields" }
      }
      if (payload.value !== undefined && typeof payload.value !== "string") {
        return { ok: false, reason: "Change.value must be a string" }
      }
      if (payload.checked !== undefined && typeof payload.checked !== "boolean") {
        return { ok: false, reason: "Change.checked must be a boolean" }
      }
      if (payload.value === undefined && payload.checked === undefined) {
        return { ok: false, reason: "Change requires value or checked" }
      }
      const target = parseTarget(payload.target)
      if (!target.ok) return { ok: false, reason: `Change: ${target.reason}` }
      return {
        ok: true,
        value: {
          Change: {
            target: target.value,
            ...(payload.value !== undefined ? { value: payload.value } : {}),
            ...(payload.checked !== undefined ? { checked: payload.checked } : {})
          }
        }
      }
    }
    case "KeyDown": {
      if (!isRecord(payload) || typeof payload.key !== "string") {
        return { ok: false, reason: "KeyDown requires target and string key" }
      }
      if (Object.keys(payload).some((k) => k !== "target" && k !== "key")) {
        return { ok: false, reason: "KeyDown contains unexpected fields" }
      }
      const target = parseTarget(payload.target)
      if (!target.ok) return { ok: false, reason: `KeyDown: ${target.reason}` }
      return { ok: true, value: { KeyDown: { target: target.value, key: payload.key } } }
    }
    case "Press": {
      if (
        !isRecord(payload) ||
        typeof payload.key !== "string" ||
        Object.keys(payload).some((k) => k !== "key")
      ) {
        return { ok: false, reason: "Press requires only string key" }
      }
      return { ok: true, value: { Press: { key: payload.key } } }
    }
    case "AdvanceClock": {
      if (
        !isRecord(payload) ||
        typeof payload.ms !== "number" ||
        !Number.isFinite(payload.ms) ||
        payload.ms < 0 ||
        Object.keys(payload).some((k) => k !== "ms")
      ) {
        return { ok: false, reason: "AdvanceClock requires a finite non-negative number ms" }
      }
      return { ok: true, value: { AdvanceClock: { ms: payload.ms } } }
    }
    case "SetOnline": {
      if (
        !isRecord(payload) ||
        typeof payload.online !== "boolean" ||
        Object.keys(payload).some((k) => k !== "online")
      ) {
        return { ok: false, reason: "SetOnline requires only boolean online" }
      }
      return { ok: true, value: { SetOnline: { online: payload.online } } }
    }
    case "SetVisible": {
      if (
        !isRecord(payload) ||
        typeof payload.visible !== "boolean" ||
        Object.keys(payload).some((k) => k !== "visible")
      ) {
        return { ok: false, reason: "SetVisible requires only boolean visible" }
      }
      return { ok: true, value: { SetVisible: { visible: payload.visible } } }
    }
    case "Dispatch": {
      if (!isRecord(payload) || !("message" in payload)) {
        return { ok: false, reason: "Dispatch requires message and optional instance" }
      }
      if (Object.keys(payload).some((k) => k !== "instance" && k !== "message")) {
        return { ok: false, reason: "Dispatch contains unexpected fields" }
      }
      if (
        payload.instance !== undefined &&
        (typeof payload.instance !== "number" || !Number.isInteger(payload.instance) || payload.instance < 0)
      ) {
        return { ok: false, reason: "Dispatch.instance must be a non-negative integer" }
      }
      return {
        ok: true,
        value: {
          Dispatch: {
            ...(payload.instance !== undefined ? { instance: payload.instance } : {}),
            message: payload.message
          }
        }
      }
    }
    default:
      return { ok: false, reason: `unsupported action variant ${variant}` }
  }
}

export const collectElements = (container: TestHost.TestElement): ReadonlyArray<TestHost.TestElement> => {
  const out: Array<TestHost.TestElement> = []
  const visit = (node: TestHost.TestNode) => {
    if (node._tag !== "Element") return
    out.push(node)
    for (const child of node.children) {
      visit(child)
    }
  }
  for (const child of container.children) {
    visit(child)
  }
  return out
}

export const toLocator = (target: Target): Locator.Locator => {
  if ("testId" in target) {
    return Locator.testId(target.testId)
  }
  if ("role" in target) {
    return target.name !== undefined
      ? HtmlLocator.role(target.role, { name: target.name })
      : HtmlLocator.role(target.role)
  }
  if ("label" in target) {
    return HtmlLocator.label(target.label)
  }
  if ("text" in target) {
    return target.exact !== undefined
      ? Locator.text(target.text, { exact: target.exact })
      : Locator.text(target.text)
  }
  return Locator.make(`index(${target.index})`, <N extends Locator.Node>(root: N): ReadonlyArray<N> => {
    const out: Array<N> = []
    const visit = (node: N) => {
      if (node.tag === undefined) return
      out.push(node)
      if (node.children !== undefined) {
        for (const child of node.children) {
          visit(child as N)
        }
      }
    }
    if (root.children !== undefined) {
      for (const child of root.children) {
        visit(child as N)
      }
    }
    const found = out[target.index]
    return found !== undefined ? [found] : []
  })
}
