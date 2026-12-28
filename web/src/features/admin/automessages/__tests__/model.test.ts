import { describe, expect, it } from "vitest";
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
});
