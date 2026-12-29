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
  if (unit === "minutes") return tp(n, "minute|minutes");
  if (unit === "hours") return tp(n, "hour|hours");
  return tp(n, "day|days");
}

function unitSummary(n: number, unit: OffsetUnit, minutes: string, hours: string, days: string): string {
  return tp(n, unit === "minutes" ? minutes : unit === "hours" ? hours : days);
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
  switch (trigger) {
    case "expiring_soon":
      return unitSummary(
        n,
        unit,
        "{n} minute before it ends|{n} minutes before it ends",
        "{n} hour before it ends|{n} hours before it ends",
        "{n} day before it ends|{n} days before it ends",
      );
    case "expired_ago":
      return unitSummary(
        n,
        unit,
        "{n} minute after the subscription ended|{n} minutes after the subscription ended",
        "{n} hour after the subscription ended|{n} hours after the subscription ended",
        "{n} day after the subscription ended|{n} days after the subscription ended",
      );
    case "trial_expiring_soon":
      return unitSummary(
        n,
        unit,
        "{n} minute before the trial ends|{n} minutes before the trial ends",
        "{n} hour before the trial ends|{n} hours before the trial ends",
        "{n} day before the trial ends|{n} days before the trial ends",
      );
    case "trial_expired_ago":
      return unitSummary(
        n,
        unit,
        "{n} minute after the trial ended|{n} minutes after the trial ended",
        "{n} hour after the trial ended|{n} hours after the trial ended",
        "{n} day after the trial ended|{n} days after the trial ended",
      );
    case "start_no_purchase":
      return unitSummary(
        n,
        unit,
        "Started the bot and did not buy in {n} minute|Started the bot and did not buy in {n} minutes",
        "Started the bot and did not buy in {n} hour|Started the bot and did not buy in {n} hours",
        "Started the bot and did not buy in {n} day|Started the bot and did not buy in {n} days",
      );
    case "registered_not_connected":
      return unitSummary(
        n,
        unit,
        "Registered, but did not connect in {n} minute|Registered, but did not connect in {n} minutes",
        "Registered, but did not connect in {n} hour|Registered, but did not connect in {n} hours",
        "Registered, but did not connect in {n} day|Registered, but did not connect in {n} days",
      );
    case "first_payment":
      return unitSummary(
        n,
        unit,
        "{n} minute after the first payment|{n} minutes after the first payment",
        "{n} hour after the first payment|{n} hours after the first payment",
        "{n} day after the first payment|{n} days after the first payment",
      );
    case "renewal_payment":
      return unitSummary(
        n,
        unit,
        "{n} minute after a renewal|{n} minutes after a renewal",
        "{n} hour after a renewal|{n} hours after a renewal",
        "{n} day after a renewal|{n} days after a renewal",
      );
    case "pending_payment":
      return unitSummary(
        n,
        unit,
        "Payment still pending after {n} minute|Payment still pending after {n} minutes",
        "Payment still pending after {n} hour|Payment still pending after {n} hours",
        "Payment still pending after {n} day|Payment still pending after {n} days",
      );
    case "paid_not_connected":
      return unitSummary(
        n,
        unit,
        "Paid, but did not connect in {n} minute|Paid, but did not connect in {n} minutes",
        "Paid, but did not connect in {n} hour|Paid, but did not connect in {n} hours",
        "Paid, but did not connect in {n} day|Paid, but did not connect in {n} days",
      );
    case "inactive_days":
      return unitSummary(
        n,
        unit,
        "Inactive for {n} minute|Inactive for {n} minutes",
        "Inactive for {n} hour|Inactive for {n} hours",
        "Inactive for {n} day|Inactive for {n} days",
      );
    case "referral_registered":
      return unitSummary(
        n,
        unit,
        "{n} minute after a referral signed up|{n} minutes after a referral signed up",
        "{n} hour after a referral signed up|{n} hours after a referral signed up",
        "{n} day after a referral signed up|{n} days after a referral signed up",
      );
    case "referral_paid":
      return unitSummary(
        n,
        unit,
        "{n} minute after a referral paid|{n} minutes after a referral paid",
        "{n} hour after a referral paid|{n} hours after a referral paid",
        "{n} day after a referral paid|{n} days after a referral paid",
      );
  }
}

export function clockHour(hour: number): string {
  return `${String(hour).padStart(2, "0")}:00`;
}
