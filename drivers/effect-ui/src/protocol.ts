import type { Writable } from "node:stream"

export const PROTOCOL_VERSION = 0 as const

export interface Coverage {
  readonly edges?: ReadonlyArray<number> | undefined
  readonly blocks?: ReadonlyArray<number> | undefined
}

export interface InitializedMessage {
  readonly type: "initialized"
  readonly protocol: typeof PROTOCOL_VERSION
  readonly name: string
  readonly stall_timeout_ms?: number | undefined
}

export interface StateMessage<S = unknown> {
  readonly type: "state"
  readonly state: S
  readonly settled?: boolean | undefined
  readonly not_applied?: string | undefined
  readonly timestamp_us?: number | undefined
  readonly coverage?: Coverage | undefined
}

export interface ErrorMessage {
  readonly type: "error"
  readonly message: string
}

export type DriverMessage<S = unknown> =
  | InitializedMessage
  | StateMessage<S>
  | ErrorMessage

export type BombadilRequest =
  | { readonly type: "apply_action"; readonly action: unknown }
  | { readonly type: "terminate" }

export const parseRequest = (line: string): BombadilRequest => {
  let parsed: unknown
  try {
    parsed = JSON.parse(line)
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error)
    throw new Error(`invalid RPC request JSON: ${detail}`)
  }
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
    throw new Error("invalid RPC request: expected a JSON object")
  }
  const record = parsed as Record<string, unknown>
  if (record.type === "terminate") {
    return { type: "terminate" }
  }
  if (record.type === "apply_action") {
    if (!("action" in record)) {
      throw new Error("invalid apply_action request: missing action field")
    }
    return { type: "apply_action", action: record.action }
  }
  throw new Error(`invalid RPC request: unsupported type ${JSON.stringify(record.type)}`)
}

export interface MonotonicTimestamp {
  readonly next: () => number
}

export const makeMonotonicTimestamp = (): MonotonicTimestamp => {
  const originMs = Date.now()
  const originPerf = performance.now()
  let previous = 0
  return {
    next: () => {
      const nowUs = Math.floor((originMs + (performance.now() - originPerf)) * 1000)
      previous = nowUs > previous ? nowUs : previous
      return previous
    }
  }
}

export const writeMessage = (output: Writable, message: DriverMessage): Promise<void> =>
  new Promise((resolve, reject) => {
    const line = JSON.stringify(message) + "\n"
    const onError = (error: Error) => {
      output.off("error", onError)
      reject(error)
    }
    output.once("error", onError)
    const ok = output.write(line, "utf8", (error) => {
      output.off("error", onError)
      if (error !== null && error !== undefined) {
        reject(error)
      } else {
        resolve()
      }
    })
    if (!ok) {
      output.once("drain", () => {
        // write callback still resolves once flushed
      })
    }
  })
