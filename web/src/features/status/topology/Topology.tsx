/**
 * The live network topology on #/status: clients, balancers and exit nodes on one SVG diagram,
 * a route callout, node details, and the 24 hour incident timeline. Refreshed every 15 seconds.
 */
import { useQuery } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { useMemo, useState } from "react";
import { buttonVariants, ErrorState, Spinner } from "@/components/ui";
import { useVisible } from "@/hooks/useVisible";
import { t, useI18n } from "@/i18n";
import { cn } from "@/lib/cn";
import { topologyQuery } from "../queries";
import {
  BOX,
  bezier,
  columns,
  edgeLabel,
  endToEnd,
  hourLabel,
  inactiveLabel,
  incidentPct,
  liveEdge,
  placeBadges,
  nodeName,
  pingText,
  pingTone,
  place,
  quotaText,
  routeOf,
  speedLong,
  speedShort,
  uptimeText,
  subtitle,
  timelineMarks,
  type Incident,
  type TopoEdge,
  type TopoNode,
  type Topology,
} from "./model";

const REFRESH_MS = 15_000;

const TONE = {
  ok: "var(--success)",
  warn: "var(--warning)",
  danger: "var(--danger)",
  muted: "var(--muted)",
} as const;

export default function TopologyBoard() {
  const visible = useVisible();
  const q = useQuery({ ...topologyQuery, refetchInterval: visible ? REFRESH_MS : false });
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  if (!q.data) return <Spinner />;
  return <Board d={q.data} />;
}

function Board({ d }: { d: Topology }) {
  const { t } = useI18n();
  const [nodeId, setNodeId] = useState<string | null>(null);
  const [edgeKey, setEdgeKey] = useState<string | null>(null);
  const [details, setDetails] = useState(false);
  const layout = useMemo(() => place(d.nodes), [d.nodes]);
  const selected = d.nodes.find((n) => n.id === nodeId) ?? null;
  const edge = d.edges.find((e) => `${e.from}>${e.to}` === edgeKey) ?? null;
  const hops = edge ? routeOf(edge, d.edges) : [];
  const lit = new Set(hops.flatMap((h) => [h.from, h.to]));
  const cols = columns(d.nodes);
  const total = endToEnd(hops);
  const tone = pingTone(total);

  const pickNode = (id: string) => {
    setNodeId(id);
    setEdgeKey(null);
    setDetails(true);
  };
  const pickEdge = (e: TopoEdge) => {
    setEdgeKey(`${e.from}>${e.to}`);
    setNodeId(e.to);
    setDetails(false);
  };
  const pickIncident = (i: Incident) => {
    if (i.nodeId) {
      setNodeId(i.nodeId);
      setDetails(true);
    }
    if (i.edgeFrom && i.edgeTo) setEdgeKey(`${i.edgeFrom}>${i.edgeTo}`);
  };
  const reset = () => {
    setNodeId(null);
    setEdgeKey(null);
    setDetails(false);
  };

  const groups = [d.edges.filter((e) => e.from === "clients"), d.edges.filter((e) => e.from !== "clients")];
  const badges = useMemo(() => {
    const hops = d.edges;
    return placeBadges(
      hops.flatMap((e) => {
        const a = layout.pos.get(e.from);
        const b = layout.pos.get(e.to);
        const label = edgeLabel(e);
        if (!a || !b || !label) return [];
        const sources = e.from === "clients" ? cols.clients : cols.balancers;
        const targets = e.from === "clients" ? (cols.balancers.length ? cols.balancers : cols.exits) : cols.exits;
        return [
          {
            key: `${e.from}>${e.to}`,
            x1: a.x + BOX.w,
            y1: a.y + BOX.h / 2,
            x2: b.x,
            y2: b.y + BOX.h / 2,
            w: Math.max(72, label.length * 6.4 + 16),
            source: Math.max(
              0,
              sources.findIndex((n) => n.id === e.from),
            ),
            sources: sources.length,
            target: Math.max(
              0,
              targets.findIndex((n) => n.id === e.to),
            ),
            targets: targets.length,
          },
        ];
      }),
    );
  }, [cols.balancers, cols.clients, cols.exits, d.edges, layout]);

  return (
    <>
      <div className="mb-3 flex items-center justify-between gap-3">
        <h2 className="m-0 text-lg">{t("Network topology")}</h2>
        {nodeId || edgeKey ? (
          <button type="button" className={cn(buttonVariants({ variant: "secondary", size: "sm" }))} onClick={reset}>
            {t("Reset selection")}
          </button>
        ) : null}
      </div>
      <div className="overflow-x-auto rounded-xl border border-line bg-surface p-3">
        <svg
          viewBox={`0 0 ${layout.width} ${layout.height}`}
          className="h-auto w-full min-w-[860px]"
          role="img"
          aria-label={t("Network topology")}
        >
          <text x={layout.colX.clients} y={24} className="fill-muted text-[11px] tracking-wide">
            {t("1. ENTRY POINT")}
          </text>
          {cols.balancers.length ? (
            <text x={layout.colX.balancers} y={24} className="fill-muted text-[11px] tracking-wide">
              {t("2. BALANCERS")}
            </text>
          ) : null}
          <text x={layout.colX.exits} y={24} className="fill-muted text-[11px] tracking-wide">
            {t("3. EXIT NODES")}
          </text>
          {groups.flatMap((group) =>
            group.map((e) => {
              const a = layout.pos.get(e.from);
              const b = layout.pos.get(e.to);
              if (!a || !b) return null;
              const on = hops.some((h) => h.from === e.from && h.to === e.to);
              const dim = Boolean(edgeKey) && !on;
              const x1 = a.x + BOX.w;
              const y1 = a.y + BOX.h / 2;
              const x2 = b.x;
              const y2 = b.y + BOX.h / 2;
              const curve = bezier(x1, y1, x2, y2);
              const dest = d.nodes.find((n) => n.id === e.to);
              const stroke = on
                ? TONE[dest?.health === "danger" ? "danger" : dest?.health === "warn" ? "warn" : "ok"]
                : liveEdge(e)
                  ? "#3f9d6a"
                  : "#64748b";
              const label = edgeLabel(e);
              const badge = badges.find((b) => b.key === `${e.from}>${e.to}`);
              const pillW = badge?.w ?? 0;
              return (
                <g
                  key={`${e.from}>${e.to}`}
                  className="cursor-pointer"
                  opacity={dim ? 0.22 : liveEdge(e) || on ? 1 : 0.35}
                  onClick={() => pickEdge(e)}
                >
                  <path d={curve.d} fill="none" stroke="transparent" strokeWidth={16} />
                  <path d={curve.d} fill="none" stroke={stroke} strokeWidth={on ? 3.2 : 1.8} />
                  {label && badge ? (
                    <g transform={`translate(${badge.x} ${badge.y})`}>
                      <rect width={pillW} height={22} rx={11} className="fill-paper stroke-line" strokeWidth={1} />
                      <text x={pillW / 2} y={15} textAnchor="middle" className="fill-ink text-[10px] font-medium">
                        {label}
                      </text>
                    </g>
                  ) : null}
                </g>
              );
            }),
          )}
          {d.nodes.map((n) => {
            const p = layout.pos.get(n.id);
            if (!p) return null;
            return (
              <NodeBox
                key={n.id}
                n={n}
                x={p.x}
                y={p.y}
                on={n.id === nodeId || lit.has(n.id)}
                open={details && n.id === nodeId}
                onClick={() => pickNode(n.id)}
              />
            );
          })}
        </svg>
        <p className="mb-0 mt-3 text-sm text-muted">{t("Click a line for the full route ping, or a node to open its metrics.")}</p>
      </div>
      {edge ? (
        <div
          className={cn(
            "mt-3 rounded-lg border px-4 py-3 text-sm",
            tone === "danger" && "border-danger/40 bg-danger-tint text-danger-text",
            tone === "warn" && "border-warn/40 bg-warn-tint text-warn-text",
            (tone === "ok" || tone === "muted") && "border-green/40 bg-green-tint text-green-text",
          )}
          role="status"
        >
          <p className="m-0 font-medium">
            {t("Full route ping {from} -> {to}: {n}", {
              from: nodeName(d.nodes, hops[0].from),
              to: nodeName(d.nodes, hops[hops.length - 1].to),
              n: pingText(total),
            })}
          </p>
          <p className="mb-0 mt-1">
            {t("Hop breakdown: {hops}", {
              hops: hops.map((h) => `${pingText(h.pingMs)} (${nodeName(d.nodes, h.from)} -> ${nodeName(d.nodes, h.to)})`).join(", "),
            })}
          </p>
        </div>
      ) : null}
      {details && selected ? <Details n={selected} sticky={d.sticky} onClose={() => setDetails(false)} /> : null}
      {d.sticky?.enabled && d.sticky.recent?.length ? (
        <details className="mt-6 rounded-lg border border-line bg-surface p-4">
          <summary className="cursor-pointer text-lg">{t("Recent balancer events")}</summary>
          <ul className="mb-0 mt-3 list-none p-0">
            {d.sticky.recent.map((e) => (
              <li key={`${e.ts}-${e.kind}-${e.entryId}-${e.exitId ?? ""}`} className="py-1 text-sm">
                <span className="mr-2 text-muted tnum">{hourLabel(Date.parse(e.ts))}</span>
                {e.message}
                <span className="text-muted">
                  {" "}
                  {nodeName(d.nodes, e.entryId)}
                  {e.exitId ? ` ${nodeName(d.nodes, e.exitId)}` : ""}
                </span>
              </li>
            ))}
          </ul>
        </details>
      ) : null}
      <Timeline d={d} onPick={pickIncident} />
      {d.inactive?.length ? <InactiveList items={d.inactive} /> : null}
    </>
  );
}

function NodeBox({ n, x, y, on, open, onClick }: { n: TopoNode; x: number; y: number; on: boolean; open: boolean; onClick: () => void }) {
  const { t } = useI18n();
  const quota = n.role === "exit" ? quotaText(n.hosting?.trafficUsedTb, n.hosting?.trafficLimitTb) : null;
  const ping = n.role === "clients" ? t("Online") : pingText(n.pingMs);
  const pingClass =
    n.role === "clients"
      ? "fill-green"
      : pingTone(n.pingMs) === "danger"
        ? "fill-danger"
        : pingTone(n.pingMs) === "warn"
          ? "fill-warn-text"
          : "fill-green";
  const speed = n.role === "balancer" ? speedLong(n.rxMbps, n.txMbps) : speedShort(n.rxMbps, n.txMbps);
  return (
    <g
      transform={`translate(${x} ${y})`}
      className="cursor-pointer"
      onClick={onClick}
      role="button"
      tabIndex={0}
      aria-label={n.role === "clients" ? t("Clients") : n.name}
    >
      <rect
        width={BOX.w}
        height={BOX.h}
        rx={12}
        className={cn("fill-paper stroke-line", on && "stroke-primary")}
        strokeWidth={on ? 2 : 1}
      />
      <circle cx={16} cy={20} r={5} fill={TONE[n.health === "danger" ? "danger" : n.health === "warn" ? "warn" : "ok"]} />
      <text x={28} y={24} className="fill-ink text-[13px] font-semibold">
        {n.role === "clients" ? t("Clients") : n.name}
      </text>
      <text x={12} y={42} className="fill-muted text-[11px]">
        {subtitle(n)}
      </text>
      <line x1={12} y1={52} x2={BOX.w - 12} y2={52} className="stroke-line" />
      <text x={12} y={72} className="fill-ink text-[12px] font-medium">
        {t("{n} users short", { n: n.online ?? 0 })}
      </text>
      <text x={BOX.w - 12} y={72} textAnchor="end" className={cn("text-[12px] font-semibold", pingClass)}>
        {ping}
      </text>
      {n.role !== "clients" ? (
        <>
          <text x={12} y={92} className="fill-muted text-[11px]">
            {speed}
          </text>
          {quota ? (
            <text
              x={BOX.w - 12}
              y={92}
              textAnchor="end"
              className={n.hosting?.overQuota ? "fill-danger text-[11px]" : "fill-muted text-[11px]"}
            >
              {quota}
            </text>
          ) : null}
        </>
      ) : null}
      <text x={12} y={BOX.h - 14} className="fill-muted text-[10px]">
        {open ? `${t("Hide details")} ▲` : `${t("Click for details")} ▼`}
      </text>
    </g>
  );
}

function PropGrid({ rows, danger }: { rows: [string, string][]; danger?: string }) {
  return (
    <dl className="m-0 max-w-xl overflow-hidden rounded-md border border-line">
      {rows.map(([k, v]) => (
        <div key={k} className="grid grid-cols-[minmax(9rem,0.9fr)_1.1fr] border-b border-line-soft last:border-b-0">
          <dt className="bg-subtle px-3 py-2 text-sm text-muted">{k}</dt>
          <dd className={cn("m-0 px-3 py-2 text-sm", danger === k && "text-danger")}>{v}</dd>
        </div>
      ))}
    </dl>
  );
}

function Details({ n, sticky, onClose }: { n: TopoNode; sticky?: Topology["sticky"]; onClose: () => void }) {
  const { t, bytes, percent } = useI18n();
  if (n.role === "clients") {
    return (
      <div className="mt-4">
        <PropGrid rows={[[t("Connected clients"), String(n.online ?? 0)]]} />
      </div>
    );
  }
  const rows: [string, string][] = [
    [t("Users online"), String(n.online ?? 0)],
    [t("Ping to the node"), pingText(n.pingMs)],
    [
      t("Processor"),
      n.cpu == null ? t("No data") : `${percent(n.cpu * 100)}${n.steal != null ? ` (${t("steal")} ${percent(n.steal * 100)})` : ""}`,
    ],
    [t("RAM"), n.memUsed != null && n.memTotal != null ? `${bytes(n.memUsed)} / ${bytes(n.memTotal)}` : t("No data")],
    [t("Traffic"), speedShort(n.rxMbps, n.txMbps)],
    [t("Packet loss"), n.packetLoss == null ? t("No data") : `${n.packetLoss}%${n.tcpRetrans != null ? `, TCP ${n.tcpRetrans}` : ""}`],
  ];
  if (n.role === "balancer") rows.push([t("Healthy exits"), String(n.healthyExits ?? 0)]);
  if (n.role === "balancer" && sticky?.enabled) {
    const ids = new Set(n.serverIds.length ? n.serverIds : [n.id]);
    const rev = sticky.revisions?.find((r) => ids.has(r.entryId) || r.entryId === n.id);
    if (rev) {
      rows.push([
        t("Routing revision"),
        rev.applied
          ? t("Routing revision {applied} of {latest}", { applied: rev.applied, latest: rev.latest })
          : t("Routing revision not applied yet, latest {latest}", { latest: rev.latest }),
      ]);
    }
  }
  if (n.role === "exit" && n.stickyAssigned != null) rows.push([t("Sticky assignments"), String(n.stickyAssigned)]);
  if (n.role === "exit" && n.stickyHealth) rows.push([t("Sticky health"), t(n.stickyHealth)]);
  if (n.role === "exit") rows.push([t("IP block"), blockText(n.blocklist?.status)]);
  rows.push([t("Node uptime"), n.uptime == null ? t("No data") : uptimeText(n.uptime)]);
  return (
    <div className="mt-4 rounded-lg border border-line bg-surface p-4">
      <div className="mb-3 flex items-center justify-between gap-3">
        <h2 className="m-0 text-lg">{n.name}</h2>
        <button type="button" className="text-sm text-muted" onClick={onClose}>
          {t("Hide details")}
        </button>
      </div>
      <PropGrid rows={rows} />
      {n.role === "exit" ? <Hosting n={n} /> : null}
      {n.role === "exit" ? (
        <Link to="/admin" search={{ tab: "users", server: n.filterServerId ?? n.id }} className={cn(buttonVariants(), "mt-4 inline-flex")}>
          {t("User list ({n})", { n: n.online ?? 0 })}
        </Link>
      ) : null}
    </div>
  );
}

function Hosting({ n }: { n: TopoNode }) {
  const { t } = useI18n();
  const h = n.hosting;
  return (
    <div className="mt-4">
      <h3 className="mb-2 text-base">{t("Hosting (Hostkey)")}</h3>
      {!h ? (
        <p className="text-muted">{t("No hosting data")}</p>
      ) : (
        <PropGrid
          rows={[
            [t("Datacenter location"), h.location ?? t("No data")],
            [t("Payment date"), h.dueDate ? t("{date}, {n} days left", { date: h.dueDate, n: h.daysRemaining ?? 0 }) : t("No data")],
            [t("Traffic quota"), quotaText(h.trafficUsedTb, h.trafficLimitTb) ?? t("No data")],
            [
              t("Port limit and shaper"),
              `${h.portMbps == null ? t("No data") : t("{n} Mbit/s", { n: h.portMbps })}${h.shaperActive == null ? "" : h.shaperActive ? `, ${t("shaper on")}` : `, ${t("shaper off")}`}`,
            ],
            [
              t("Rental status"),
              `${h.rentalStatus ?? t("No data")}${h.suspendReason ? ` (${h.suspendReason})` : ""}${h.monthlyTariff ? `, ${h.monthlyTariff}` : ""}${h.hourlyRate ? `, ${h.hourlyRate}` : ""}${h.credit ? `, ${t("credit")} ${h.credit}` : ""}`,
            ],
          ]}
          danger={h.overQuota ? t("Traffic quota") : undefined}
        />
      )}
    </div>
  );
}

function Timeline({ d, onPick }: { d: Topology; onPick: (i: Incident) => void }) {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const marks = timelineMarks(d.now);
  const pick = (i: Incident) => {
    setOpen(true);
    onPick(i);
  };
  return (
    <section className="mt-8">
      <h2 className="mb-3 text-lg">{t("Incident timeline for 24 hours")}</h2>
      <div className="rounded-xl border border-line bg-surface p-4">
        <div className="relative mb-4 h-10">
          <div className="absolute left-0 right-0 top-3 h-px bg-line" />
          {marks.map((m) => (
            <span key={m.label} className="absolute top-5 -translate-x-1/2 text-[11px] text-muted" style={{ left: `${m.pct}%` }}>
              {m.label}
            </span>
          ))}
          <span className="absolute right-0 top-5 text-[11px] text-muted">{t("Now")}</span>
          {d.incidents.map((i) => (
            <button
              key={i.id}
              type="button"
              aria-label={`${hourLabel(Date.parse(i.ts))} ${i.message}`}
              className={cn("absolute top-1.5 h-3 w-3 -translate-x-1/2 rounded-full", i.level === "danger" ? "bg-danger" : "bg-warn")}
              style={{ left: `${incidentPct(i.ts, d.now)}%` }}
              onClick={() => pick(i)}
            />
          ))}
        </div>
        {d.incidents.length === 0 ? (
          <p className="m-0 text-muted">{t("No incidents")}</p>
        ) : (
          <>
            <button type="button" className="text-sm font-medium text-ink-heading" onClick={() => setOpen((v) => !v)}>
              {open ? t("Hide incident list") : t("Show incident list ({n})", { n: d.incidents.length })}
            </button>
            {open ? (
              <ul className="mb-0 mt-3 list-none p-0">
                {d.incidents.map((i) => (
                  <li key={i.id}>
                    <button
                      type="button"
                      aria-label={`${hourLabel(Date.parse(i.ts))} ${i.message}`}
                      className="mb-1 flex w-full items-center gap-3 rounded-md px-2 py-2 text-left hover:bg-hover"
                      onClick={() => pick(i)}
                    >
                      <span className="w-12 shrink-0 text-sm text-muted tnum">{hourLabel(Date.parse(i.ts))}</span>
                      <span className={cn("h-2 w-2 shrink-0 rounded-full", i.level === "danger" ? "bg-danger" : "bg-warn")} />
                      <span className="min-w-0 flex-1 truncate text-sm">{i.message}</span>
                    </button>
                  </li>
                ))}
              </ul>
            ) : null}
          </>
        )}
        <p className="mb-0 mt-3 text-sm text-muted">{t("Click an incident to highlight the node.")}</p>
      </div>
    </section>
  );
}

function InactiveList({ items }: { items: NonNullable<Topology["inactive"]> }) {
  const { t } = useI18n();
  return (
    <details className="mt-6 rounded-lg border border-line bg-surface px-4 py-3">
      <summary className="cursor-pointer text-sm font-medium">{t("Inactive servers")}</summary>
      <ul className="mb-0 mt-3 list-none p-0">
        {items.map((n) => (
          <li key={n.id} className="flex justify-between gap-3 py-1 text-sm">
            <span>{n.name}</span>
            <span className="text-muted">{inactiveLabel(n.reason)}</span>
          </li>
        ))}
      </ul>
    </details>
  );
}

function blockText(status?: string) {
  if (status === "listed") return t("Listed");
  if (status === "subnet") return t("Listed subnet");
  if (status === "throttled") return t("Throttled range");
  if (status === "ok") return t("Not listed");
  return t("No data");
}
