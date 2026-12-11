import { extract as externalExtract } from "@antithesishq/bombadil/external";
import type { JSON } from "@antithesishq/bombadil";

export { actions } from "@antithesishq/bombadil/external";

export type Segment = { role: string; name: string; index?: number };
export type Selector = Segment[];
export type MouseButton = "left" | "right" | "middle";
export type Key =
  | "Escape" | "Tab" | "Enter" | "Space" | "Backspace" | "Delete"
  | "Ctrl" | "Shift" | "Alt" | "Super"
  | "Up" | "Down" | "Left" | "Right" | "Home" | "End" | "PageUp" | "PageDown"
  | "A" | "B" | "C" | "D" | "E" | "F" | "G" | "H" | "I" | "J" | "K" | "L" | "M"
  | "N" | "O" | "P" | "Q" | "R" | "S" | "T" | "U" | "V" | "W" | "X" | "Y" | "Z"
  | "Digit0" | "Digit1" | "Digit2" | "Digit3" | "Digit4"
  | "Digit5" | "Digit6" | "Digit7" | "Digit8" | "Digit9"
  | "Minus" | "Equal" | "LeftBracket" | "RightBracket" | "Semicolon"
  | "Apostrophe" | "Grave" | "Backslash" | "Comma" | "Period" | "Slash"
  | "F1" | "F2" | "F3" | "F4" | "F5" | "F6" | "F7" | "F8" | "F9" | "F10" | "F11" | "F12";

export type WindowInfo = {
  id: string;
  pid: number;
  title: string;
  mapped: boolean;
  focused: boolean;
  bounds: [number, number, number, number];
};

export type Node = {
  selector: Selector;
  enabled: boolean;
  showing: boolean;
  focused: boolean;
  selected: boolean;
  editable: boolean;
  checked?: boolean;
  expanded?: boolean;
  pressed?: boolean;
  actions: string[];
  windowBounds: [number, number, number, number] | null;
  text: string | null;
  value?: number;
};

export type Expectation =
  | { kind: "present"; target: Selector }
  | { kind: "absent"; target: Selector }
  | { kind: "text"; target: Selector; value: string }
  | { kind: "containsText"; target: Selector; value: string }
  | { kind: "focused"; target: Selector }
  | { kind: "selected"; target: Selector }
  | { kind: "enabled"; target: Selector; value: boolean };

export type DesktopAction = {
  target: Selector;
  input:
    | { kind: "click" }
    | { kind: "doubleClick" }
    | { kind: "replaceText"; text: string }
    | { kind: "key"; key: Key }
    | { kind: "chord"; keys: Key[] };
  expect: Expectation;
};

export type WindowAction =
  | { windowInput: "click"; x: number; y: number; normalized?: boolean; double?: boolean; button?: MouseButton }
  | { windowInput: "scroll"; x: number; y: number; normalized?: boolean; deltaX?: number; deltaY?: number }
  | { windowInput: "hover"; x: number; y: number; normalized?: boolean }
  | { windowInput: "wait" }
  | { windowInput: "key"; key: Key }
  | { windowInput: "chord"; keys: Key[] }
  | { windowInput: "typeText"; text: string };

export type LifecycleAction = {
  lifecycle: "suspend" | "wake" | "shutdown" | "powerOff" | "powerOn" | "reboot" | "reset" | "wait";
  timeoutSeconds: number;
  settleSeconds?: number;
  expect: {
    power: "off" | "running" | "suspended" | "paused";
    boot?: "any" | "same" | "changed";
    agentConnected: boolean;
  };
};

export type ProcessTarget = { pid: number; startTimeTicks: string };

export type ProcessInfo = ProcessTarget & {
  ppid: number;
  uid: number;
  name: string;
  command: string | null;
  state: string;
};

export type SignalAction = {
  process: ProcessTarget;
  signal: "SIGKILL";
  timeoutSeconds: number;
};

export type Action = DesktopAction | WindowAction | LifecycleAction | SignalAction;

export type State = {
  appAlive: boolean | null;
  windows?: WindowInfo[];
  nodes: Node[];
  lastAction: Action | null;
  outcome: boolean | null;
  journals: LogBatch[] | null;
  processes: ProcessInfo[] | null;
  machine: {
    power: "off" | "running" | "suspended" | "paused";
    agentConnected: boolean;
    bootId: string | null;
    applicationGeneration: number;
    transition: LifecycleAction["lifecycle"] | null;
    events: JSON[];
    fault: string | null;
  } | null;
};

export type LogLevel = "emerg" | "alert" | "crit" | "err" | "warning" | "notice" | "info" | "debug";

export type LogOptions = {
  scope: (
    | { systemUnit: string }
    | { userUnit: string }
    | { identifier: string }
    | { kernel: true }
  ) & { module?: { field: string; value: string } };
  level: LogLevel;
  exact?: boolean;
};

export type LogEntry = {
  cursor: string;
  timestampMicros: string;
  priority: number;
  message: JSON;
  fields: { [key: string]: JSON };
};

export type LogBatch = { cursor: string; entries: LogEntry[] };

/** Index into the queries supplied to the driver's --log-options JSON file. */
export function extractLogs(index: number) {
  if (!Number.isInteger(index) || index < 0) throw new Error("Invalid journal query index");
  return extract((state) => {
    if (state.journals === null) return null;
    const batch = state.journals[index];
    if (!batch) throw new Error("Missing journal collector for log extractor");
    return batch;
  });
}

export function extract<T extends JSON>(query: (state: State) => T) {
  return externalExtract<State, T>(query);
}

export function extractProcesses() {
  return extract((state) => state.processes);
}
