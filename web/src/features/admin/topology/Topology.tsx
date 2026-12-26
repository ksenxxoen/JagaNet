/**
 * The admin topology tab: clients, balancers and exit nodes on one SVG diagram,
 * a details panel, and the 24 hour incident list. Refreshed every 15 seconds while shown.
 */
import { useQuery } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { useMemo, useState } from "react";
import { buttonVariants, ErrorState, Level, Spinner } from "@/components/ui";
import { useVisible } from "@/hooks/useVisible";
import { t, useI18n } from "@/i18n";
import { cn } from "@/lib/cn";
import { topologyQuery } from "../queries";
import {
  BOX,
  columns,
  endToEnd,
  pingText,
  place,
  quotaText,
  routeOf,
  speedText,
  type Incident,
  type TopoEdge,
  type TopoNode,
  type Topology,
} from "./model";

const REFRESH_MS = 15_000;

export default function Topology() {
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
  const layout = useMemo(() => place(d.nodes), [d.nodes]);
  const selected = d.nodes.find((n) => n.id === nodeId) ?? null;
  const edge = d.edges.find((e) => `${e.from}>${e.to}` === edgeKey) ?? null;
  const hops = edge ? routeOf(edge, d.edges) : [];
  const lit = new Set(hops.flatMap((h) => [h.from, h.to]));

  const pickNode = (id: string) => {
    setNodeId(id);
    setEdgeKey(null);
  };
  const pickEdge = (e: TopoEdge) => {
    setEdgeKey(`${e.from}>${e.to}`);
    setNodeId(e.to);
  };
  const pickIncident = (i: Incident) => {
    if (i.nodeId) setNodeId(i.nodeId);
    if (i.edgeFrom && i.edgeTo) setEdgeKey(`${i.edgeFrom}>${i.edgeTo}`);
  };

  return (
    <>
      <div className="overflow-x-auto rounded-lg border border-line bg-surface p-3">
        <svg
          viewBox={`0 0 ${layout.width} ${layout.height}`}
          className="h-auto w-full min-w-[720px]"
          role="img"
          aria-label={t("Network topology")}
        >
          <text x={40} y={24} className="fill-muted text-[11px]">
            {t("1. ENTRY POINT")}
          </text>
          {columns(d.nodes).balancers.length ? (
            <text x={280} y={24} className="fill-muted text-[11px]">
              {t("2. BALANCERS")}
            </text>
          ) : null}
          <text x={columns(d.nodes).balancers.length ? 560 : 280} y={24} className="fill-muted text-[11px]">
            {t("3. EXIT NODES")}
          </text>
          {d.edges.map((e) => {
            const a = layout.pos.get(e.from);
            const b = layout.pos.get(e.to);
            if (!a || !b) return null;
            const on = hops.some((h) => h.from === e.from && h.to === e.to);
            const x1 = a.x + BOX.w;
            const y1 = a.y + BOX.h / 2;
            const x2 = b.x;
            const y2 = b.y + BOX.h / 2;
            return (
              <g key={`${e.from}>${e.to}`} className="cursor-pointer" onClick={() => pickEdge(e)}>
                <line x1={x1} y1={y1} x2={x2} y2={y2} stroke={on ? "currentColor" : "#94a3b8"} strokeWidth={on ? 3 : 1.5} />
                <text x={(x1 + x2) / 2} y={(y1 + y2) / 2 - 6} textAnchor="middle" className="fill-muted text-[10px]">
                  {pingText(e.pingMs)}
                  {e.trafficShare == null ? "" : `, ${Math.round(e.trafficShare * 100)}%`}
                </text>
              </g>
            );
          })}
          {d.nodes.map((n) => {
            const p = layout.pos.get(n.id);
            if (!p) return null;
            return <NodeBox key={n.id} n={n} x={p.x} y={p.y} on={n.id === nodeId || lit.has(n.id)} onClick={() => pickNode(n.id)} />;
          })}
        </svg>
        {edge ? (
          <p className="mb-0 mt-3 text-sm" role="status">
            {t("End to end ping: {n}", { n: pingText(endToEnd(hops)) })}
            {hops.map((h) => ` ${h.from} / ${h.to} ${pingText(h.pingMs)}`).join("")}
          </p>
        ) : null}
      </div>
      {selected ? <Details n={selected} /> : <p className="mt-3 text-muted">{t("Select a node to see its details")}</p>}
      <h2 className="mb-2 mt-6 text-lg">{t("Incidents in 24 hours")}</h2>
      {d.incidents.length === 0 ? (
        <p className="text-muted">{t("No incidents")}</p>
      ) : (
        <ul className="m-0 list-none p-0">
          {d.incidents.map((i) => (
            <li key={i.id}>
              <button
                type="button"
                className="mb-1 w-full rounded border border-line bg-surface px-3 py-2 text-left"
                onClick={() => pickIncident(i)}
              >
                <Level tone={i.level === "danger" ? "danger" : "warn"}>{i.message}</Level>
                <span className="ml-2 text-sm text-muted">{i.ts}</span>
              </button>
            </li>
          ))}
        </ul>
      )}
    </>
  );
}

function NodeBox({ n, x, y, on, onClick }: { n: TopoNode; x: number; y: number; on: boolean; onClick: () => void }) {
  const { t } = useI18n();
  const quota = n.role === "exit" ? quotaText(n.hosting?.trafficUsedTb, n.hosting?.trafficLimitTb) : null;
  return (
    <g
      transform={`translate(${x} ${y})`}
      className="cursor-pointer"
      onClick={onClick}
      role="button"
      tabIndex={0}
      aria-label={n.role === "clients" ? t("Clients") : n.name}
    >
      <rect width={BOX.w} height={BOX.h} rx={8} className={cn("fill-paper stroke-line", on && "stroke-primary")} strokeWidth={on ? 2 : 1} />
      <text x={10} y={18} className="fill-ink text-[12px] font-medium">
        {n.role === "clients" ? t("Clients") : n.name}
      </text>
      {n.role === "exit" && n.location ? (
        <text x={10} y={34} className="fill-muted text-[10px]">
          {n.location}
        </text>
      ) : null}
      {n.role === "clients" ? (
        <text x={10} y={52} className="fill-ink text-[11px]">
          {t("Connected clients")}: {n.online ?? 0}
        </text>
      ) : (
        <>
          <text x={10} y={50} className="fill-ink text-[11px]">
            {t("Users online")}: {n.online ?? 0}
          </text>
          <text x={10} y={64} className="fill-ink text-[11px]">
            {t("Ping")}: {pingText(n.pingMs)}
          </text>
          <text x={10} y={78} className="fill-ink text-[11px]">
            {speedText(n.rxMbps, n.txMbps)}
          </text>
        </>
      )}
      {quota ? (
        <text x={10} y={90} className={n.hosting?.overQuota ? "fill-danger text-[10px]" : "fill-muted text-[10px]"}>
          {quota}
        </text>
      ) : null}
    </g>
  );
}

function Details({ n }: { n: TopoNode }) {
  const { t, bytes, percent } = useI18n();
  if (n.role === "clients") {
    return (
      <dl className="mt-4 grid max-w-md grid-cols-2 gap-2">
        <dt>{t("Connected clients")}</dt>
        <dd>{n.online ?? 0}</dd>
      </dl>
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
    [t("Traffic"), speedText(n.rxMbps, n.txMbps)],
    [t("Packet loss"), n.packetLoss == null ? t("No data") : `${n.packetLoss}%${n.tcpRetrans != null ? `, TCP ${n.tcpRetrans}` : ""}`],
  ];
  if (n.role === "balancer") rows.push([t("Healthy exits"), String(n.healthyExits ?? 0)]);
  if (n.role === "exit") rows.push([t("IP block"), blockText(n.blocklist?.status)]);
  rows.push([t("Node uptime"), n.uptime == null ? t("No data") : t("{n} s", { n: n.uptime })]);
  return (
    <div className="mt-4">
      <h2 className="mb-2 text-lg">{n.name}</h2>
      <dl className="grid max-w-xl grid-cols-2 gap-2">
        {rows.map(([k, v]) => (
          <div key={k} className="contents">
            <dt className="text-muted">{k}</dt>
            <dd className="m-0">{v}</dd>
          </div>
        ))}
      </dl>
      {n.role === "exit" ? <Hosting n={n} /> : null}
      {n.role === "exit" ? (
        <Link to="/admin" search={{ tab: "users", server: n.id }} className={cn(buttonVariants(), "mt-4 inline-flex")}>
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
        <dl className="grid max-w-xl grid-cols-2 gap-2">
          <dt className="text-muted">{t("Datacenter location")}</dt>
          <dd className="m-0">{h.location ?? t("No data")}</dd>
          <dt className="text-muted">{t("Payment date")}</dt>
          <dd className="m-0">{h.dueDate ? t("{date}, {n} days left", { date: h.dueDate, n: h.daysRemaining ?? 0 }) : t("No data")}</dd>
          <dt className="text-muted">{t("Traffic quota")}</dt>
          <dd className={cn("m-0", h.overQuota && "text-danger")}>{quotaText(h.trafficUsedTb, h.trafficLimitTb) ?? t("No data")}</dd>
          <dt className="text-muted">{t("Port limit and shaper")}</dt>
          <dd className="m-0">
            {h.portMbps == null ? t("No data") : t("{n} Mbit/s", { n: h.portMbps })}
            {h.shaperActive == null ? "" : h.shaperActive ? `, ${t("shaper on")}` : `, ${t("shaper off")}`}
          </dd>
          <dt className="text-muted">{t("Rental status")}</dt>
          <dd className="m-0">
            {h.rentalStatus ?? t("No data")}
            {h.suspendReason ? ` (${h.suspendReason})` : ""}
            {h.monthlyTariff ? `, ${h.monthlyTariff}` : ""}
            {h.hourlyRate ? `, ${h.hourlyRate}` : ""}
            {h.credit ? `, ${t("credit")} ${h.credit}` : ""}
          </dd>
        </dl>
      )}
    </div>
  );
}

function blockText(status?: string) {
  if (status === "listed") return t("Listed");
  if (status === "subnet") return t("Listed subnet");
  if (status === "throttled") return t("Throttled range");
  if (status === "ok") return t("Not listed");
  return t("No data");
}
