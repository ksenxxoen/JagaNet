/** Registration analytics: calendar-day counts, daily sign-ups and first payments, funnel, churn and sources. */
import { useQuery } from "@tanstack/react-query";
import { useNavigate } from "@tanstack/react-router";
import { DataTable } from "@/components/admin/DataTable";
import { DayBars } from "@/components/charts/DayBars";
import { Section } from "@/components/layout";
import { PeriodPicker } from "@/components/PeriodPicker";
import { ErrorState, KpiGrid, Spinner } from "@/components/ui";
import { userAnalyticsQuery } from "./queries";
import { useI18n } from "@/i18n";
import { pct, revenueText } from "@/lib/funnel";

const SIGNUP_PERIODS = ["7d", "30d", "90d"] as const;
type SignupPeriod = (typeof SIGNUP_PERIODS)[number];

function hours(seconds: number | null | undefined, t: (s: string, args?: Record<string, unknown>) => string) {
  if (seconds == null) return "…";
  if (seconds < 3600) return t("{n} min", { n: Math.max(1, Math.round(seconds / 60)) });
  if (seconds < 86400) return t("{n} h", { n: Math.round((seconds / 3600) * 10) / 10 });
  return t("{n} d", { n: Math.round((seconds / 86400) * 10) / 10 });
}

function deltaText(pctValue: number | null | undefined, label: string) {
  if (pctValue == null) return undefined;
  const sign = pctValue > 0 ? "+" : "";
  return `${sign}${pctValue}% ${label}`;
}

export function UserAnalytics({ period, onPeriod }: { period: SignupPeriod; onPeriod: (p: SignupPeriod) => void }) {
  const { t } = useI18n();
  const navigate = useNavigate();
  const q = useQuery(userAnalyticsQuery(period));
  const goUsers = (search: Record<string, string>) => void navigate({ to: "/admin", search: { tab: "users", ...search } });
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  if (!q.data) return <Spinner />;
  const a = q.data;
  const days = period === "7d" ? 7 : period === "90d" ? 90 : 30;
  return (
    <>
      <div className="mb-4">
        <PeriodPicker
          options={SIGNUP_PERIODS.map((k) => ({
            key: k,
            label: k === "7d" ? t("7 days") : k === "90d" ? t("90 days") : t("30 days"),
          }))}
          value={period}
          onChange={onPeriod}
        />
      </div>
      <KpiGrid
        items={[
          {
            label: t("Today"),
            value: a.registeredToday,
            note: deltaText(a.todayDeltaPct, t("vs yesterday")),
            onClick: () => goUsers({ reg: "today" }),
          },
          { label: t("Yesterday"), value: a.registeredYesterday, onClick: () => goUsers({ reg: "yesterday" }) },
          { label: t("7 days"), value: a.registered7d, onClick: () => goUsers({ reg: "7d" }) },
          {
            label: period === "7d" ? t("7 days") : period === "90d" ? t("90 days") : t("30 days"),
            value: a.registeredPeriod,
            note: deltaText(a.periodDeltaPct, t("vs previous {n} days", { n: days })),
          },
        ]}
      />
      <DayBars
        title={t("Registrations and first payments")}
        days={a.days.map((d) => ({ day: d.day, registrations: d.registrations, firstPayments: d.firstPayments }))}
        series={[
          { key: "registrations" as const, label: t("Sign-ups") },
          { key: "firstPayments" as const, label: t("First payments") },
        ]}
      />
      <Section title={t("Conversion funnel")} className="mt-8">
        <KpiGrid
          items={[
            { label: t("Registered"), value: a.funnel.registered },
            {
              label: t("Connected"),
              value: a.funnel.connected,
              note: t("{p} of sign-ups", { p: pct(a.funnel.connected, a.funnel.registered) }),
            },
            {
              label: t("Paid"),
              value: a.funnel.paid,
              note: t("{p} of sign-ups", { p: pct(a.funnel.paid, a.funnel.registered) }),
            },
            { label: t("Median time to pay"), value: hours(a.funnel.medianSecondsToPay, t) },
            { label: t("Average time to pay"), value: hours(a.funnel.avgSecondsToPay, t) },
          ]}
        />
      </Section>
      <Section title={t("Expiring access and churn")}>
        <KpiGrid
          items={[
            { label: t("Expires in 1 day"), value: a.expiring1d, onClick: () => goUsers({ expiring: "1d" }) },
            { label: t("Expires in 3 days"), value: a.expiring3d, onClick: () => goUsers({ expiring: "3d" }) },
            { label: t("Expires in 7 days"), value: a.expiring7d, onClick: () => goUsers({ expiring: "7d" }) },
            {
              label: t("Ended without renewal"),
              value: a.churned30d,
              note: t("Paid access ended in 30 days"),
              onClick: () => goUsers({ status: "expired" }),
            },
          ]}
        />
      </Section>
      <Section title={t("Inactive users and unpaid orders")}>
        <KpiGrid
          items={[
            { label: t("Never connected"), value: a.neverConnected, onClick: () => goUsers({ segment: "never_connected" }) },
            { label: t("Unpaid orders"), value: a.pendingOrders, onClick: () => goUsers({ segment: "pending_order" }) },
          ]}
        />
      </Section>
      <Section title={t("Registration sources")}>
        <KpiGrid
          items={[
            { label: "Telegram", value: a.sources.telegram },
            { label: t("E-mail"), value: a.sources.email },
            { label: t("Referral"), value: a.sources.referral },
          ]}
        />
        <h3 className="mb-3 mt-4 text-base">{t("Link performance")}</h3>
        <DataTable
          label={t("Link performance")}
          rows={a.links}
          rowKey={(r) => r.key}
          empty={t("No data yet.")}
          pageSize={0}
          columns={[
            { key: "name", header: t("Link or source"), sort: (r) => r.name, cell: (r) => (r.key === "direct" ? t("Direct") : r.name) },
            { key: "registrations", header: t("Sign-ups"), sort: (r) => r.registrations, cell: (r) => r.registrations },
            { key: "connected", header: t("Connected"), sort: (r) => r.connected, cell: (r) => r.connected },
            { key: "paid", header: t("Paid"), sort: (r) => r.paid, cell: (r) => r.paid },
            {
              key: "conversion",
              header: t("Conversion"),
              sort: (r) => (r.registrations ? r.paid / r.registrations : 0),
              cell: (r) => pct(r.paid, r.registrations),
            },
            {
              key: "revenue",
              header: t("Revenue"),
              sort: (r) => r.revenue.reduce((s, m) => s + m.minor, 0),
              cell: (r) => revenueText(r.revenue),
            },
          ]}
        />
      </Section>
    </>
  );
}

export const signupPeriod = (value: string | undefined): SignupPeriod =>
  value === "7d" || value === "30d" || value === "90d" ? value : "30d";
