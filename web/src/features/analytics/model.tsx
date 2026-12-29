/** The analytics' numbers as text and small parts. */
import type { Schema } from "@/api/typed";
import { StatusBadge } from "@/components/ui";
import { t } from "@/i18n";

export type Split = Schema<"TrafficSplit">;

/** The periods the server accepts in ?period= of the analytics. */
export const ANALYTICS_PERIODS = ["24h", "7d", "30d", "90d", "all"] as const;
export type AnalyticsPeriod = (typeof ANALYTICS_PERIODS)[number];
export const analyticsPeriods = () => [
  { key: "24h" as const, label: t("24 hours") },
  { key: "7d" as const, label: t("7 days") },
  { key: "30d" as const, label: t("30 days") },
  { key: "90d" as const, label: t("90 days") },
  { key: "all" as const, label: t("All time") },
];

export const USER_MODES = ["commercial", "technical"] as const;
export type UserMode = (typeof USER_MODES)[number];

export const total = (s: Split) => s.down + s.up;

/** The BitTorrent share in percent, null without traffic. */
export const torrentShare = (s: Split): number | null => (total(s) ? ((s.torrentDown + s.torrentUp) / total(s)) * 100 : null);

/** A Telegram-only account's @username, then first (and last) name, then "Telegram account". */
export const userName = (u: {
  name: string;
  email: string;
  telegramUsername?: string | null;
  telegramFirstName?: string | null;
  telegramLastName?: string | null;
}) => {
  if (!(u.email.endsWith("@telegram.invalid") && u.name === u.email)) return u.name;
  const at = u.telegramUsername?.trim();
  if (at) return at.startsWith("@") ? at : `@${at}`;
  const full = [u.telegramFirstName, u.telegramLastName]
    .map((s) => s?.trim())
    .filter(Boolean)
    .join(" ");
  return full || t("Telegram account");
};

/** "2 / 3": active devices of all (never fewer in all than active). */
export const devCount = (active: number, all: number) => `${active} / ${Math.max(active, all)}`;

/** Seen in the last 3 minutes: connected now. */
export const isOnline = (iso: string, now = Date.now()) => now - Date.parse(iso) < 3 * 60_000;

const PLANS: Record<string, ["ok" | "warn" | "neutral", string]> = {
  pro: ["ok", "Pro"],
  test: ["warn", "Test"],
  free: ["neutral", "Free"],
};

export function PlanBadge({ plan }: { plan: string }) {
  const [tone, label] = PLANS[plan] ?? ["neutral", plan];
  return <StatusBadge tone={tone}>{t(label)}</StatusBadge>;
}

export function segmentLabel(seg: string) {
  return (
    (
      {
        vip: t("VIP"),
        loyal: t("Loyal"),
        churn_risk: t("Churn risk"),
        hot_lead: t("Hot lead"),
        abuse: t("Abuse"),
        new: t("New"),
      } as Record<string, string>
    )[seg] ?? seg
  );
}

/** What a segment means, with the same thresholds as AnalyticsUsersRules.segments. */
export function segmentHint(seg: string) {
  return (
    (
      {
        vip: t("Paid 1 500 ₽ or more in total, or renewed the subscription 3 or more times"),
        loyal: t("Active paid subscription and at least 1 renewal, or with the service for 90 days or more"),
        churn_risk: t("Active paid subscription, but no traffic for 5 or more days, or 3 days or fewer until it ends"),
        hot_lead: t("No active paid subscription, but used the VPN in the last 7 days or has an unpaid order"),
        abuse: t("Torrent share of 20% or more, IP limit rejects or kicks, or a fingerprint shared with another account"),
        new: t("Registered in the last 7 days"),
      } as Record<string, string>
    )[seg] ?? ""
  );
}

export function subStatusLabel(status: string) {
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
    )[status] ?? status
  );
}

export function sourceLabel(source?: string | null, handle?: string | null) {
  if (source === "referral") return handle ? t("Referral from @{h}", { h: handle.replace(/^@/, "") }) : t("Referral");
  if (source === "ads") return t("Telegram, ads");
  if (source === "telegram") return t("Telegram, organic");
  if (source === "web") return t("Website BoopVPN");
  return source || t("no data");
}
