/** Layout and labels of the topology diagram. Pure helpers, so the screen stays thin. */
import type { Schema } from "@/api/typed";
import { num, t } from "@/i18n";

export type Topology = Schema<"TopologyRes">;
export type TopoNode = Schema<"TopologyNode">;
export type TopoEdge = Schema<"TopologyEdge">;
export type Incident = Schema<"TopologyIncident">;
export type Inactive = Schema<"TopologyInactive">;

export const BOX = { w: 236, h: 136 } as const;
export const GAP_X = 168;
export const GAP_Y = 18;
export const PAD = { x: 28, top: 44, bottom: 24 } as const;

export function columns(nodes: TopoNode[]) {
  return {
    clients: nodes.filter((n) => n.role === "clients"),
    balancers: nodes.filter((n) => n.role === "balancer"),
    exits: nodes.filter((n) => n.role === "exit"),
  };
}

const stackH = (n: number) => (n <= 0 ? 0 : n * BOX.h + (n - 1) * GAP_Y);

export function place(nodes: TopoNode[]) {
  const cols = columns(nodes);
  const clientsX = PAD.x;
  const balancersX = PAD.x + BOX.w + GAP_X;
  const exitsX = cols.balancers.length ? balancersX + BOX.w + GAP_X : balancersX;
  const maxH = Math.max(stackH(cols.clients.length), stackH(cols.balancers.length), stackH(cols.exits.length), BOX.h);
  const pos = new Map<string, { x: number; y: number }>();
  const put = (list: TopoNode[], x: number, center: boolean) => {
    const y0 = PAD.top + (center ? (maxH - stackH(list.length)) / 2 : 0);
    list.forEach((n, i) => pos.set(n.id, { x, y: y0 + i * (BOX.h + GAP_Y) }));
  };
  put(cols.clients, clientsX, true);
  put(cols.balancers, balancersX, false);
  put(cols.exits, exitsX, false);
  return {
    pos,
    colX: { clients: clientsX, balancers: balancersX, exits: exitsX },
    width: exitsX + BOX.w + PAD.x,
    height: PAD.top + maxH + PAD.bottom,
  };
}

export function bezier(x1: number, y1: number, x2: number, y2: number) {
  const mx = (x1 + x2) / 2;
  return { mx, d: `M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}` };
}

export function bezierAt(x1: number, y1: number, x2: number, y2: number, u: number) {
  const mx = (x1 + x2) / 2;
  const t0 = 1 - u;
  const x = t0 ** 3 * x1 + 3 * t0 ** 2 * u * mx + 3 * t0 * u ** 2 * mx + u ** 3 * x2;
  const y = t0 ** 3 * y1 + 3 * t0 ** 2 * u * y1 + 3 * t0 * u ** 2 * y2 + u ** 3 * y2;
  return { x, y };
}

export function labelT(i: number, n: number) {
  if (n <= 1) return 0.5;
  return 0.26 + (i / (n - 1)) * 0.48;
}

export type BadgeBox = { key: string; x: number; y: number; w: number; h: number; t: number };

const overlaps = (a: BadgeBox, b: BadgeBox) => a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y;

/** Place hop badges along the curves, then nudge any overlapping pills apart. */
export function placeBadges(
  edges: {
    key: string;
    x1: number;
    y1: number;
    x2: number;
    y2: number;
    w: number;
    source: number;
    sources: number;
    target: number;
    targets: number;
  }[],
): BadgeBox[] {
  const badges = edges.map((e) => {
    const span = Math.max(1, e.sources * e.targets - 1);
    const slot = e.source * e.targets + e.target;
    const t = e.sources * e.targets <= 1 ? 0.5 : 0.26 + (slot / span) * 0.48;
    const at = bezierAt(e.x1, e.y1, e.x2, e.y2, t);
    return { key: e.key, x: at.x - e.w / 2, y: at.y - 11, w: e.w, h: 22, t };
  });
  for (let pass = 0; pass < 12; pass++) {
    let moved = false;
    for (let i = 0; i < badges.length; i++) {
      for (let j = i + 1; j < badges.length; j++) {
        const a = badges[i];
        const b = badges[j];
        if (!overlaps(a, b)) continue;
        moved = true;
        const edge = edges[j];
        const nextT = Math.min(0.74, Math.max(0.26, b.t + (b.t >= 0.5 ? 0.06 : -0.06)));
        if (nextT !== b.t) {
          const at = bezierAt(edge.x1, edge.y1, edge.x2, edge.y2, nextT);
          badges[j] = { ...b, t: nextT, x: at.x - edge.w / 2, y: at.y - 11 };
        }
        if (overlaps(badges[i], badges[j])) {
          const gap = badges[i].y + badges[i].h - badges[j].y + 3;
          badges[j] = { ...badges[j], y: badges[j].y + Math.max(gap, 12) };
        }
      }
    }
    if (!moved) break;
  }
  return badges;
}

export function mbps(n: number | null | undefined) {
  if (n == null) return "0";
  return n >= 10 ? String(Math.round(n)) : num(n, 1);
}

export function pingText(ms: number | null | undefined) {
  return ms == null ? t("No data") : t("{n} ms", { n: Math.round(ms) });
}

export function pingTone(ms: number | null | undefined): "ok" | "warn" | "danger" | "muted" {
  if (ms == null) return "muted";
  if (ms <= 80) return "ok";
  if (ms <= 150) return "warn";
  return "danger";
}

export function speedShort(rx?: number | null, tx?: number | null) {
  return t("{n} Mbit/s short", { n: mbps((rx ?? 0) + (tx ?? 0)) });
}

export function speedLong(rx?: number | null, tx?: number | null) {
  return t("Speed: {n} Mbit/s", { n: mbps((rx ?? 0) + (tx ?? 0)) });
}

/** "17 h 39 min" or "14 d 6 h", from an uptime in seconds. */
export function uptimeText(seconds: number) {
  const total = Math.max(0, Math.floor(seconds));
  if (total < 60) return t("{n} s", { n: total });
  const minutes = Math.floor(total / 60);
  if (minutes < 60) return t("{n} min", { n: minutes });
  const hours = Math.floor(minutes / 60);
  const days = Math.floor(hours / 24);
  if (days >= 1) {
    const rest = hours % 24;
    return rest ? `${t("{n} d", { n: days })} ${t("{n} h", { n: rest })}` : t("{n} d", { n: days });
  }
  const rest = minutes % 60;
  return rest ? `${t("{n} h", { n: hours })} ${t("{n} min", { n: rest })}` : t("{n} h", { n: hours });
}

export function quotaText(used?: number | null, limit?: number | null) {
  if (used == null && limit == null) return null;
  const digits = (v: number) => (Number.isInteger(v) ? 0 : 2);
  return t("Quota: {used} / {limit} TB", {
    used: num(used ?? 0, digits(used ?? 0)),
    limit: limit == null ? "∞" : num(limit, digits(limit)),
  });
}

export function edgeLabel(e: TopoEdge) {
  const share = e.trafficShare == null ? null : Math.round(e.trafficShare * 100);
  if (e.pingMs == null && (share == null || share <= 0)) return null;
  const ping = e.pingMs == null ? null : t("{n} ms", { n: Math.round(e.pingMs) });
  if (ping && share != null && share > 0) return `${ping}, ${share}%`;
  return ping ?? (share != null && share > 0 ? `${share}%` : null);
}

export function liveEdge(e: TopoEdge) {
  return (e.trafficShare ?? 0) > 0.005 || e.pingMs != null;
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

export function nodeName(nodes: TopoNode[], id: string) {
  const n = nodes.find((x) => x.id === id);
  if (!n) return id;
  return n.role === "clients" ? t("Clients") : n.name;
}

export function subtitle(n: TopoNode) {
  if (n.role === "clients") return t("Entry point");
  const place = n.hosting?.location || n.location;
  if (n.role === "balancer") return place ? `${t("Balancer")}, ${place}` : t("Balancer");
  return place ? `${t("Exit server")}, ${place}` : t("Exit server");
}

export function inactiveLabel(reason: string) {
  if (reason === "disabled") return t("Disabled");
  if (reason === "maintenance") return t("Maintenance");
  if (reason === "waiting") return t("Waiting for install");
  if (reason === "stale") return t("Silent");
  if (reason === "unused") return t("Unused");
  return t("Switched off");
}

export function hourLabel(ms: number) {
  const d = new Date(ms);
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}

export function timelineMarks(nowIso: string) {
  const end = Date.parse(nowIso);
  const start = end - 24 * 60 * 60 * 1000;
  return [0, 4, 8, 12, 16, 20].map((h) => {
    const at = start + h * 60 * 60 * 1000;
    return { at, label: hourLabel(at), pct: (h / 24) * 100 };
  });
}

export function incidentPct(ts: string, nowIso: string) {
  const end = Date.parse(nowIso);
  const start = end - 24 * 60 * 60 * 1000;
  const at = Date.parse(ts);
  return Math.min(100, Math.max(0, ((at - start) / (end - start)) * 100));
}
