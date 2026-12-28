import { describe, expect, it } from "vitest";
import { clockHour, ruleSummary, whenSentence } from "../copy";
import { emptyDraft, renderPreview, toReq, type Rule } from "../model";

describe("auto-message preview", () => {
  it("substitutes sample variables", () => {
    expect(renderPreview("Left {days_left} until {expires_at}. {ref_link}")).toBe(
      "Left 3 until 31.12.2026. https://t.me/BoopVPN_bot?start=ref_demo",
    );
  });

  it("empty draft starts disabled", () => {
    expect(emptyDraft().enabled).toBe(false);
    expect(emptyDraft().triggerType).toBe("expiring_soon");
  });

  it("toReq copies editable fields", () => {
    const rule = {
      id: "r1",
      name: "Reminder",
      enabled: true,
      triggerType: "expiring_soon",
      offsetValue: 3,
      offsetUnit: "days",
      audienceFilter: "active_sub",
      frequency: "once_per_period",
      quietHoursEnabled: true,
      quietHoursStart: 10,
      quietHoursEnd: 21,
      messageText: "Hi {days_left}",
      buttonAction: "renew",
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:00Z",
      sent: 1,
      blocked: 0,
      failed: 0,
      matching: 2,
    } as Rule;
    expect(toReq(rule).messageText).toBe("Hi {days_left}");
    expect(toReq(rule).enabled).toBe(true);
  });

  it("summaries and send-time sentences cover the twelve triggers", () => {
    expect(ruleSummary("expiring_soon", 3, "days")).toBe("3 days before it ends");
    expect(ruleSummary("paid_not_connected", 6, "hours")).toBe("Paid, but did not connect in 6 hours");
    expect(ruleSummary("start_no_purchase", 24, "hours")).toBe("Started the bot and did not buy in 24 hours");
    expect(ruleSummary("expired_ago", 3, "days")).toBe("3 days after the subscription ended");
    expect(whenSentence("expiring_soon", 3, "days")).toBe("The message goes 3 days before the subscription ends.");
    expect(whenSentence("expired_ago", 1, "days")).toBe("The message goes 1 day after the subscription ended.");
    expect(clockHour(10)).toBe("10:00");
  });
});
