/**
 * Human-readable labels for auto-message rules: trigger names, list summaries,
 * and the offset field caption.
 */
import { t, tp } from "@/i18n";
import { TRIGGERS, type OffsetUnit, type Trigger } from "./model";

export function triggerLabel(id: Trigger): string {
  return t(TRIGGERS.find((x) => x.id === id)?.label ?? id);
}

export function unitWord(n: number, unit: OffsetUnit): string {
  return unit === "hours" ? tp(n, "hour|hours") : tp(n, "day|days");
}

/** "How far ahead" for events still coming, "How long after" for events that already happened. */
export function offsetFieldLabel(trigger: Trigger): string {
  switch (trigger) {
    case "expired_ago":
    case "trial_expired_ago":
    case "registered_not_connected":
    case "first_payment":
    case "renewal_payment":
    case "pending_payment":
    case "referral_registered":
    case "referral_paid":
      return t("How long after");
    default:
      return t("How far ahead");
  }
}

export function ruleSummary(trigger: Trigger, n: number, unit: OffsetUnit): string {
  const hours = unit === "hours";
  switch (trigger) {
    case "expiring_soon":
      return hours ? tp(n, "{n} hour before it ends|{n} hours before it ends") : tp(n, "{n} day before it ends|{n} days before it ends");
    case "expired_ago":
      return hours
        ? tp(n, "{n} hour after the subscription ended|{n} hours after the subscription ended")
        : tp(n, "{n} day after the subscription ended|{n} days after the subscription ended");
    case "trial_expiring_soon":
      return hours
        ? tp(n, "{n} hour before the trial ends|{n} hours before the trial ends")
        : tp(n, "{n} day before the trial ends|{n} days before the trial ends");
    case "trial_expired_ago":
      return hours
        ? tp(n, "{n} hour after the trial ended|{n} hours after the trial ended")
        : tp(n, "{n} day after the trial ended|{n} days after the trial ended");
    case "start_no_purchase":
      return hours
        ? tp(n, "Started the bot and did not buy in {n} hour|Started the bot and did not buy in {n} hours")
        : tp(n, "Started the bot and did not buy in {n} day|Started the bot and did not buy in {n} days");
    case "registered_not_connected":
      return hours
        ? tp(n, "Registered, but did not connect in {n} hour|Registered, but did not connect in {n} hours")
        : tp(n, "Registered, but did not connect in {n} day|Registered, but did not connect in {n} days");
    case "first_payment":
      return hours
        ? tp(n, "{n} hour after the first payment|{n} hours after the first payment")
        : tp(n, "{n} day after the first payment|{n} days after the first payment");
    case "renewal_payment":
      return hours
        ? tp(n, "{n} hour after a renewal|{n} hours after a renewal")
        : tp(n, "{n} day after a renewal|{n} days after a renewal");
    case "pending_payment":
      return hours
        ? tp(n, "Payment still pending after {n} hour|Payment still pending after {n} hours")
        : tp(n, "Payment still pending after {n} day|Payment still pending after {n} days");
    case "paid_not_connected":
      return hours
        ? tp(n, "Paid, but did not connect in {n} hour|Paid, but did not connect in {n} hours")
        : tp(n, "Paid, but did not connect in {n} day|Paid, but did not connect in {n} days");
    case "inactive_days":
      return hours ? tp(n, "Inactive for {n} hour|Inactive for {n} hours") : tp(n, "Inactive for {n} day|Inactive for {n} days");
    case "referral_registered":
      return hours
        ? tp(n, "{n} hour after a referral signed up|{n} hours after a referral signed up")
        : tp(n, "{n} day after a referral signed up|{n} days after a referral signed up");
    case "referral_paid":
      return hours
        ? tp(n, "{n} hour after a referral paid|{n} hours after a referral paid")
        : tp(n, "{n} day after a referral paid|{n} days after a referral paid");
  }
}

export function clockHour(hour: number): string {
  return `${String(hour).padStart(2, "0")}:00`;
}
