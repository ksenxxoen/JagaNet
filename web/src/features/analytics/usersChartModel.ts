import type { Schema } from "@/api/typed";
import type { UserMode } from "./model";

export type ChartPoint = Schema<"AnalyticsUsersChartPoint">;
export type ChartSource = Schema<"AnalyticsUsersChartSource">;
export type ChartRes = Schema<"AnalyticsUsersChartRes">;

export type CommercialKey =
  "newUsers" | "paidActive" | "trial" | "paySum" | "payCount" | "firstPays" | "renewals" | "churnRisk" | "hotLeads";

export type TechnicalKey = "activeUsers" | "newDevices" | "traffic" | "violations" | "onlinePeak";
export type SeriesKey = CommercialKey | TechnicalKey;

export interface SeriesDef {
  key: SeriesKey;
  label: string;
  color: string;
  axis: "left" | "right";
  kind: "stock" | "flow";
  snapshot?: boolean;
  money?: boolean;
  bytes?: boolean;
  defaultOn: boolean;
}

export const SOURCE_COLOR = ["#e0245e", "#a593ff", "#34c77b", "#f0a43a", "#6b8cff", "#ff86a8", "#c4c1d6"];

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

export function dayValue(d: ChartPoint, key: SeriesKey): number | null {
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
      return d.churnRisk ?? null;
    case "hotLeads":
      return d.hotLeads ?? null;
    case "activeUsers":
      return d.activeUsers;
    case "newDevices":
      return d.newDevices;
    case "traffic":
      return d.trafficBytes;
    case "violations":
      return d.violations ?? null;
    case "onlinePeak":
      return d.onlinePeak;
  }
}

export function sourceSplit(d: ChartPoint, metric: "newUsers" | "paySum" | "paidActive"): Record<string, number> {
  if (metric === "paySum") return d.payBySource ?? {};
  if (metric === "paidActive") return d.paidBySource ?? {};
  return d.newBySource ?? {};
}

export function parseSeries(raw: string | undefined, mode: UserMode): SeriesKey[] {
  const allowed = new Set(seriesFor(mode).map((s) => s.key));
  if (!raw) return DEFAULT_SERIES[mode];
  const keys = raw.split(",").filter((k): k is SeriesKey => allowed.has(k as SeriesKey));
  return keys.length ? keys : DEFAULT_SERIES[mode];
}

export function sourceLabel(src: ChartSource, t: (s: string, a?: Record<string, unknown>) => string): string {
  if (src.key === "organic") return t("No referral (organic)");
  if (src.key === "other") return t("Other referrals");
  if (src.handle) return t("Referral from @{h}", { h: src.handle.replace(/^@/, "") });
  return src.name || t("Referral");
}
