/** One user's analytics card: commercial funnel and finance, then technical traffic and quality. */
import { useQuery } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { Breadcrumbs } from "@/components/Breadcrumbs";
import { DayBars } from "@/components/charts/DayBars";
import { Button, Card, ErrorState, Spinner } from "@/components/ui";
import { useI18n } from "@/i18n";
import { formatShortDate, localDay } from "@/i18n/format";
import { platformName } from "@/lib/platforms";
import { SegmentBadge } from "./SegmentBadge";
import { isOnline, sourceLabel, subStatusLabel, total, userName, type AnalyticsPeriod } from "./model";
import { userQuery } from "./queries";

export function UserAnalyticsCard({ id, period }: { id: string; period: AnalyticsPeriod }) {
  const { t, money, bytes, num, date, dateTime, lang } = useI18n();
  const q = useQuery(userQuery(id, period));
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  if (!q.data) return <Spinner />;
  const r = q.data;
  const u = r.user;
  const c = u.commercial;
  const x = u.technical;
  const online = u.online || (u.lastSeenAt ? isOnline(u.lastSeenAt) : false);
  const handle = u.telegramUsername?.replace(/^@/, "");
  const days =
    r.technical?.days ?? r.points.map((p) => ({ ts: p.ts, down: p.down, up: p.up, torrent: p.torrent, active: p.down + p.up > 0 }));
  const activeDays = days.filter((d) => d.active).length;

  return (
    <>
      <Breadcrumbs
        items={[{ label: t("All users"), link: { to: "/analytics", search: { period, view: "users" } } }, { label: userName(u) }]}
      />
      <div className="mb-4 flex flex-wrap items-start justify-between gap-3">
        <div className="flex items-start gap-3">
          <span className="flex size-12 items-center justify-center rounded-full bg-subtle text-sm font-bold">
            {userName(u).replace("@", "").slice(0, 2).toUpperCase()}
          </span>
          <div>
            <div className="flex flex-wrap items-center gap-2">
              <h2 className="m-0 text-[22px]">{userName(u)}</h2>
              {(c?.segments ?? []).map((seg) => (
                <SegmentBadge
                  key={seg}
                  seg={seg}
                  tone={seg === "vip" ? "danger" : seg === "abuse" || seg === "churn_risk" ? "warn" : "ok"}
                />
              ))}
              <span className={online ? "text-green-text" : "text-muted"}>{online ? t("online") : t("offline")}</span>
            </div>
            <p className="mb-0 mt-1 text-sm text-muted">
              {[
                handle ? `@${handle}` : null,
                u.email.endsWith(".invalid") ? null : u.email,
                c?.planName,
                t("registered {d}", { d: date(u.createdAt) }),
              ]
                .filter(Boolean)
                .join(", ")}
            </p>
          </div>
        </div>
        <div className="flex flex-wrap gap-2">
          {handle ? (
            <a className="inline-flex" href={`https://t.me/${handle}`} target="_blank" rel="noreferrer">
              <Button variant="secondary">{t("Write in Telegram")}</Button>
            </a>
          ) : null}
          <Link to="/admin" search={{ tab: "users", id: u.id }}>
            <Button variant="secondary">{t("Open in Clients")}</Button>
          </Link>
        </div>
      </div>

      <div className="mb-6 grid grid-cols-2 gap-3 lg:grid-cols-5">
        <Kpi
          label={t("LTV")}
          value={c ? money(c.ltvMinor, "RUB") : t("no data")}
          note={c ? t("{n} payments, {r} renewals", { n: c.paidOrders, r: c.renewals }) : t("no data")}
        />
        <Kpi
          label={t("Subscription")}
          value={c?.planName || (c ? subStatusLabel(c.subStatus) : t("no data"))}
          note={c?.expiresAt ? t("until {d}", { d: date(c.expiresAt) }) : t("no data")}
        />
        <Kpi
          label={t("Traffic in the period")}
          value={x ? bytes(total(x.traffic)) : bytes(total(u.traffic))}
          note={x ? t("{p}% torrents, all time {v}", { p: num(x.torrentSharePct ?? 0), v: bytes(total(x.trafficAllTime)) }) : t("no data")}
        />
        <Kpi
          label={t("Regularity")}
          value={x ? t("{n} of {m} days", { n: x.activeDays, m: x.periodDays }) : t("no data")}
          note={u.lastSeenAt ? t("last seen {d}", { d: dateTime(u.lastSeenAt) }) : t("never")}
        />
        <Kpi
          label={t("Devices / IP")}
          value={x ? t("{d} devices, {i} IP", { d: x.devices, i: x.uniqueIps }) : String(u.devices)}
          note={x?.lastSubFetchAt ? t("subscription updated {d}", { d: dateTime(x.lastSubFetchAt) }) : t("no data")}
        />
      </div>

      <section className="mb-6 rounded-panel border border-primary/40 p-4">
        <div className="mb-3 flex items-center justify-between gap-2">
          <h3 className="m-0 text-[18px]">{t("Commerce and marketing")}</h3>
          <span className="text-xs text-muted">{t("Section 1 of 2")}</span>
        </div>
        <p className="mt-0 text-sm text-muted">{t("Money, subscriptions, acquisition, funnel and communication with the bot")}</p>
        {r.commercial ? (
          <>
            <div className="mb-4">
              <div className="mb-2 flex justify-between text-sm">
                <span>{t("User funnel")}</span>
                <span className="text-muted">{t("{n} of {m} steps", { n: r.commercial.funnelDone, m: r.commercial.funnelTotal })}</span>
              </div>
              <ol className="m-0 grid list-none grid-cols-2 gap-2 p-0 md:grid-cols-6">
                {r.commercial.funnel.map((step, i) => (
                  <li key={step.key} className="rounded-panel border border-line p-2 text-center">
                    <div
                      className={`mx-auto mb-1 flex size-7 items-center justify-center rounded-full text-xs font-bold ${step.done ? "bg-primary text-white" : "bg-subtle text-muted"}`}
                    >
                      {i + 1}
                    </div>
                    <div className="text-xs font-semibold">{funnelName(step.key, t)}</div>
                    <div className="text-xs text-muted">{step.at ? date(step.at) : t("no data")}</div>
                  </li>
                ))}
              </ol>
            </div>
            <div className="grid gap-4 lg:grid-cols-2">
              <Card>
                <h4 className="mt-0">{t("Finance and orders")}</h4>
                {c ? (
                  <dl className="grid grid-cols-2 gap-2 text-sm">
                    <Item k={t("Current tariff")} v={c.planName || t("no data")} />
                    <Item k={t("Valid until")} v={c.expiresAt ? date(c.expiresAt) : t("no data")} />
                    <Item k={t("Average check")} v={money(c.avgCheckMinor, "RUB")} />
                    <Item
                      k={t("Time to first payment")}
                      v={c.daysToFirstPay != null ? t("{n} days", { n: c.daysToFirstPay }) : t("no data")}
                    />
                    <Item k={t("First payment")} v={c.firstPaidAt ? date(c.firstPaidAt) : t("no data")} />
                    <Item k={t("Last payment")} v={c.lastPaidAt ? date(c.lastPaidAt) : t("no data")} />
                    <Item k={t("Renewals")} v={String(c.renewals)} />
                    <Item
                      k={t("Abandoned orders")}
                      v={c.abandonedOrders ? `${c.abandonedOrders}, ${money(c.abandonedAmountMinor, "RUB")}` : t("none")}
                    />
                  </dl>
                ) : (
                  <p className="text-muted">{t("no data")}</p>
                )}
                <ul className="mt-3 list-none space-y-1 p-0 text-sm">
                  {r.commercial.orders.length === 0 ? <li className="text-muted">{t("No payments")}</li> : null}
                  {r.commercial.orders.map((o) => (
                    <li key={o.id} className="flex justify-between gap-2">
                      <span>
                        {date(o.at)} {o.label}
                      </span>
                      <span>
                        {money(o.amountMinor, o.currency)} {o.status === "paid" ? t("Paid") : t("Unpaid")}
                      </span>
                    </li>
                  ))}
                </ul>
              </Card>
              <Card>
                <h4 className="mt-0">{t("Acquisition, referrals and communications")}</h4>
                {c ? (
                  <dl className="grid grid-cols-2 gap-2 text-sm">
                    <Item k={t("Source")} v={sourceLabel(c.source, c.referrerHandle)} />
                    <Item k={t("Registration method")} v={handle ? "Telegram" : t("Website")} />
                    <Item k={t("Referral link")} v={t("{n} clicks", { n: c.referralClicks })} />
                    <Item k={t("Invited friends")} v={String(c.invitedFriends)} />
                    <Item k={t("Bonus days")} v={String(c.bonusDays)} />
                    <Item k={t("Last activity in the bot")} v={c.lastBotActiveAt ? dateTime(c.lastBotActiveAt) : t("no data")} />
                    <Item k={t("Bot access")} v={c.botBlocked ? t("Bot blocked") : t("Bot available")} />
                    <Item k={t("Support requests")} v={String(r.commercial.supportTotal)} />
                  </dl>
                ) : null}
                <ul className="mt-3 list-none space-y-1 p-0 text-sm">
                  {r.commercial.communications.length === 0 ? <li className="text-muted">{t("no data")}</li> : null}
                  {r.commercial.communications.map((m, i) => (
                    <li key={`${m.at}-${i}`} className="flex justify-between gap-2">
                      <span>
                        {date(m.at)} {m.label}
                      </span>
                      <span className="text-muted">{m.status}</span>
                    </li>
                  ))}
                </ul>
              </Card>
            </div>
          </>
        ) : (
          <p className="text-muted">{t("no data")}</p>
        )}
      </section>

      <section className="rounded-panel border border-line p-4">
        <div className="mb-3 flex items-center justify-between gap-2">
          <h3 className="m-0 text-[18px]">{t("Technical data")}</h3>
          <span className="text-xs text-muted">{t("Section 2 of 2")}</span>
        </div>
        <p className="mt-0 text-sm text-muted">{t("Traffic, activity, clients, devices, IP and connection quality")}</p>
        <DayBars
          title={t("Traffic and activity by day")}
          days={days.map((d) => ({ day: d.ts, other: Math.max(0, d.down + d.up - d.torrent), torrent: d.torrent }))}
          series={[
            { key: "other", label: t("Other") },
            { key: "torrent", label: t("Torrents") },
          ]}
          stacked
          format={bytes}
          axis={bytes}
          label={(row) => formatShortDate(lang, localDay(row.day))}
          heading={(row) => date(localDay(row.day))}
        />
        <p className="text-sm text-muted">
          {t("Online days {n} of {m}", { n: activeDays, m: days.length })}
          {x ? `, ${t("average {v} on an active day", { v: bytes(activeDays ? Math.round(total(x.traffic) / activeDays) : 0) })}` : ""}
        </p>
        <div className="mt-4 grid gap-4 lg:grid-cols-2">
          <Card>
            <h4 className="mt-0">{t("Devices, clients and subscription")}</h4>
            {r.devices.length === 0 ? <p className="text-muted">{t("No devices")}</p> : null}
            <ul className="m-0 list-none space-y-2 p-0 text-sm">
              {r.devices.map((d) => (
                <li key={d.id}>
                  <b>{d.name}</b>
                  <div className="text-muted">
                    {platformName(d.platform)}
                    {d.lastSeenAt ? `, ${dateTime(d.lastSeenAt)}` : ""}
                    {`, ${bytes(total(d.traffic))}`}
                  </div>
                </li>
              ))}
            </ul>
            {x ? (
              <dl className="mt-3 grid grid-cols-2 gap-2 text-sm">
                <Item k={t("Client / OS")} v={[x.os, x.client].filter(Boolean).join(", ") || t("no data")} />
                <Item k={t("Subscription updates")} v={String(x.subFetchCount)} />
                <Item k={t("Unique IP")} v={String(x.uniqueIps)} />
                <Item k={t("Protocol")} v={x.protocol || t("no data")} />
              </dl>
            ) : null}
            {r.technical?.protocols.length ? (
              <p className="text-sm text-muted">{r.technical.protocols.map((p) => `${p.name} ${num(p.sharePct ?? 0)}%`).join(", ")}</p>
            ) : null}
          </Card>
          <Card>
            <h4 className="mt-0">{t("Connection quality and anti abuse")}</h4>
            {x ? (
              <dl className="grid grid-cols-2 gap-2 text-sm">
                <Item k={t("Connection failures")} v={String(x.failures)} />
                <Item k={t("Diagnostics")} v={String(x.diagnostics)} />
                <Item k={t("IP limit rejects")} v={String(x.ipLimitRejects)} />
                <Item k={t("IP limit kicks")} v={String(x.ipLimitKicks)} />
                <Item k={t("Shared fingerprints")} v={String(x.fingerprintOverlap)} />
                <Item k={t("Current exit")} v={x.exitName || t("no data")} />
                <Item k={t("Torrent share")} v={x.torrentSharePct == null ? t("no data") : `${num(x.torrentSharePct)}%`} />
                <Item k={t("Last diagnostic")} v={x.lastDiagnosticProblem || t("no data")} />
              </dl>
            ) : (
              <p className="text-muted">{t("no data")}</p>
            )}
            <ul className="mt-3 list-none space-y-1 p-0 text-sm">
              {(r.technical?.events ?? []).length === 0 ? <li className="text-muted">{t("no data")}</li> : null}
              {(r.technical?.events ?? []).map((e, i) => (
                <li key={`${e.at}-${i}`} className="flex justify-between gap-2">
                  <span>
                    {date(e.at)} {e.label}
                  </span>
                  <span className="text-muted">{e.status || e.kind}</span>
                </li>
              ))}
            </ul>
          </Card>
        </div>
      </section>
    </>
  );
}

function Kpi({ label, value, note }: { label: string; value: string; note: string }) {
  return (
    <Card className="p-4">
      <div className="text-[13px] text-muted">{label}</div>
      <div className="mt-1 text-xl font-extrabold text-ink-heading tnum">{value}</div>
      <div className="mt-0.5 text-xs text-muted">{note}</div>
    </Card>
  );
}

function Item({ k, v }: { k: string; v: string }) {
  return (
    <>
      <dt className="text-muted">{k}</dt>
      <dd className="m-0">{v}</dd>
    </>
  );
}

function funnelName(key: string, t: (s: string) => string) {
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
    )[key] ?? key
  );
}
