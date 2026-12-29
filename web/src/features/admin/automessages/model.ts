import type { Schema } from "@/api/typed";

export type Rule = Schema<"AutoMessageRule">;
export type RuleReq = Schema<"AutoMessageRuleReq">;
export type Trigger = Schema<"AutoMessageTrigger">;
export type Audience = Schema<"AutoMessageAudience">;
export type Frequency = Schema<"AutoMessageFrequency">;
export type ButtonAction = Schema<"AutoMessageButton">;
export type OffsetUnit = Schema<"AutoMessageOffsetUnit">;

export const TRIGGERS: { id: Trigger; label: string }[] = [
  { id: "expiring_soon", label: "Subscription is about to end" },
  { id: "expired_ago", label: "Subscription has ended" },
  { id: "trial_expiring_soon", label: "Trial is about to end" },
  { id: "trial_expired_ago", label: "Trial has ended" },
  { id: "start_no_purchase", label: "Started the bot, no purchase yet" },
  { id: "registered_not_connected", label: "Registered, not connected yet" },
  { id: "first_payment", label: "First payment" },
  { id: "renewal_payment", label: "Renewal payment" },
  { id: "pending_payment", label: "Payment still pending" },
  { id: "paid_not_connected", label: "Paid, not connected yet" },
  { id: "inactive_days", label: "Has not been active" },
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
  { id: "guide", label: "Connect VPN" },
  { id: "support", label: "Write to support" },
  { id: "none", label: "No button" },
];

export const VARS = [
  { token: "{tariff}", label: "Tariff" },
  { token: "{days_left}", label: "Days left" },
  { token: "{expires_at}", label: "End date" },
  { token: "{ref_link}", label: "Referral link" },
] as const;

export const SAMPLE = { tariff: "пробный", days_left: "3", expires_at: "31.12.2026", ref_link: "https://t.me/BoopVPN_bot?start=ref_demo" };

/** Trial-only recipients never match after the trial has already ended. */
export function audiencesFor(trigger: Trigger): { id: Audience; label: string }[] {
  return trigger === "trial_expired_ago" ? AUDIENCES.filter((a) => a.id !== "trial_only") : AUDIENCES;
}

export function normalizeDraft(draft: RuleReq): RuleReq {
  if (draft.triggerType === "trial_expired_ago" && draft.audienceFilter === "trial_only") {
    return { ...draft, audienceFilter: "all_tg" };
  }
  return draft;
}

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
    .replaceAll("{tariff}", sample.tariff)
    .replaceAll("{days_left}", sample.days_left)
    .replaceAll("{expires_at}", sample.expires_at)
    .replaceAll("{ref_link}", sample.ref_link);
}
