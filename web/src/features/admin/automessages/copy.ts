/**
 * Human-readable labels for auto-message rules: trigger names, list summaries,
 * the live "when it sends" sentence, and the offset field caption.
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

export function whenSentence(trigger: Trigger, n: number, unit: OffsetUnit): string {
  const hours = unit === "hours";
  switch (trigger) {
    case "expiring_soon":
      return hours
        ? tp(n, "The message goes {n} hour before the subscription ends.|The message goes {n} hours before the subscription ends.")
        : tp(n, "The message goes {n} day before the subscription ends.|The message goes {n} days before the subscription ends.");
    case "expired_ago":
      return hours
        ? tp(n, "The message goes {n} hour after the subscription ended.|The message goes {n} hours after the subscription ended.")
        : tp(n, "The message goes {n} day after the subscription ended.|The message goes {n} days after the subscription ended.");
    case "trial_expiring_soon":
      return hours
        ? tp(n, "The message goes {n} hour before the trial ends.|The message goes {n} hours before the trial ends.")
        : tp(n, "The message goes {n} day before the trial ends.|The message goes {n} days before the trial ends.");
    case "trial_expired_ago":
      return hours
        ? tp(n, "The message goes {n} hour after the trial ended.|The message goes {n} hours after the trial ended.")
        : tp(n, "The message goes {n} day after the trial ended.|The message goes {n} days after the trial ended.");
    case "start_no_purchase":
      return hours
        ? tp(
            n,
            "The message goes if the person started the bot and did not buy within {n} hour.|The message goes if the person started the bot and did not buy within {n} hours.",
          )
        : tp(
            n,
            "The message goes if the person started the bot and did not buy within {n} day.|The message goes if the person started the bot and did not buy within {n} days.",
          );
    case "first_payment":
      return hours
        ? tp(n, "The message goes {n} hour after the first payment.|The message goes {n} hours after the first payment.")
        : tp(n, "The message goes {n} day after the first payment.|The message goes {n} days after the first payment.");
    case "renewal_payment":
      return hours
        ? tp(n, "The message goes {n} hour after a renewal.|The message goes {n} hours after a renewal.")
        : tp(n, "The message goes {n} day after a renewal.|The message goes {n} days after a renewal.");
    case "pending_payment":
      return hours
        ? tp(
            n,
            "The message goes if a payment is still pending after {n} hour.|The message goes if a payment is still pending after {n} hours.",
          )
        : tp(
            n,
            "The message goes if a payment is still pending after {n} day.|The message goes if a payment is still pending after {n} days.",
          );
    case "paid_not_connected":
      return hours
        ? tp(
            n,
            "The message goes if the person paid and did not connect within {n} hour.|The message goes if the person paid and did not connect within {n} hours.",
          )
        : tp(
            n,
            "The message goes if the person paid and did not connect within {n} day.|The message goes if the person paid and did not connect within {n} days.",
          );
    case "inactive_days":
      return hours
        ? tp(
            n,
            "The message goes if the person has been inactive for {n} hour.|The message goes if the person has been inactive for {n} hours.",
          )
        : tp(
            n,
            "The message goes if the person has been inactive for {n} day.|The message goes if the person has been inactive for {n} days.",
          );
    case "referral_registered":
      return hours
        ? tp(n, "The message goes {n} hour after a referral signed up.|The message goes {n} hours after a referral signed up.")
        : tp(n, "The message goes {n} day after a referral signed up.|The message goes {n} days after a referral signed up.");
    case "referral_paid":
      return hours
        ? tp(n, "The message goes {n} hour after a referral paid.|The message goes {n} hours after a referral paid.")
        : tp(n, "The message goes {n} day after a referral paid.|The message goes {n} days after a referral paid.");
  }
}

export function clockHour(hour: number): string {
  return `${String(hour).padStart(2, "0")}:00`;
}
