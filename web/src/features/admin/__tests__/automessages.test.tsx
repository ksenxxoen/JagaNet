import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { useSession } from "@/store/session";
import { mockApi, resetApi } from "@/test/api";
import { ownerMe, renderApp, siteInfo } from "@/test/app";
import type { Schema } from "@/api/typed";

beforeEach(() => {
  vi.stubGlobal("matchMedia", () => ({ matches: false, addEventListener() {}, removeEventListener() {} }));
  useSession.setState({ token: null, role: null, site: null });
  useSession.getState().setToken("tok");
});
afterEach(() => {
  resetApi();
  localStorage.clear();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

const rule = (over: Partial<Schema<"AutoMessageRule">> = {}): Schema<"AutoMessageRule"> => ({
  id: "r1",
  name: "Subscription reminder",
  enabled: false,
  triggerType: "expiring_soon",
  offsetValue: 3,
  offsetUnit: "days",
  audienceFilter: "active_sub",
  frequency: "once_per_period",
  quietHoursEnabled: true,
  quietHoursStart: 10,
  quietHoursEnd: 21,
  messageText: "Hello, {days_left} days left, {expires_at}.",
  buttonAction: "renew",
  createdAt: "2026-01-01T00:00:00Z",
  updatedAt: "2026-01-01T00:00:00Z",
  sent: 142,
  blocked: 6,
  failed: 0,
  matching: 14,
  ...over,
});

describe("#/admin?tab=automessages", () => {
  it("lists rules, substitutes preview variables and saves", async () => {
    const user = userEvent.setup();
    const reqs = mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/auto-messages": { rules: [rule()], userCooldownMinutes: 5 },
      "POST /admin/auto-messages/estimate": { matching: 14 },
      "PUT /admin/auto-messages/{id}": (req) => ({ ...rule(), ...(req.body as object), matching: 14 }),
      "PUT /admin/auto-messages/settings": (req) => ({
        rules: [rule()],
        userCooldownMinutes: (req.body as { userCooldownMinutes: number }).userCooldownMinutes,
      }),
      "POST /admin/auto-messages/{id}/test": { ok: true },
    });
    renderApp("/admin?tab=automessages");
    expect(await screen.findByRole("heading", { name: "Auto-messages bot" })).toBeInTheDocument();
    expect(await screen.findByRole("button", { name: /Subscription reminder/ })).toBeInTheDocument();
    expect(screen.getByText("3 days before it ends")).toBeInTheDocument();
    expect(screen.getByText("Hello, 3 days left, 31.12.2026.")).toBeInTheDocument();
    expect(screen.queryByText("The bot writes to people in Telegram when a rule condition matches.")).not.toBeInTheDocument();
    expect(screen.queryByText("Example with filled-in data")).not.toBeInTheDocument();
    expect(screen.queryByText("The message goes 3 days before the subscription ends.")).not.toBeInTheDocument();
    expect(screen.queryByText("The bot replaces words in curly braces with each person's data.")).not.toBeInTheDocument();
    expect(screen.queryByText("Messages are not sent. Turn the rule on when everything is set.")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Event" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Recipients" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Message text" })).toBeInTheDocument();
    expect(screen.queryByText("When to send")).not.toBeInTheDocument();
    expect(screen.queryByText("Who and how often")).not.toBeInTheDocument();
    expect(screen.queryByText("What to write")).not.toBeInTheDocument();
    expect(await screen.findByText("14")).toBeInTheDocument();
    expect(screen.getByText("people match the condition")).toBeInTheDocument();
    expect(screen.getByText("142")).toBeInTheDocument();
    expect(screen.getByText("Rule is off")).toBeInTheDocument();

    const insert = screen.getByText("Insert:").parentElement!;
    expect(
      within(insert)
        .getAllByRole("button")
        .map((b) => b.textContent),
    ).toEqual(["Tariff", "Days left", "End date", "Referral link"]);
    await user.click(screen.getByRole("button", { name: "Insert Tariff" }));
    expect(screen.getByLabelText("Message text")).toHaveValue("Hello, {days_left} days left, {expires_at}. {tariff}");
    await user.click(screen.getByRole("button", { name: "Insert Days left" }));
    expect(screen.getByLabelText("Message text")).toHaveValue("Hello, {days_left} days left, {expires_at}. {tariff} {days_left}");

    await user.selectOptions(screen.getByLabelText("Event"), "paid_not_connected");
    await user.clear(screen.getByLabelText("How far ahead"));
    await user.type(screen.getByLabelText("How far ahead"), "6");
    await user.selectOptions(screen.getByLabelText("Unit"), "hours");
    expect(screen.getByLabelText("Event")).toHaveValue("paid_not_connected");
    expect(screen.getByLabelText("How far ahead")).toHaveValue(6);
    expect(screen.getByLabelText("Unit")).toHaveValue("hours");
    expect(
      within(screen.getByLabelText("Unit"))
        .getAllByRole("option")
        .map((o) => (o as HTMLOptionElement).value),
    ).toEqual(["minutes", "hours", "days"]);
    await user.selectOptions(screen.getByLabelText("Unit"), "minutes");
    expect(screen.getByLabelText("Unit")).toHaveValue("minutes");

    await user.selectOptions(screen.getByLabelText("Event"), "registered_not_connected");
    expect(screen.getByLabelText("Event")).toHaveValue("registered_not_connected");
    expect(screen.getByLabelText("How long after")).toHaveValue(1);
    expect(screen.getByLabelText("Unit")).toHaveValue("days");
    expect(screen.getByRole("option", { name: "Registered, not connected yet" })).toBeInTheDocument();
    expect(screen.getByRole("option", { name: "Connect VPN" })).toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText("Recipients"), "Trial only");
    await user.selectOptions(screen.getByLabelText("Event"), "trial_expired_ago");
    expect(screen.getByLabelText("Recipients")).toHaveValue("all_tg");
    expect(screen.queryByRole("option", { name: "Trial only" })).not.toBeInTheDocument();

    await user.click(screen.getAllByRole("button", { name: "Save" })[1]!);
    await waitFor(() => expect(reqs.some((r) => r.method === "put" && r.url === "/admin/auto-messages/r1")).toBe(true));

    await user.click(screen.getByRole("button", { name: "Send a test to yourself in Telegram" }));
    await waitFor(() => expect(reqs.some((r) => r.method === "post" && r.url === "/admin/auto-messages/r1/test")).toBe(true));
  });

  it("the admin tab bar wraps and does not scroll", async () => {
    mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/auto-messages": { rules: [rule()], userCooldownMinutes: 5 },
      "POST /admin/auto-messages/estimate": { matching: 0 },
    });
    renderApp("/admin?tab=automessages");
    const nav = await screen.findByRole("navigation", { name: "Admin panel" });
    expect(nav.className).toContain("flex-wrap");
    expect(nav.className).toContain("overflow-visible");
    expect(within(nav).getByRole("link", { name: "Auto-messages" })).toHaveAttribute("aria-current", "page");
  });

  it("keeps the delivery card free of the empty-state caption", async () => {
    mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/auto-messages": { rules: [rule({ sent: 0, blocked: 0, failed: 0 })], userCooldownMinutes: 5 },
      "POST /admin/auto-messages/estimate": { matching: 0 },
    });
    renderApp("/admin?tab=automessages");
    expect(await screen.findByRole("heading", { name: "Delivery" })).toBeInTheDocument();
    expect(screen.queryByText("Figures appear after the first send.")).not.toBeInTheDocument();
  });

  it("shows the notification frequency setting and saves it", async () => {
    const user = userEvent.setup();
    const reqs = mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/auto-messages": { rules: [rule()], userCooldownMinutes: 5 },
      "POST /admin/auto-messages/estimate": { matching: 14 },
      "PUT /admin/auto-messages/settings": (req) => ({
        rules: [rule()],
        userCooldownMinutes: (req.body as { userCooldownMinutes: number }).userCooldownMinutes,
      }),
    });
    renderApp("/admin?tab=automessages");
    expect(await screen.findByRole("heading", { name: "Notification frequency" })).toBeInTheDocument();
    expect(screen.getByText("No more than one message every 5 minutes per user")).toBeInTheDocument();
    expect(screen.getByText("If the condition no longer matches when the wait ends, the message is not sent.")).toBeInTheDocument();
    expect(screen.getByLabelText("Notification frequency")).toHaveValue(5);
    expect(await screen.findByText("14")).toBeInTheDocument();
    expect(screen.getByText("people match the condition")).toBeInTheDocument();

    await user.clear(screen.getByLabelText("Notification frequency"));
    await user.type(screen.getByLabelText("Notification frequency"), "12");
    expect(screen.getByText("No more than one message every 12 minutes per user")).toBeInTheDocument();
    await user.click(screen.getAllByRole("button", { name: "Save" })[0]!);
    await waitFor(() =>
      expect(
        reqs.some(
          (r) =>
            r.method === "put" &&
            r.url === "/admin/auto-messages/settings" &&
            (r.body as { userCooldownMinutes: number }).userCooldownMinutes === 12,
        ),
      ).toBe(true),
    );
  });
});
