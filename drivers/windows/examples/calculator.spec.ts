// Fuzzes Windows Calculator through its keypad, with real clicks.
//
// `neverDividesByZero` fails on purpose, once a run divides by zero,
// which gives you a violation to inspect, shrink and replay.
import { always } from "@antithesishq/bombadil";
import { actions, extract } from "@antithesishq/bombadil/external";

type Node = {
  path: string;
  controlType: string;
  name: string;
  automationId: string;
  enabled: boolean;
  offscreen: boolean;
  bounds: [number, number, number, number] | null;
  patterns: string[];
  children?: Node[];
};

type WindowsState = {
  running: boolean;
  crashed: boolean;
  responsive: boolean;
  actionError: string | null;
  windows: Node[];
};

function walk(nodes: Node[] | undefined, out: Node[] = []): Node[] {
  for (const node of nodes ?? []) {
    out.push(node);
    walk(node.children, out);
  }
  return out;
}

const KEYPAD = new Set([
  ...Array.from({ length: 10 }, (_, digit) => `num${digit}Button`),
  "decimalSeparatorButton",
  "plusButton",
  "minusButton",
  "multiplyButton",
  "divideButton",
  "equalButton",
  "negateButton",
  "percentButton",
  "invertButton",
  "xpower2Button",
  "squareRootButton",
  "clearButton",
  "clearEntryButton",
  "backSpaceButton",
]);

const running = extract((s: WindowsState) => s.running);
const crashed = extract((s: WindowsState) => s.crashed);
const responsive = extract((s: WindowsState) => s.responsive);
const display = extract(
  (s: WindowsState) =>
    walk(s.windows).find((n) => n.automationId === "CalculatorResults")
      ?.name ?? null,
);
const keys = extract((s: WindowsState) =>
  walk(s.windows)
    .filter(
      (n) =>
        KEYPAD.has(n.automationId) && n.enabled && !n.offscreen && n.bounds,
    )
    .map((n) => ({ path: n.path, automationId: n.automationId })),
);

export const keepsRunning = always(() => running.current && !crashed.current);
export const staysResponsive = always(() => responsive.current);
export const showsADisplay = always(() => display.current !== null);
export const neverDividesByZero = always(
  () => !(display.current ?? "").includes("Cannot divide by zero"),
);

export const pressKey = actions(() =>
  keys.current.map((key) => ({ Click: key })),
);
