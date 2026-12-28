/**
 * #/analytics: the owner's traffic analytics. The period is ?period=
 * (remembered as anPeriod); the tabs "Servers" and "Users" (?view=users, searched with ?q=); a
 * server's page (?server=) and a person's (?user=) with breadcrumbs back to the list. Every view
 * shows the traffic in numbers, the bars by hour or day (BitTorrent on top of the rest) and a table.
 */
import { useQuery } from "@tanstack/react-query";
import { Link, useSearch } from "@tanstack/react-router";
import { type ReactNode } from "react";
import { type Schema } from "@/api/typed";
import { DataTable } from "@/components/admin/DataTable";
import { Breadcrumbs } from "@/components/Breadcrumbs";
import { DayBars } from "@/components/charts/DayBars";
import { Page, PageHeader, Section } from "@/components/layout";
import { PeriodPicker } from "@/components/PeriodPicker";
import { LinkTabs } from "@/components/LinkTabs";
import { ErrorState, KpiGrid, Spinner, type KpiItem } from "@/components/ui";
import { usePersistedSearch } from "@/hooks/usePersistedSearch";
import { useI18n } from "@/i18n";
import { clock, formatShortDate, localDay } from "@/i18n/format";
import {
  ANALYTICS_PERIODS,
  analyticsPeriods,
  devCount,
  isOnline,
  PlanBadge,
  torrentShare,
  total,
  userName,
  type AnalyticsPeriod,
  type Split,
} from "./model";
import { overviewQuery, serverQuery } from "./queries";
import { UserAnalyticsCard } from "./UserAnalyticsCard";
import { UsersAnalytics } from "./UsersAnalytics";

export function Analytics() {
  const { t } = useI18n();
  const [period, setPeriod] = usePersistedSearch("period", "anPeriod", "7d", ANALYTICS_PERIODS);
  const { server, user, view } = useSearch({ strict: false }) as { server?: string; user?: string; view?: string };
  const p = period as AnalyticsPeriod;
  const people = view === "users" || !!user;
  return (
    <Page>
      <PageHeader title={t("Analytics")} actions={<PeriodPicker options={analyticsPeriods()} value={p} onChange={(k) => setPeriod(k)} />} />
      <LinkTabs
        label={t("Analytics")}
        items={[
          { link: { to: "/analytics", search: { period: p } }, label: t("Servers"), on: !people },
          { link: { to: "/analytics", search: { period: p, view: "users" } }, label: t("Users"), on: people },
        ]}
      />
      {server ? (
        <ServerView id={server} period={p} />
      ) : user ? (
        <UserAnalyticsCard id={user} period={p} />
      ) : view === "users" ? (
        <UsersAnalytics period={p} />
      ) : (
        <Overview period={p} />
      )}
    </Page>
  );
}

/** The query's error or spinner, or the view. */
function Loaded<T>({
  q,
  children,
}: {
  q: { data?: T; isError: boolean; error: unknown; refetch: () => unknown };
  children: (d: T) => ReactNode;
}) {
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  if (q.data === undefined) return <Spinner />;
  return <>{children(q.data)}</>;
}

/** Traffic in numbers: the total (down and up) and the BitTorrent share, then the view's own tiles. */
function TrafficTiles({ s, extra }: { s: Split; extra: KpiItem[] }) {
  const { t, bytes, num } = useI18n();
  const all = total(s);
  return (
    <KpiGrid
      items={[
        { label: t("Traffic"), value: bytes(all), note: `${t("Down")} ${bytes(s.down)}, ${t("up").toLowerCase()} ${bytes(s.up)}` },
        {
          label: t("Torrents"),
          value: all ? `${num(((s.torrentDown + s.torrentUp) / all) * 100)}%` : "0%",
          note: bytes(s.torrentDown + s.torrentUp),
        },
        ...extra,
      ]}
    />
  );
}

/** Bars by hour or day: BitTorrent on top of the rest. */
function TrafficBars({ points, bucket }: { points: Schema<"TrafficPoint">[]; bucket: string }) {
  const { t, bytes, date, dateTime, lang } = useI18n();
  const hourly = bucket === "hour";
  const rows = points.map((p) => ({ day: p.ts, other: Math.max(0, p.down + p.up - p.torrent), torrent: p.torrent }));
  return (
    <DayBars
      title={t("Traffic")}
      days={rows}
      series={[
        { key: "other", label: t("Other") },
        { key: "torrent", label: t("Torrents") },
      ]}
      stacked
      format={bytes}
      axis={bytes}
      label={(r) => (hourly ? clock(r.day) : formatShortDate(lang, localDay(r.day)))}
      heading={(r) => (hourly ? dateTime(r.day) : date(localDay(r.day)))}
    />
  );
}

/** The BitTorrent share as a short bar and a percentage; "no data" when the node does not classify traffic. */
function TorrentCell({ s, classes }: { s: Split; classes?: string }) {
  const { t, num } = useI18n();
  if (classes && classes !== "ok")
    return (
      <span className="text-muted" title={classes}>
        {t("no data")}
      </span>
    );
  const p = torrentShare(s);
  if (p == null) return <span className="text-muted">0%</span>;
  return (
    <span className="inline-flex items-center gap-2">
      <span aria-hidden="true" className="h-1.5 w-14 overflow-hidden rounded bg-line-soft">
        {p > 0 ? <span className="block h-full rounded bg-accent" style={{ width: `${Math.max(2, p)}%` }} /> : null}
      </span>
      <span className={p >= 50 ? "font-semibold text-warn-text" : p > 0 ? "" : "text-muted"}>{num(p)}%</span>
    </span>
  );
}

function Seen({ at }: { at?: string }) {
  const { t, dateTime } = useI18n();
  if (!at) return <span className="text-muted">{t("never")}</span>;
  if (isOnline(at)) return <span className="text-green-text">{t("online")}</span>;
  return <>{dateTime(at)}</>;
}

const ServerLink = ({ id, period, children }: { id: string; period: AnalyticsPeriod; children: ReactNode }) => (
  <Link to="/analytics" search={{ period, server: id }} className="font-semibold text-link">
    {children}
  </Link>
);

function Overview({ period }: { period: AnalyticsPeriod }) {
  const { t, tp, bytes } = useI18n();
  const q = useQuery(overviewQuery(period));
  return (
    <Loaded q={q}>
      {(r) => (
        <>
          <TrafficTiles
            s={r.totals}
            extra={[
              { label: t("Users"), value: r.users, note: tp(r.activeDevices, "{n} device|{n} devices") },
              { label: t("Online"), value: r.online },
            ]}
          />
          <TrafficBars points={r.points} bucket={r.bucket} />
          <Section title={t("Servers")} className="mt-8">
            <DataTable
              inUrl
              label={t("Servers")}
              // Switched-off servers after the working ones, as before.
              rows={[...r.servers.filter((s) => s.active), ...r.servers.filter((s) => !s.active)]}
              rowKey={(s) => s.id}
              rowClassName={(s) => (s.active ? undefined : "text-muted")}
              empty={t("No data yet.")}
              pageSize={0}
              columns={[
                {
                  key: "name",
                  header: t("Server"),
                  sort: (s) => s.name,
                  cell: (s) => (
                    <>
                      <ServerLink id={s.id} period={period}>
                        {s.name}
                      </ServerLink>
                      <div className="text-muted">
                        {s.city}, {s.countryCode}
                      </div>
                    </>
                  ),
                },
                { key: "users", header: t("Users"), optional: true, sort: (s) => s.users, cell: (s) => s.users },
                {
                  key: "devices",
                  header: t("Devices"),
                  title: t("Active of all"),
                  optional: true,
                  sort: (s) => s.activeDevices,
                  cell: (s) => devCount(s.activeDevices, s.devices),
                },
                { key: "online", header: t("Online"), optional: true, sort: (s) => s.online, cell: (s) => s.online },
                { key: "traffic", header: t("Traffic"), sort: (s) => total(s.traffic), cell: (s) => bytes(total(s.traffic)) },
                {
                  key: "torrents",
                  header: t("Torrents"),
                  sort: (s) => torrentShare(s.traffic),
                  cell: (s) => <TorrentCell s={s.traffic} classes={s.classes} />,
                },
              ]}
            />
          </Section>
        </>
      )}
    </Loaded>
  );
}

function UserTable({
  users,
  period,
  withServers,
  inUrl,
}: {
  users: Schema<"AnalyticsUser">[];
  period: AnalyticsPeriod;
  withServers: boolean;
  inUrl?: boolean;
}) {
  const { t, bytes } = useI18n();
  return (
    <DataTable
      inUrl={inUrl}
      label={t("Users")}
      rows={users}
      rowKey={(u) => u.id}
      empty={t("No users")}
      columns={[
        {
          key: "user",
          header: t("User"),
          sort: (u) => userName(u),
          cell: (u) => (
            <>
              <Link to="/analytics" search={{ period, user: u.id }} className="font-semibold text-link">
                {userName(u)}
              </Link>
              {u.name !== u.email && !u.email.endsWith(".invalid") ? <div className="text-muted">{u.email}</div> : null}
            </>
          ),
        },
        { key: "plan", header: t("Plan"), optional: true, sort: (u) => u.plan, cell: (u) => <PlanBadge plan={u.plan} /> },
        {
          key: "devices",
          header: t("Devices"),
          title: t("Active of all"),
          optional: true,
          sort: (u) => u.activeDevices,
          cell: (u) => devCount(u.activeDevices, u.devices),
        },
        ...(withServers
          ? [{ key: "servers", header: t("Servers"), optional: true, cell: (u: Schema<"AnalyticsUser">) => u.servers.join(", ") }]
          : []),
        { key: "traffic", header: t("Traffic"), sort: (u) => total(u.traffic), cell: (u) => bytes(total(u.traffic)) },
        { key: "torrents", header: t("Torrents"), sort: (u) => torrentShare(u.traffic), cell: (u) => <TorrentCell s={u.traffic} /> },
        { key: "seen", header: t("Last seen"), optional: true, sort: (u) => u.lastSeenAt, cell: (u) => <Seen at={u.lastSeenAt} /> },
      ]}
    />
  );
}

function ServerView({ id, period }: { id: string; period: AnalyticsPeriod }) {
  const { t, tp } = useI18n();
  const q = useQuery(serverQuery(id, period));
  return (
    <Loaded q={q}>
      {(r) => (
        <>
          <Breadcrumbs items={[{ label: t("All servers"), link: { to: "/analytics", search: { period } } }, { label: r.server.name }]} />
          <div className="mb-4 flex flex-wrap items-baseline gap-3">
            <h2 className="m-0 text-[22px]">{r.server.name}</h2>
            <span className="text-muted">
              {r.server.city}, {r.server.countryCode}
            </span>
          </div>
          <TrafficTiles
            s={r.server.traffic}
            extra={[
              { label: t("Users"), value: r.server.users, note: tp(r.server.devices, "{n} device|{n} devices") },
              { label: t("Online"), value: r.server.online },
            ]}
          />
          <TrafficBars points={r.points} bucket={r.bucket} />
          <Section title={t("Users on this server")} className="mt-8">
            <UserTable users={r.users} period={period} withServers={false} inUrl />
          </Section>
        </>
      )}
    </Loaded>
  );
}
