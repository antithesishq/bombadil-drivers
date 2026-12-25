import { always } from "@antithesishq/bombadil"
import { actions, extract } from "@antithesishq/bombadil/external"

interface State {
  elements: Array<{ testId: string | null; text: string }>
  instances: Array<{ path: string; model: { count?: number } | null }>
  failures: Array<{ kind: string; message: string }>
}

const countText = extract((state: State) => {
  const text = state.elements.find((el) => el.testId === "count")?.text
  if (!text?.startsWith("Count: ")) throw new Error("missing counter label")
  return Number(text.slice(7))
})

const modelCount = extract((state: State) => {
  const root = state.instances.find((inst) => inst.path === "/Counter")
  if (typeof root?.model?.count !== "number") throw new Error("missing Counter model")
  return root.model.count
})

const failureCount = extract((state: State) => state.failures.length)

export const noUiFailures = always(() => failureCount.current === 0)
export const domMatchesModel = always(() => countText.current === modelCount.current)

// Intentionally false at count 4 to demonstrate violation, shrinking, and replay.
export const bounded = always(() => modelCount.current <= 3)

export const counter = actions(() => [
  { Click: { testId: "increment" } },
  { Click: { testId: "decrement" } },
  { Click: { testId: "reset" } }
])
