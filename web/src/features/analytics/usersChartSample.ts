/** Hard-coded 30-day sample for the users analytics chart concept. Not loaded from the API. */
import type { UserMode } from "./model";

export const CHART_DAYS = 30;
export const SNAPSHOT_FROM = "2026-12-15";
export const SAMPLE_END = "2026-12-29";

export type SourceKey = "artikl02" | "marina" | "darginec" | "other" | "organic";

export const SOURCE_KEYS: SourceKey[] = ["artikl02", "marina", "darginec", "other", "organic"];

export const SOURCE_COLOR: Record<SourceKey, string> = {
  artikl02: "#e0245e",
  marina: "#a593ff",
  darginec: "#34c77b",
  other: "#f0a43a",
  organic: "#6b8cff",
};

export type CommercialKey =
  "newUsers" | "paidActive" | "trial" | "paySum" | "payCount" | "firstPays" | "renewals" | "churnRisk" | "hotLeads";

export type TechnicalKey = "activeUsers" | "newDevices" | "traffic" | "violations" | "onlinePeak";

export type SeriesKey = CommercialKey | TechnicalKey;

export interface ChartDay {
  day: string;
  newUsers: number;
  paidActive: number;
  trial: number;
  paySumMinor: number;
  payCount: number;
  firstPays: number;
  renewals: number;
  churnRisk: number | null;
  hotLeads: number | null;
  activeUsers: number;
  newDevices: number;
  trafficBytes: number;
  violations: number | null;
  onlinePeak: number;
  newBySource: Record<SourceKey, number>;
  payBySource: Record<SourceKey, number>;
  paidBySource: Record<SourceKey, number>;
}

export interface SeriesDef {
  key: SeriesKey;
  label: string;
  color: string;
  /** Payment sum and traffic use the right axis. */
  axis: "left" | "right";
  kind: "stock" | "flow";
  snapshot?: boolean;
  money?: boolean;
  bytes?: boolean;
  defaultOn: boolean;
}

const pad = (n: number) => String(n).padStart(2, "0");

function addDays(day: string, n: number): string {
  const d = new Date(`${day}T12:00:00`);
  d.setDate(d.getDate() + n);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

function wave(i: number, base: number, amp: number, phase = 0) {
  return Math.max(0, Math.round(base + amp * Math.sin((i + phase) / 3.2) + ((i * 7) % 5) - 2));
}

function splitCount(total: number, weights: number[]): number[] {
  const sum = weights.reduce((a, b) => a + b, 0) || 1;
  const raw = weights.map((w) => (total * w) / sum);
  const out = raw.map((v) => Math.floor(v));
  const left = total - out.reduce((a, b) => a + b, 0);
  const order = raw.map((v, i) => [v - out[i], i] as const).sort((a, b) => b[0] - a[0]);
  for (let k = 0; k < left; k++) out[order[k % order.length][1]] += 1;
  return out;
}

function sourcesOf(total: number, i: number, bias: number[]): Record<SourceKey, number> {
  const parts = splitCount(
    total,
    bias.map((b, j) => b + ((i + j * 3) % 4)),
  );
  return {
    artikl02: parts[0],
    marina: parts[1],
    darginec: parts[2],
    other: parts[3],
    organic: parts[4],
  };
}

function buildDays(): ChartDay[] {
  const start = addDays(SAMPLE_END, -(CHART_DAYS - 1));
  return Array.from({ length: CHART_DAYS }, (_, i) => {
    const day = addDays(start, i);
    const snap = day >= SNAPSHOT_FROM;
    const newUsers = Math.max(1, wave(i, 4, 2, 1) + (i === 12 || i === 22 ? 3 : 0));
    const payCount = i % 5 === 0 ? 2 : i % 3 === 0 ? 1 : 0;
    const firstPays = payCount && i % 2 === 0 ? 1 : 0;
    const renewals = Math.max(0, payCount - firstPays);
    const paySumMinor = payCount * (i % 7 === 0 ? 49000 : 10000) + (i === 29 ? 20000 : 0);
    const paidActive = 6 + Math.round(i / 10) + (i > 20 ? 1 : 0);
    return {
      day,
      newUsers,
      paidActive,
      trial: 178 + wave(i, 8, 4, 2),
      paySumMinor,
      payCount,
      firstPays,
      renewals,
      churnRisk: snap ? 2 + (i % 4 === 0 ? 1 : 0) : null,
      hotLeads: snap ? 86 + wave(i, 6, 3, 1) : null,
      activeUsers: 42 + wave(i, 8, 6, 0) + (i % 7 === 5 || i % 7 === 6 ? -6 : 4),
      newDevices: Math.max(0, wave(i, 3, 2, 2)),
      trafficBytes: (18 + wave(i, 6, 5, 1)) * 1e9,
      violations: snap ? 4 + (i % 6 === 0 ? 2 : 0) : null,
      onlinePeak: 11 + wave(i, 4, 3, 3),
      newBySource: sourcesOf(newUsers, i, [5, 3, 2, 2, 6]),
      payBySource: sourcesOf(payCount, i, [3, 2, 1, 1, 4]),
      paidBySource: sourcesOf(paidActive, i, [2, 1, 1, 1, 4]),
    };
  });
}

export const SAMPLE_DAYS = buildDays();

export const COMMERCIAL_SERIES: SeriesDef[] = [
  { key: "newUsers", label: "New users", color: "#e0245e", axis: "left", kind: "flow", defaultOn: true },
  { key: "paidActive", label: "Active paid", color: "#a593ff", axis: "left", kind: "stock", defaultOn: true },
  { key: "trial", label: "On trial", color: "#34c77b", axis: "left", kind: "stock", defaultOn: false },
  { key: "paySum", label: "Total LTV", color: "#f0a43a", axis: "right", kind: "flow", money: true, defaultOn: false },
  { key: "payCount", label: "Payment count", color: "#6b8cff", axis: "left", kind: "flow", defaultOn: false },
  { key: "firstPays", label: "First payments", color: "#ff86a8", axis: "left", kind: "flow", defaultOn: false },
  { key: "renewals", label: "Renewals", color: "#c4c1d6", axis: "left", kind: "flow", defaultOn: false },
  { key: "churnRisk", label: "Churn risk", color: "#f05a4f", axis: "left", kind: "stock", snapshot: true, defaultOn: false },
  { key: "hotLeads", label: "Ready to pay", color: "#f7c06f", axis: "left", kind: "stock", snapshot: true, defaultOn: false },
];

export const TECHNICAL_SERIES: SeriesDef[] = [
  { key: "activeUsers", label: "Active users", color: "#e0245e", axis: "left", kind: "stock", defaultOn: true },
  { key: "newDevices", label: "New devices", color: "#a593ff", axis: "left", kind: "flow", defaultOn: false },
  { key: "traffic", label: "Traffic", color: "#f0a43a", axis: "right", kind: "flow", bytes: true, defaultOn: true },
  { key: "violations", label: "Abuse", color: "#f05a4f", axis: "left", kind: "stock", snapshot: true, defaultOn: false },
  { key: "onlinePeak", label: "Online peak", color: "#34c77b", axis: "left", kind: "stock", defaultOn: true },
];

export const seriesFor = (mode: UserMode) => (mode === "technical" ? TECHNICAL_SERIES : COMMERCIAL_SERIES);

export const DEFAULT_SERIES: Record<UserMode, SeriesKey[]> = {
  commercial: COMMERCIAL_SERIES.filter((s) => s.defaultOn).map((s) => s.key),
  technical: TECHNICAL_SERIES.filter((s) => s.defaultOn).map((s) => s.key),
};

export function dayValue(d: ChartDay, key: SeriesKey): number | null {
  switch (key) {
    case "newUsers":
      return d.newUsers;
    case "paidActive":
      return d.paidActive;
    case "trial":
      return d.trial;
    case "paySum":
      return d.paySumMinor;
    case "payCount":
      return d.payCount;
    case "firstPays":
      return d.firstPays;
    case "renewals":
      return d.renewals;
    case "churnRisk":
      return d.churnRisk;
    case "hotLeads":
      return d.hotLeads;
    case "activeUsers":
      return d.activeUsers;
    case "newDevices":
      return d.newDevices;
    case "traffic":
      return d.trafficBytes;
    case "violations":
      return d.violations;
    case "onlinePeak":
      return d.onlinePeak;
  }
}

export function sourceSplit(d: ChartDay, metric: "newUsers" | "paySum" | "paidActive"): Record<SourceKey, number> {
  if (metric === "paySum") {
    const counts = d.payBySource;
    const n = d.payCount || 1;
    const out = {} as Record<SourceKey, number>;
    for (const k of SOURCE_KEYS) out[k] = Math.round((d.paySumMinor * counts[k]) / n);
    const drift = d.paySumMinor - SOURCE_KEYS.reduce((a, k) => a + out[k], 0);
    out.organic += drift;
    return out;
  }
  return metric === "paidActive" ? d.paidBySource : d.newBySource;
}

export function parseSeries(raw: string | undefined, mode: UserMode): SeriesKey[] {
  const allowed = new Set(seriesFor(mode).map((s) => s.key));
  if (!raw) return DEFAULT_SERIES[mode];
  const keys = raw.split(",").filter((k): k is SeriesKey => allowed.has(k as SeriesKey));
  return keys.length ? keys : DEFAULT_SERIES[mode];
}
