/** Registration analytics: calendar-day counts, daily sign-ups and first payments, funnel, churn and sources. */
import { useQuery } from "@tanstack/react-query";
import { DayBars } from "@/components/charts/DayBars";
import { Section } from "@/components/layout";
import { ErrorState, KpiGrid, Spinner } from "@/components/ui";
import { userAnalyticsQuery } from "./queries";
import { useI18n } from "@/i18n";
import { pct } from "@/lib/funnel";

function hours(seconds: number | null | undefined, t: (s: string, args?: Record<string, unknown>) => string) {
  if (seconds == null) return "…";
  if (seconds < 3600) return t("{n} min", { n: Math.max(1, Math.round(seconds / 60)) });
  if (seconds < 86400) return t("{n} h", { n: Math.round((seconds / 3600) * 10) / 10 });
  return t("{n} d", { n: Math.round((seconds / 86400) * 10) / 10 });
}

export function UserAnalytics() {
  const { t } = useI18n();
  const q = useQuery(userAnalyticsQuery);
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  if (!q.data) return <Spinner />;
  const a = q.data;
  return (
    <>
      <KpiGrid
        items={[
          { label: t("Today"), value: a.registeredToday },
          { label: t("Yesterday"), value: a.registeredYesterday },
          { label: t("7 days"), value: a.registered7d },
          { label: t("30 days"), value: a.registered30d },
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
            { label: t("Expires in 1 day"), value: a.expiring1d },
            { label: t("Expires in 3 days"), value: a.expiring3d },
            { label: t("Expires in 7 days"), value: a.expiring7d },
            { label: t("Ended without renewal"), value: a.churned30d, note: t("Paid access ended in 30 days") },
          ]}
        />
      </Section>
      <Section title={t("Inactive users and unpaid orders")}>
        <KpiGrid
          items={[
            { label: t("Never connected"), value: a.neverConnected },
            { label: t("Unpaid orders"), value: a.pendingOrders },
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
      </Section>
    </>
  );
}
