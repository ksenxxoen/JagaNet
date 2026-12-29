/** Users list of the analytics: commercial or technical mode, filters, KPIs and server-side pages. */
import { useQuery } from "@tanstack/react-query";
import { Link, useNavigate, useSearch } from "@tanstack/react-router";
import { Card, Chips, ErrorState, Select, Spinner, Table, Td, Th } from "@/components/ui";
import { SearchBox } from "@/components/SearchBox";
import { useI18n } from "@/i18n";
import { cn } from "@/lib/cn";
import { store } from "@/lib/storage";
import { SegmentBadge } from "./SegmentBadge";
import { isOnline, torrentShare, total, userName, type AnalyticsPeriod, type UserMode } from "./model";
import { usersAnalyticsQuery } from "./queries";
import { UsersChart } from "./UsersChart";
import { SAMPLE_DAYS, parseSeries, type SeriesKey } from "./usersChartSample";
import type { Schema } from "@/api/typed";

type User = Schema<"AnalyticsUser">;

const COMMERCIAL_SORTS = [
  ["-ltv", "LTV"],
  ["-payments", "Payments"],
  ["-expires", "Expires"],
  ["-referrals", "Referrals"],
] as const;
const TECHNICAL_SORTS = [
  ["-traffic", "Traffic"],
  ["-activeDays", "Active days"],
  ["-ips", "IPs"],
  ["-failures", "Failures"],
  ["-torrent", "Torrents"],
] as const;

export function UsersAnalytics({ period }: { period: AnalyticsPeriod }) {
  const { t, tp, money, bytes, num } = useI18n();
  const nav = useNavigate();
  const s = useSearch({ strict: false }) as Record<string, string | undefined>;
  const mode: UserMode = s.mode === "technical" ? "technical" : "commercial";
  const page = Math.max(1, Number.parseInt(s.page ?? "1", 10) || 1);
  const sort = s.sort || (mode === "technical" ? "-traffic" : "-ltv");
  const chartOn = s.chart === "1" || (!s.chart && store.get("anUsersChart") === "1");
  const splitOn = chartOn && mode === "commercial" && s.split === "source";
  const series = parseSeries(s.series, mode);
  const filtersOn = !!(
    s.q ||
    s.segment ||
    s.subStatus ||
    s.payment ||
    s.source ||
    s.activity ||
    s.client ||
    s.protocol ||
    s.ipLimit ||
    s.torrent ||
    s.online
  );
  const q = useQuery(
    usersAnalyticsQuery({
      period,
      q: s.q ?? "",
      mode,
      sort,
      page,
      segment: s.segment,
      subStatus: s.subStatus,
      payment: s.payment,
      source: s.source,
      activity: s.activity,
      client: s.client,
      protocol: s.protocol,
      ipLimit: s.ipLimit,
      torrent: s.torrent,
      online: s.online === "online" || s.online === "offline" || s.online === "never" ? s.online : undefined,
    }),
  );

  const set = (patch: Record<string, string | undefined>, resetPage = true) => {
    const next: Record<string, string | undefined> = { ...s, view: "users", period, ...patch };
    if (resetPage) next.page = undefined;
    if (patch.chart === "1") store.set("anUsersChart", "1");
    if (patch.chart === "0") store.set("anUsersChart", "0");
    void nav({ to: "/analytics", search: Object.fromEntries(Object.entries(next).filter(([, v]) => v)) });
  };

  const reset = () => void nav({ to: "/analytics", search: { period, view: "users", mode } });

  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  if (!q.data) return <Spinner />;
  const r = q.data;
  const pages = Math.max(1, Math.ceil((r.total || 0) / (r.pageSize || 10)));
  const last = SAMPLE_DAYS[SAMPLE_DAYS.length - 1];
  const sampleNew = SAMPLE_DAYS.reduce((a, d) => a + d.newUsers, 0);
  const samplePay = SAMPLE_DAYS.reduce((a, d) => a + d.paySumMinor, 0);
  const sampleOrders = SAMPLE_DAYS.reduce((a, d) => a + d.payCount, 0);
  const sampleTraffic = SAMPLE_DAYS.reduce((a, d) => a + d.trafficBytes, 0);
  const commercial = chartOn
    ? {
        usersTotal: 269,
        usersNew: sampleNew,
        paidActive: last.paidActive,
        paidSharePct: (last.paidActive / 269) * 100,
        trialActive: last.trial,
        ltvMinor: samplePay,
        avgCheckMinor: sampleOrders ? Math.round(samplePay / sampleOrders) : 0,
        paidOrders: sampleOrders,
        churnRisk: last.churnRisk ?? 0,
        hotLeads: last.hotLeads ?? 0,
      }
    : r.commercialSummary;
  const technical = chartOn
    ? {
        onlineNow: last.onlinePeak,
        usersTotal: 269,
        traffic: { down: Math.round(sampleTraffic * 0.82), up: Math.round(sampleTraffic * 0.18), torrentDown: 0, torrentUp: 0 },
        torrentSharePct: 4.2,
        torrentHeavyUsers: 3,
        ipLimitUsers: last.violations ?? 0,
      }
    : r.technicalSummary;

  return (
    <>
      <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
        <div className="flex flex-wrap gap-2">
          <ModeBtn on={mode === "commercial"} onClick={() => set({ mode: "commercial", sort: "-ltv" })}>
            {t("Commerce and marketing")}
          </ModeBtn>
          <ModeBtn on={mode === "technical"} onClick={() => set({ mode: "technical", sort: "-traffic" })}>
            {t("Technical")}
          </ModeBtn>
        </div>
        <p className="m-0 text-sm text-muted">
          {mode === "commercial"
            ? t("Money, subscriptions, acquisition, funnel and communication with the bot")
            : t("Traffic, activity, clients, devices, IP and connection quality")}
        </p>
      </div>

      {mode === "commercial" && commercial ? (
        <div className="mb-4 grid grid-cols-2 gap-3 lg:grid-cols-4">
          <Kpi label={t("Users total")} value={num(commercial.usersTotal, 0)} note={t("+{n} in the period", { n: commercial.usersNew })} />
          <Kpi
            label={t("Active paid")}
            value={num(commercial.paidActive, 0)}
            note={t("{p}% of all, {n} on trial", { p: num(commercial.paidSharePct), n: commercial.trialActive })}
          />
          <Kpi
            label={t("Total LTV")}
            value={money(commercial.ltvMinor, "RUB")}
            note={t("average check {m}, {n} payments", { m: money(commercial.avgCheckMinor, "RUB"), n: commercial.paidOrders })}
          />
          <Kpi
            label={t("Churn risk / Hot leads")}
            value={`${commercial.churnRisk} / ${commercial.hotLeads}`}
            note={t("Subscription ending or ended without payment")}
          />
        </div>
      ) : null}
      {mode === "technical" && technical ? (
        <div className="mb-4 grid grid-cols-2 gap-3 lg:grid-cols-4">
          <Kpi label={t("Currently online")} value={num(technical.onlineNow, 0)} note={t("of {n} users", { n: technical.usersTotal })} />
          <Kpi
            label={t("Traffic in the period")}
            value={bytes(total(technical.traffic))}
            note={`${t("Down")} ${bytes(technical.traffic.down)}, ${t("up")} ${bytes(technical.traffic.up)}`}
          />
          <Kpi
            label={t("Torrent share")}
            value={`${num(technical.torrentSharePct)}%`}
            note={tp(technical.torrentHeavyUsers, "{n} user over 20%|{n} users over 20%")}
          />
          <Kpi
            label={t("IP limit breaches")}
            value={num(technical.ipLimitUsers, 0)}
            note={t("users with rejects or kicks in the period")}
          />
        </div>
      ) : null}

      <Card className="mb-4 p-4">
        <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
          <div className="text-xs font-semibold uppercase tracking-wide text-muted">
            {mode === "commercial" ? t("Commerce and marketing filters") : t("Technical filters")}
          </div>
          <div className="flex flex-wrap items-center gap-3 text-sm">
            <span>{t("Found {n}", { n: r.total })}</span>
            <Chips
              label={t("View")}
              items={[
                { key: "table", label: t("Table") },
                { key: "chart", label: t("Chart") },
              ]}
              value={chartOn ? "chart" : "table"}
              onChange={(k) => set({ chart: k === "chart" ? "1" : "0", split: k === "chart" ? s.split : undefined }, false)}
            />
            <button type="button" className="text-link" onClick={reset}>
              {t("Reset filters")}
            </button>
          </div>
        </div>
        <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4 xl:grid-cols-7">
          <label className="text-xs text-muted">
            {t("Search")}
            <SearchBox label={t("Search")} placeholder={t("@username, e-mail or ID")} className="mt-1" />
          </label>
          {mode === "commercial" ? (
            <>
              <Filter
                label={t("Segment")}
                value={s.segment}
                onChange={(v) => set({ segment: v })}
                options={[
                  ["", t("All")],
                  ["vip", t("VIP")],
                  ["loyal", t("Loyal")],
                  ["churn_risk", t("Churn risk")],
                  ["hot_lead", t("Hot lead")],
                  ["abuse", t("Abuse")],
                  ["new", t("New")],
                ]}
              />
              <Filter
                label={t("Subscription status")}
                value={s.subStatus}
                onChange={(v) => set({ subStatus: v })}
                options={[
                  ["", t("All")],
                  ["active", t("Active")],
                  ["trial", t("Free period")],
                  ["expiring_soon", t("Expiring soon")],
                  ["expired", t("Expired")],
                  ["free", t("Free")],
                  ["none", t("No subscription")],
                ]}
              />
              <Filter
                label={t("Payments")}
                value={s.payment}
                onChange={(v) => set({ payment: v })}
                options={[
                  ["", t("All")],
                  ["paid", t("Paid")],
                  ["unpaid", t("Unpaid")],
                  ["abandoned", t("Abandoned order")],
                  ["renewed", t("Renewed")],
                ]}
              />
              <Filter
                label={t("Source")}
                value={s.source}
                onChange={(v) => set({ source: v })}
                options={[
                  ["", t("All")],
                  ["referral", t("Referral")],
                  ["telegram", t("Telegram")],
                  ["web", t("Website")],
                  ["ads", t("Ads")],
                ]}
              />
              <Filter
                label={t("Activity")}
                value={s.activity}
                onChange={(v) => set({ activity: v })}
                options={[
                  ["", t("All")],
                  ["online", t("Online")],
                  ["recent", t("Seen in 7 days")],
                  ["idle", t("Idle")],
                  ["never", t("Never connected")],
                ]}
              />
              <Filter
                label={t("Sort")}
                value={sort}
                onChange={(v) => set({ sort: v || "-ltv" }, false)}
                options={COMMERCIAL_SORTS.map(([k, l]) => [k, t(l)])}
              />
            </>
          ) : (
            <>
              <Filter
                label={t("Online status")}
                value={s.online}
                onChange={(v) => set({ online: v })}
                options={[
                  ["", t("All")],
                  ["online", t("Online")],
                  ["offline", t("Offline")],
                ]}
              />
              <Filter
                label={t("Client / OS")}
                value={s.client}
                onChange={(v) => set({ client: v })}
                options={[
                  ["", t("All")],
                  ["happ", "Happ"],
                  ["v2rayn", "v2rayN"],
                  ["v2rayng", "v2rayNG"],
                  ["clash", "Clash"],
                  ["ios", "iOS"],
                  ["android", "Android"],
                  ["windows", "Windows"],
                  ["macos", "macOS"],
                  ["unknown", t("Unknown")],
                ]}
              />
              <Filter
                label={t("Protocol")}
                value={s.protocol}
                onChange={(v) => set({ protocol: v })}
                options={[
                  ["", t("All")],
                  ["vless", "VLESS"],
                  ["amneziawg", "AmneziaWG"],
                  ["wireguard", "WireGuard"],
                ]}
              />
              <Filter
                label={t("IP limit")}
                value={s.ipLimit}
                onChange={(v) => set({ ipLimit: v })}
                options={[
                  ["", t("All")],
                  ["ok", t("Within limit")],
                  ["rejects", t("Rejects")],
                  ["kicks", t("Kicks")],
                  ["any", t("Any breach")],
                ]}
              />
              <Filter
                label={t("Torrents")}
                value={s.torrent}
                onChange={(v) => set({ torrent: v })}
                options={[
                  ["", t("All")],
                  ["none", t("None")],
                  ["low", t("Under 20%")],
                  ["high", t("20% and more")],
                ]}
              />
              <Filter
                label={t("Sort")}
                value={sort}
                onChange={(v) => set({ sort: v || "-traffic" }, false)}
                options={TECHNICAL_SORTS.map(([k, l]) => [k, t(l)])}
              />
            </>
          )}
        </div>
      </Card>

      {chartOn ? (
        <UsersChart
          mode={mode}
          series={series}
          onSeries={(keys: SeriesKey[]) => set({ series: keys.join(",") }, false)}
          split={splitOn}
          onSplit={(on) => set({ split: on ? "source" : undefined }, false)}
          filtersOn={filtersOn}
        />
      ) : (
        <div className="overflow-x-auto">
          <Table>
            <thead>
              <tr>
                {mode === "commercial" ? (
                  <>
                    <Th>{t("User")}</Th>
                    <Th>{t("Subscription and remainder")}</Th>
                    <Th>{t("LTV and payments")}</Th>
                    <Th>{t("Source / referrals")}</Th>
                    <Th>{t("Funnel / bot")}</Th>
                  </>
                ) : (
                  <>
                    <Th>{t("User")}</Th>
                    <Th>{t("Traffic")}</Th>
                    <Th>{t("Activity")}</Th>
                    <Th>{t("Client and subscription")}</Th>
                    <Th>{t("Devices and IP")}</Th>
                    <Th>{t("Quality")}</Th>
                  </>
                )}
              </tr>
            </thead>
            <tbody>
              {r.users.length === 0 ? (
                <tr>
                  <Td colSpan={mode === "commercial" ? 5 : 6}>{t("No users")}</Td>
                </tr>
              ) : (
                r.users.map((u) => (
                  <tr key={u.id}>
                    <Td>
                      <UserCell u={u} period={period} mode={mode} />
                    </Td>
                    {mode === "commercial" ? <CommercialCells u={u} /> : <TechnicalCells u={u} />}
                  </tr>
                ))
              )}
            </tbody>
          </Table>
        </div>
      )}

      {chartOn ? null : (
        <div className="mt-3 flex flex-wrap items-center justify-between gap-3 text-sm text-muted">
          <span>{t("Showing {n} of {m} users", { n: r.users.length, m: r.total })}</span>
          <div className="flex items-center gap-2">
            <button
              type="button"
              className="rounded border border-line px-2 py-1"
              disabled={page <= 1}
              onClick={() => set({ page: String(page - 1) }, false)}
            >
              ‹
            </button>
            <span>{t("Page {n} of {m}", { n: page, m: pages })}</span>
            <button
              type="button"
              className="rounded border border-line px-2 py-1"
              disabled={page >= pages}
              onClick={() => set({ page: String(page + 1) }, false)}
            >
              ›
            </button>
          </div>
        </div>
      )}
    </>
  );
}

function ModeBtn({ on, onClick, children }: { on: boolean; onClick: () => void; children: string }) {
  return (
    <button
      type="button"
      onClick={onClick}
      className={cn("rounded-full px-3 py-1.5 text-sm font-semibold", on ? "bg-primary text-white" : "bg-subtle text-muted")}
    >
      {children}
    </button>
  );
}

function Kpi({ label, value, note }: { label: string; value: string; note: string }) {
  return (
    <Card className="p-4">
      <div className="text-[13px] text-muted">{label}</div>
      <div className="mt-1 text-2xl font-extrabold text-ink-heading tnum">{value}</div>
      <div className="mt-0.5 text-xs text-muted">{note}</div>
    </Card>
  );
}

function Filter({
  label,
  value,
  onChange,
  options,
}: {
  label: string;
  value?: string;
  onChange: (v: string | undefined) => void;
  options: Array<readonly [string, string] | [string, string]>;
}) {
  return (
    <label className="text-xs text-muted">
      {label}
      <Select className="mt-1" value={value ?? ""} onChange={(e) => onChange(e.target.value || undefined)} aria-label={label}>
        {options.map(([k, l]) => (
          <option key={k || "all"} value={k}>
            {l}
          </option>
        ))}
      </Select>
    </label>
  );
}

function initials(u: User) {
  const n = userName(u);
  const parts = n.replace("@", "").split(/\s+/).filter(Boolean);
  return ((parts[0]?.[0] ?? "") + (parts[1]?.[0] ?? "")).toUpperCase() || "?";
}

function UserCell({ u, period, mode }: { u: User; period: AnalyticsPeriod; mode: UserMode }) {
  const { t } = useI18n();
  const online = u.online || (u.lastSeenAt ? isOnline(u.lastSeenAt) : false);
  return (
    <div className="flex items-start gap-2">
      <span className="mt-0.5 flex size-8 shrink-0 items-center justify-center rounded-full bg-subtle text-xs font-bold">
        {initials(u)}
      </span>
      <div>
        <Link to="/analytics" search={{ period, user: u.id, mode }} className="font-semibold text-link">
          {userName(u)}
        </Link>
        <div className="text-muted">
          {u.telegramUsername ? `@${u.telegramUsername.replace(/^@/, "")}` : u.email.endsWith(".invalid") ? t("no data") : u.email}
        </div>
        <div className="mt-1 flex flex-wrap gap-1">
          <span className={cn("text-xs", online ? "text-green-text" : "text-muted")}>{online ? t("online") : t("offline")}</span>
          {(u.commercial?.segments ?? []).slice(0, 2).map((seg) => (
            <SegmentBadge key={seg} seg={seg} tone={seg === "vip" ? "danger" : seg === "abuse" || seg === "churn_risk" ? "warn" : "ok"} />
          ))}
        </div>
      </div>
    </div>
  );
}

function CommercialCells({ u }: { u: User }) {
  const { t, money, date } = useI18n();
  const c = u.commercial;
  if (!c)
    return (
      <>
        <Td>{t("no data")}</Td>
        <Td>{t("no data")}</Td>
        <Td>{t("no data")}</Td>
        <Td>{t("no data")}</Td>
      </>
    );
  return (
    <>
      <Td>
        <div className="font-semibold">{c.planName || statusLabel(c.subStatus, t)}</div>
        <div className="text-muted">
          {c.expiresAt
            ? `${t("until {d}", { d: date(c.expiresAt) })}${c.daysLeft != null ? `, ${t("{n} days left", { n: c.daysLeft })}` : ""}`
            : t("never subscribed")}
        </div>
        {c.subStatus === "expiring_soon" ? <div className="text-warn-text">{t("Expires in {n} days", { n: c.daysLeft ?? 0 })}</div> : null}
        {c.subStatus === "expired" && c.daysSinceExpiry != null ? (
          <div className="text-muted">{t("Expired {n} days ago", { n: c.daysSinceExpiry })}</div>
        ) : null}
      </Td>
      <Td>
        <div className="font-semibold">{money(c.ltvMinor, "RUB")}</div>
        <div className="text-muted">
          {c.paidOrders ? t("{n} payments, {r} renewals", { n: c.paidOrders, r: c.renewals }) : t("never paid")}
        </div>
        {c.abandonedOrders ? (
          <div className="text-warn-text">{t("Abandoned order {m}", { m: money(c.abandonedAmountMinor, "RUB") })}</div>
        ) : null}
      </Td>
      <Td>
        <div>{sourceLabel(c, t)}</div>
        <div className="text-muted">
          {c.invitedFriends ? t("brought {n}, +{d} bonus days", { n: c.invitedFriends, d: c.bonusDays }) : t("no referrals")}
        </div>
      </Td>
      <Td>
        <div>{funnelLabel(c.funnelStage, t)}</div>
        <div className="text-muted">{c.lastBotActiveAt ? t("in the bot {d}", { d: date(c.lastBotActiveAt) }) : t("no data")}</div>
      </Td>
    </>
  );
}

function TechnicalCells({ u }: { u: User }) {
  const { t, bytes, num, dateTime } = useI18n();
  const x = u.technical;
  if (!x)
    return (
      <>
        <Td>{t("no data")}</Td>
        <Td>{t("no data")}</Td>
        <Td>{t("no data")}</Td>
        <Td>{t("no data")}</Td>
        <Td>{t("no data")}</Td>
      </>
    );
  const share = x.torrentSharePct ?? torrentShare(x.traffic);
  return (
    <>
      <Td>
        <div className="font-semibold">{t("{v} in the period", { v: bytes(total(x.traffic)) })}</div>
        <div className="text-muted">{t("all time {v}", { v: bytes(total(x.trafficAllTime)) })}</div>
        <div className="text-muted">{share == null ? t("no data") : t("torrent {p}%", { p: num(share) })}</div>
      </Td>
      <Td>
        <div className="font-semibold">{t("{n} of {m} days", { n: x.activeDays, m: x.periodDays })}</div>
        <div className="text-muted">{x.lastSeenAt ? dateTime(x.lastSeenAt) : t("never")}</div>
      </Td>
      <Td>
        <div>{[x.os, x.client].filter(Boolean).join(", ") || t("client unknown")}</div>
        <div className="text-muted">
          {x.lastSubFetchAt ? t("subscription updated {d}", { d: dateTime(x.lastSubFetchAt) }) : t("subscription not added")}
        </div>
      </Td>
      <Td>
        <div>{t("{d} devices, {i} unique IP", { d: x.devices, i: x.uniqueIps })}</div>
        <div className={x.ipLimitRejects || x.ipLimitKicks ? "text-warn-text" : "text-green-text"}>
          {x.ipLimitKicks
            ? t("Kicks {n}, rejects {r}", { n: x.ipLimitKicks, r: x.ipLimitRejects })
            : x.ipLimitRejects
              ? t("Limit rejects {n}", { n: x.ipLimitRejects })
              : t("IP limit normal")}
        </div>
      </Td>
      <Td>
        <div>{x.failures ? t("{n} failures in the period", { n: x.failures }) : t("0 failures in the period")}</div>
        <div className="text-muted">{x.exitName ? t("exit {n}", { n: x.exitName }) : t("no exit")}</div>
      </Td>
    </>
  );
}

function statusLabel(s: string, t: (s: string) => string) {
  return (
    (
      {
        active: t("Active"),
        trial: t("Free period"),
        expiring_soon: t("Expiring soon"),
        expired: t("Expired"),
        free: t("Free"),
        none: t("No subscription"),
      } as Record<string, string>
    )[s] ?? s
  );
}
function funnelLabel(s: string, t: (s: string) => string) {
  return (
    (
      {
        registered: t("Registered"),
        bot: t("Opened the bot"),
        subscription: t("Got a subscription"),
        key: t("Got a subscription"),
        connected: t("First connection"),
        paid: t("First payment"),
        renewed: t("Renewed the subscription"),
      } as Record<string, string>
    )[s] ?? s
  );
}
function sourceLabel(c: NonNullable<User["commercial"]>, t: (s: string, a?: Record<string, unknown>) => string) {
  if (c.source === "referral") return c.referrerHandle ? t("Referral from @{h}", { h: c.referrerHandle.replace(/^@/, "") }) : t("Referral");
  if (c.source === "ads") return t("Telegram, ads");
  if (c.source === "telegram") return t("Telegram, organic");
  if (c.source === "web") return t("Website BoopVPN");
  return t("no data");
}
