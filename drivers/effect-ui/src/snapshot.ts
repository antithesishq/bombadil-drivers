import { Inspector } from "@effect/ui-devtools"
import * as MessageLog from "effect/ui/MessageLog"
import * as HtmlLocator from "effect/ui/html/testing/HtmlLocator"
import * as Locator from "effect/ui/testing/Locator"
import type * as TestHost from "effect/ui/testing/TestHost"
import type { Coverage } from "./protocol.ts"

export interface ElementSnapshot {
  readonly index: number
  readonly parent: number | null
  readonly tag: string
  readonly role: string | null
  readonly name: string
  readonly testId: string | null
  readonly text: string
  readonly value: string | null
  readonly checked: boolean | null
  readonly disabled: boolean
  readonly hidden: boolean
  readonly focused: boolean
  readonly interactive: boolean
  readonly events: ReadonlyArray<string>
  readonly attrs: Readonly<Record<string, string>>
}

export interface InstanceSnapshot {
  readonly instance: number
  readonly path: string
  readonly component: string
  readonly parent: number | null
  readonly mounted: boolean
  readonly model: unknown
  readonly props: unknown
  readonly waiting: number
  readonly running: number
  readonly ended: ReadonlyArray<{ readonly reason: string; readonly count: number }>
}

export interface PendingSnapshot {
  readonly kind: "Command" | "Fetch" | "Load"
  readonly path: string
  readonly name: string
  readonly status: string
}

export interface FailureSnapshot {
  readonly seq: number | null
  readonly kind: string
  readonly path: string | null
  readonly component: string | null
  readonly in: string | null
  readonly message: string
}

export interface EffectUiState {
  readonly elements: ReadonlyArray<ElementSnapshot>
  readonly instances: ReadonlyArray<InstanceSnapshot>
  readonly pending: ReadonlyArray<PendingSnapshot>
  readonly failures: ReadonlyArray<FailureSnapshot>
  readonly text: string
  readonly focusedIndex: number | null
  readonly lastSeq: number
  readonly entryCount: number
}

const INTERACTIVE_ROLES = new Set([
  "button",
  "checkbox",
  "combobox",
  "link",
  "listbox",
  "menuitem",
  "menuitemcheckbox",
  "menuitemradio",
  "option",
  "radio",
  "searchbox",
  "slider",
  "spinbutton",
  "switch",
  "tab",
  "textbox"
])

const isDisabled = (element: TestHost.TestElement): boolean =>
  "disabled" in element.attrs ||
  element.props.disabled === true ||
  element.attrs["aria-disabled"] === "true"

const isHidden = (element: TestHost.TestElement): boolean =>
  "hidden" in element.attrs ||
  element.props.hidden === true ||
  element.attrs["aria-hidden"] === "true"

export const snapshotElements = (
  container: TestHost.TestElement,
  activeElement: TestHost.TestElement | undefined
): { readonly elements: ReadonlyArray<ElementSnapshot>; readonly focusedIndex: number | null } => {
  const elements: Array<ElementSnapshot> = []
  let focusedIndex: number | null = null

  const visit = (node: TestHost.TestNode, parentIndex: number | null) => {
    if (node._tag !== "Element") return
    const index = elements.length
    const focused = activeElement === node
    if (focused) {
      focusedIndex = index
    }
    const role = HtmlLocator.roleOf(container, node) ?? null
    const name = HtmlLocator.nameOf(container, node)
    const testId = node.attrs["data-testid"] ??
      (typeof node.props.testID === "string" ? node.props.testID : null)
    const events = Object.keys(node.handlers).sort()
    const rawValue = node.props.value ?? node.attrs.value
    const value = typeof rawValue === "string"
      ? rawValue
      : typeof rawValue === "number"
      ? String(rawValue)
      : null
    const checked = typeof node.props.checked === "boolean"
      ? node.props.checked
      : "checked" in node.attrs
      ? true
      : null
    const disabled = isDisabled(node)
    const hidden = isHidden(node)
    const interactive = !disabled && !hidden && (
      events.length > 0 ||
      (role !== null && INTERACTIVE_ROLES.has(role))
    )

    elements.push({
      index,
      parent: parentIndex,
      tag: node.tag,
      role,
      name,
      testId,
      text: Locator.textOf(node),
      value,
      checked,
      disabled,
      hidden,
      focused,
      interactive,
      events,
      attrs: { ...node.attrs }
    })

    for (const child of node.children) {
      visit(child, index)
    }
  }

  for (const child of container.children) {
    visit(child, null)
  }

  return { elements, focusedIndex }
}

export const snapshotPending = (pending: ReadonlyArray<TestHost.Pending>): ReadonlyArray<PendingSnapshot> =>
  pending.map((item) => {
    switch (item._tag) {
      case "Command":
        return { kind: "Command", path: item.path, name: item.name, status: item.status }
      case "Fetch":
        return { kind: "Fetch", path: item.path, name: item.query, status: item.status }
      case "Load":
        return { kind: "Load", path: item.path, name: item.name, status: "loading" }
    }
  })

const fnv1a32 = (input: string): number => {
  let hash = 0x811c9dc5
  for (let i = 0; i < input.length; i++) {
    hash ^= input.charCodeAt(i)
    hash = Math.imul(hash, 0x01000193)
  }
  return hash >>> 0
}

const messageTagOf = (message: unknown): string => {
  if (typeof message === "string") return message
  if (typeof message === "object" && message !== null && "_tag" in message) {
    const tag = (message as { readonly _tag?: unknown })._tag
    if (typeof tag === "string") return tag
  }
  return typeof message
}

export interface Tracker {
  readonly ingest: (entries: ReadonlyArray<MessageLog.Entry>) => Coverage
  readonly recordRuntimeFailure: (failure: FailureSnapshot) => void
  readonly instances: (sessionId: string) => ReadonlyArray<InstanceSnapshot>
  readonly failures: () => ReadonlyArray<FailureSnapshot>
  readonly lastSeq: () => number
  readonly entryCount: () => number
}

export const makeTracker = (options?: { readonly logSize?: number | undefined }): Tracker => {
  const encoder = MessageLog.makeEncoder()
  const inspector = Inspector.make(options?.logSize !== undefined ? { size: options.logSize } : undefined)
  const latestModel = new Map<number, unknown>()
  const latestProps = new Map<number, unknown>()
  const prevSignal = new Map<number, string>()
  const recordedFailures: Array<FailureSnapshot> = []
  let lastSeq = 0
  let totalEntries = 0

  return {
    ingest: (entries) => {
      const fresh: Array<MessageLog.WireEntry> = []
      const blocks = new Set<number>()
      const edges = new Set<number>()

      for (const entry of entries) {
        if (entry.seq <= lastSeq) continue
        lastSeq = entry.seq
        totalEntries++
        const wire = encoder.encode(entry)
        fresh.push(wire)

        switch (wire._tag) {
          case "Mounted": {
            latestModel.set(wire.instance, wire.model)
            latestProps.set(wire.instance, wire.props)
            const signal = `${wire.component}:Mounted`
            blocks.add(fnv1a32(signal))
            prevSignal.set(wire.instance, signal)
            break
          }
          case "Update": {
            latestModel.set(wire.instance, wire.model)
            latestProps.set(wire.instance, wire.props)
            const msgTag = messageTagOf(wire.message)
            const signal = `${wire.component}:Update:${msgTag}`
            blocks.add(fnv1a32(signal))
            const previous = prevSignal.get(wire.instance) ?? `${wire.component}:Start`
            edges.add(fnv1a32(`${previous}->${signal}`))
            prevSignal.set(wire.instance, signal)
            break
          }
          case "PropsChanged": {
            latestProps.set(wire.instance, wire.props)
            const signal = `${wire.component}:PropsChanged`
            blocks.add(fnv1a32(signal))
            const previous = prevSignal.get(wire.instance) ?? `${wire.component}:Start`
            edges.add(fnv1a32(`${previous}->${signal}`))
            prevSignal.set(wire.instance, signal)
            break
          }
          case "Failed": {
            const signal = `${wire.component}:Failed:${wire.in}`
            blocks.add(fnv1a32(signal))
            const previous = prevSignal.get(wire.instance) ?? `${wire.component}:Start`
            edges.add(fnv1a32(`${previous}->${signal}`))
            prevSignal.set(wire.instance, signal)
            recordedFailures.push({
              seq: wire.seq,
              kind: "Failed",
              path: wire.path,
              component: wire.component,
              in: wire.in,
              message: wire.cause.pretty
            })
            break
          }
          case "LayerFailed": {
            const signal = `${wire.component}:LayerFailed`
            blocks.add(fnv1a32(signal))
            recordedFailures.push({
              seq: wire.seq,
              kind: "LayerFailed",
              path: wire.path,
              component: wire.component,
              in: "layer",
              message: wire.cause.pretty
            })
            break
          }
          case "CommandDropped": {
            const signal = `${wire.component}:CommandDropped:${wire.name}`
            blocks.add(fnv1a32(signal))
            recordedFailures.push({
              seq: wire.seq,
              kind: "CommandDropped",
              path: wire.path,
              component: wire.component,
              in: "command",
              message: `command ${wire.name} dropped`
            })
            break
          }
          case "Unmounted": {
            const signal = `${wire.component}:Unmounted`
            blocks.add(fnv1a32(signal))
            const previous = prevSignal.get(wire.instance)
            if (previous !== undefined) {
              edges.add(fnv1a32(`${previous}->${signal}`))
            }
            prevSignal.delete(wire.instance)
            break
          }
          default: {
            if ("component" in wire && typeof wire.component === "string") {
              blocks.add(fnv1a32(`${wire.component}:${wire._tag}`))
            }
          }
        }
      }

      if (fresh.length > 0) {
        inspector.ingest(fresh)
      }

      const coverage: Coverage = {
        ...(edges.size > 0 ? { edges: [...edges] } : {}),
        ...(blocks.size > 0 ? { blocks: [...blocks] } : {})
      }
      return coverage
    },

    recordRuntimeFailure: (failure) => {
      recordedFailures.push(failure)
    },

    instances: (sessionId) => {
      const session = inspector.sessions().find((s) => s.id === sessionId)
      if (session === undefined) return []
      return session.instances().map((inst) => {
        const summary = session.summary(inst.instance)
        return {
          instance: inst.instance,
          path: inst.path,
          component: inst.component,
          parent: summary?.parent ?? null,
          mounted: inst.unmounted === undefined,
          model: latestModel.get(inst.instance) ?? null,
          props: latestProps.get(inst.instance) ?? null,
          waiting: summary?.waiting ?? 0,
          running: summary?.running ?? 0,
          ended: summary?.ended.map((e) => ({ reason: e.reason, count: e.count })) ?? []
        }
      })
    },

    failures: () => [...recordedFailures],
    lastSeq: () => lastSeq,
    entryCount: () => totalEntries
  }
}
