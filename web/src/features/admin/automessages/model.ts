import type { Schema } from "@/api/typed";

export type Rule = Schema<"AutoMessageRule">;
export type RuleReq = Schema<"AutoMessageRuleReq">;
export type Trigger = Schema<"AutoMessageTrigger">;
export type Audience = Schema<"AutoMessageAudience">;
export type Frequency = Schema<"AutoMessageFrequency">;
export type ButtonAction = Schema<"AutoMessageButton">;
export type OffsetUnit = Schema<"AutoMessageOffsetUnit">;

export const TRIGGERS: { id: Trigger; label: string }[] = [
  { id: "expiring_soon", label: "Subscription expires in N" },
  { id: "expired_ago", label: "Subscription expired N ago" },
  { id: "trial_expiring_soon", label: "Trial expires in N" },
  { id: "trial_expired_ago", label: "Trial expired N ago" },
  { id: "start_no_purchase", label: "Started the bot, no purchase" },
  { id: "first_payment", label: "First payment" },
  { id: "renewal_payment", label: "Renewal payment" },
  { id: "pending_payment", label: "Payment still pending" },
  { id: "paid_not_connected", label: "Paid, never connected" },
  { id: "inactive_days", label: "Inactive for N" },
  { id: "referral_registered", label: "Referral registered" },
  { id: "referral_paid", label: "Referral paid" },
];

export const AUDIENCES: { id: Audience; label: string }[] = [
  { id: "all_tg", label: "Everyone with Telegram" },
  { id: "active_sub", label: "Active subscription" },
  { id: "trial_only", label: "Trial only" },
  { id: "no_sub", label: "No subscription" },
  { id: "past_buyers", label: "Past buyers" },
];

export const FREQUENCIES: { id: Frequency; label: string }[] = [
  { id: "once_ever", label: "Once ever" },
  { id: "once_per_period", label: "Once per period" },
  { id: "once_per_7d", label: "Once per 7 days" },
  { id: "once_per_30d", label: "Once per 30 days" },
];

export const BUTTONS: { id: ButtonAction; label: string }[] = [
  { id: "renew", label: "Renew subscription" },
  { id: "guide", label: "Open the guide" },
  { id: "support", label: "Write to support" },
  { id: "none", label: "No button" },
];

export const VARS = ["{days_left}", "{expires_at}", "{ref_link}"] as const;

export const SAMPLE = { days_left: "3", expires_at: "31.12.2026", ref_link: "https://t.me/BoopVPN_bot?start=ref_demo" };

export function emptyDraft(): RuleReq {
  return {
    name: "",
    enabled: false,
    triggerType: "expiring_soon",
    offsetValue: 3,
    offsetUnit: "days",
    audienceFilter: "active_sub",
    frequency: "once_per_period",
    quietHoursEnabled: true,
    quietHoursStart: 10,
    quietHoursEnd: 21,
    messageText: "",
    buttonAction: "renew",
  };
}

export function toReq(rule: Rule): RuleReq {
  return {
    name: rule.name,
    enabled: rule.enabled,
    triggerType: rule.triggerType,
    offsetValue: rule.offsetValue,
    offsetUnit: rule.offsetUnit,
    audienceFilter: rule.audienceFilter,
    frequency: rule.frequency,
    quietHoursEnabled: rule.quietHoursEnabled,
    quietHoursStart: rule.quietHoursStart,
    quietHoursEnd: rule.quietHoursEnd,
    messageText: rule.messageText,
    buttonAction: rule.buttonAction,
  };
}

export function renderPreview(text: string, sample = SAMPLE): string {
  return text
    .replaceAll("{days_left}", sample.days_left)
    .replaceAll("{expires_at}", sample.expires_at)
    .replaceAll("{ref_link}", sample.ref_link);
}
