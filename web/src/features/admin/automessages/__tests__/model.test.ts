import { describe, expect, it } from "vitest";
import { clockHour, ruleSummary } from "../copy";
import { BUTTONS, TRIGGERS, VARS, audiencesFor, emptyDraft, normalizeDraft, renderPreview, toReq, type Rule, type RuleReq } from "../model";

describe("auto-message preview", () => {
  it("substitutes sample variables", () => {
    expect(renderPreview("Left {days_left} until {expires_at}. {ref_link} {tariff}")).toBe(
      "Left 3 until 31.12.2026. https://t.me/BoopVPN_bot?start=ref_demo пробный",
    );
    expect(VARS[0]).toEqual({ token: "{tariff}", label: "Tariff" });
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

  it("summaries cover the thirteen triggers", () => {
    expect(ruleSummary("expiring_soon", 3, "days")).toBe("3 days before it ends");
    expect(ruleSummary("paid_not_connected", 6, "hours")).toBe("Paid, but did not connect in 6 hours");
    expect(ruleSummary("start_no_purchase", 24, "hours")).toBe("Started the bot and did not buy in 24 hours");
    expect(ruleSummary("registered_not_connected", 1, "days")).toBe("Registered, but did not connect in 1 day");
    expect(ruleSummary("registered_not_connected", 5, "minutes")).toBe("Registered, but did not connect in 5 minutes");
    expect(ruleSummary("expiring_soon", 1, "minutes")).toBe("1 minute before it ends");
    expect(ruleSummary("expired_ago", 3, "days")).toBe("3 days after the subscription ended");
    expect(clockHour(10)).toBe("10:00");
  });

  it("lists the registered trigger after start without purchase", () => {
    const ids = TRIGGERS.map((x) => x.id);
    expect(ids.indexOf("registered_not_connected")).toBe(ids.indexOf("start_no_purchase") + 1);
    expect(TRIGGERS.find((x) => x.id === "registered_not_connected")?.label).toBe("Registered, not connected yet");
  });

  it("hides trial only after the trial has ended", () => {
    expect(audiencesFor("trial_expired_ago").map((x) => x.id)).not.toContain("trial_only");
    expect(audiencesFor("registered_not_connected").map((x) => x.id)).toContain("trial_only");
    const draft = { ...emptyDraft(), triggerType: "trial_expired_ago", audienceFilter: "trial_only" } as RuleReq;
    expect(normalizeDraft(draft).audienceFilter).toBe("all_tg");
  });

  it("labels the guide button as Connect VPN", () => {
    expect(BUTTONS.find((x) => x.id === "guide")?.label).toBe("Connect VPN");
  });
});
