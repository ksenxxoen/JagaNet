/** Layout and labels of the topology diagram. Pure helpers, so the screen stays thin. */
import type { Schema } from "@/api/typed";
import { t } from "@/i18n";

export type Topology = Schema<"TopologyRes">;
export type TopoNode = Schema<"TopologyNode">;
export type TopoEdge = Schema<"TopologyEdge">;
export type Incident = Schema<"TopologyIncident">;

export const COL = { clients: 40, balancers: 280, exits: 560 } as const;
export const BOX = { w: 200, h: 104 } as const;

export function columns(nodes: TopoNode[]) {
  return {
    clients: nodes.filter((n) => n.role === "clients"),
    balancers: nodes.filter((n) => n.role === "balancer"),
    exits: nodes.filter((n) => n.role === "exit"),
  };
}

export function place(nodes: TopoNode[]) {
  const cols = columns(nodes);
  const pos = new Map<string, { x: number; y: number }>();
  const put = (list: TopoNode[], x: number) => {
    list.forEach((n, i) => pos.set(n.id, { x, y: 48 + i * (BOX.h + 16) }));
  };
  put(cols.clients, COL.clients);
  put(cols.balancers, COL.balancers);
  put(cols.exits, cols.balancers.length ? COL.exits : COL.balancers);
  const height = Math.max(220, 48 + Math.max(cols.clients.length, cols.balancers.length, cols.exits.length, 1) * (BOX.h + 16));
  const width = (cols.balancers.length ? COL.exits : COL.balancers) + BOX.w + 40;
  return { pos, width, height };
}

export function mbps(n: number | null | undefined) {
  if (n == null) return "0";
  return n >= 10 ? String(Math.round(n)) : (Math.round(n * 10) / 10).toString();
}

export function pingText(ms: number | null | undefined) {
  return ms == null ? t("No data") : t("{n} ms", { n: Math.round(ms) });
}

export function speedText(rx?: number | null, tx?: number | null) {
  return t("Speed: {n} Mbit/s", { n: mbps((rx ?? 0) + (tx ?? 0)) });
}

export function quotaText(used?: number | null, limit?: number | null) {
  if (used == null && limit == null) return null;
  return t("Quota: {used} / {limit} TB", { used: mbps(used ?? 0), limit: limit == null ? "∞" : mbps(limit) });
}

export function routeOf(edge: TopoEdge, edges: TopoEdge[]) {
  const hops = [edge];
  const prev = edges.find((e) => e.to === edge.from);
  if (prev) hops.unshift(prev);
  const next = edges.find((e) => e.from === edge.to);
  if (next) hops.push(next);
  return hops;
}

export function endToEnd(hops: TopoEdge[]) {
  const parts = hops.map((h) => h.pingMs).filter((n): n is number => n != null);
  return parts.length ? parts.reduce((a, b) => a + b, 0) : null;
}
