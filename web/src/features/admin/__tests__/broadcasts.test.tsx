import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { useSession } from "@/store/session";
import { mockApi, resetApi } from "@/test/api";
import { ownerMe, renderApp, siteInfo } from "@/test/app";
import type { Schema } from "@/api/typed";

beforeEach(() => {
  vi.stubGlobal("matchMedia", () => ({ matches: false, addEventListener() {}, removeEventListener() {} }));
  Range.prototype.getClientRects = () =>
    ({
      length: 1,
      item: () => ({ top: 0, left: 0, bottom: 0, right: 0, width: 0, height: 0 }),
      0: { top: 0, left: 0, bottom: 0, right: 0, width: 0, height: 0 },
    }) as unknown as DOMRectList;
  Range.prototype.getBoundingClientRect = () =>
    ({ top: 0, left: 0, bottom: 0, right: 0, width: 0, height: 0, x: 0, y: 0, toJSON() {} }) as DOMRect;
  document.elementFromPoint = () => document.querySelector("[role=textbox]");
  useSession.setState({ token: null, role: null, site: null });
  useSession.getState().setToken("tok");
});
afterEach(() => {
  resetApi();
  localStorage.clear();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

const row = (over: Partial<Schema<"BroadcastRow">> = {}): Schema<"BroadcastRow"> => ({
  id: "b1",
  createdAt: "2026-10-15T12:00:00Z",
  startedAt: "2026-10-15T12:00:00Z",
  finishedAt: "2026-10-15T12:01:00Z",
  authorEmail: "owner@test.dev",
  source: "site",
  audience: "all",
  selectedCount: 0,
  button: "renew",
  status: "done",
  total: 3,
  delivered: 2,
  blocked: 1,
  otherErrors: 0,
  preview: "Hello <b>BoopVPN</b>",
  urlButtons: [],
  ...over,
});

describe("#/admin?tab=broadcasts", () => {
  it("lists history, opens details and confirms a send", async () => {
    const user = userEvent.setup();
    const reqs = mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/broadcasts": { broadcasts: [row()] },
      "GET /admin/broadcasts/{id}": {
        broadcast: row(),
        messageHtml: "Hello <b>BoopVPN</b>",
        hasPhoto: false,
        recipients: [
          { userId: "u2", email: "anna@example.com", telegramUsername: "anna", status: "delivered" },
          { userId: "u3", email: "bob@example.com", telegramId: 33, status: "blocked", telegramErrorCode: 403 },
        ],
      },
      "POST /admin/broadcasts/estimate": { matching: 3 },
      "POST /admin/broadcasts/test": { ok: true },
      "POST /admin/broadcasts": row({ status: "sending", delivered: 0, blocked: 0 }),
    });
    renderApp("/admin?tab=broadcasts");
    expect(await screen.findByRole("heading", { name: "Broadcasts" })).toBeInTheDocument();
    expect(await screen.findByText("owner@test.dev")).toBeInTheDocument();
    expect(screen.getByText("Site")).toBeInTheDocument();
    await user.click(screen.getByRole("link", { name: /2026/ }));
    expect(await screen.findByText("Recipient results")).toBeInTheDocument();
    expect(screen.getByText("anna@example.com")).toBeInTheDocument();
    expect(screen.getByText("403")).toBeInTheDocument();

    renderApp("/admin?tab=broadcasts");
    await user.click(await screen.findByRole("button", { name: "+ New broadcast" }));
    expect(await screen.findByText("Drop a picture here or click to choose")).toBeInTheDocument();
    expect(await screen.findByRole("textbox", { name: "Message text" })).toBeInTheDocument();
    await user.click(screen.getByRole("textbox", { name: "Message text" }));
    await user.paste("Hello everyone");
    await waitFor(() => expect(screen.getByRole("button", { name: "Send broadcast" })).toBeEnabled());
    await waitFor(() => expect(reqs.some((r) => r.method === "post" && r.url === "/admin/broadcasts/estimate")).toBe(true));
    await user.click(screen.getByRole("button", { name: "Send a test to yourself in Telegram" }));
    await waitFor(() => expect(reqs.some((r) => r.method === "post" && r.url === "/admin/broadcasts/test")).toBe(true));
    await user.click(screen.getByRole("button", { name: "Send broadcast" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Send broadcast" }));
    await waitFor(() => expect(reqs.some((r) => r.method === "post" && r.url === "/admin/broadcasts")).toBe(true));
  });

  it("sorts recipient results by user, status and error code", async () => {
    const user = userEvent.setup();
    const recipients: Schema<"BroadcastRecipientRow">[] = [
      { userId: "u-d", email: "dana@example.com", telegramUsername: "dana", status: "error", telegramErrorCode: 429 },
      { userId: "u-a2", email: "anna@example.com", telegramUsername: "zeta", status: "blocked", telegramErrorCode: 403 },
      { userId: "u-b", email: "bob@example.com", telegramId: 22, status: "delivered" },
      { userId: "u-a1", email: "anna@example.com", telegramUsername: "alpha", status: "pending" },
      { userId: "u-c", email: "cara@example.com", telegramUsername: "cara", status: "error", telegramErrorCode: 500 },
    ];
    mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/broadcasts": { broadcasts: [row()] },
      "GET /admin/broadcasts/{id}": (req) => {
        const status = typeof req.query.status === "string" ? req.query.status : "";
        return {
          broadcast: row(),
          messageHtml: "Hello",
          hasPhoto: false,
          recipients: status ? recipients.filter((r) => r.status === status) : recipients,
        };
      },
    });
    renderApp("/admin?tab=broadcasts&id=b1");
    await screen.findByRole("table", { name: "Recipient results" });
    const table = () => screen.getByRole("table", { name: "Recipient results" });
    const emails = () =>
      within(table())
        .getAllByRole("row")
        .slice(1)
        .map((r) => within(r).getAllByRole("cell")[0]!.querySelector("b")?.textContent);
    const codes = () =>
      within(table())
        .getAllByRole("row")
        .slice(1)
        .map((r) => within(r).getAllByRole("cell")[2]!.textContent);
    const statuses = () =>
      within(table())
        .getAllByRole("row")
        .slice(1)
        .map((r) => within(r).getAllByRole("cell")[1]!.textContent);

    expect(emails()).toEqual(["dana@example.com", "anna@example.com", "bob@example.com", "anna@example.com", "cara@example.com"]);
    expect(screen.getByRole("columnheader", { name: "User" })).toHaveAttribute("aria-sort", "none");

    await user.click(screen.getByRole("button", { name: "User" }));
    expect(screen.getByRole("columnheader", { name: "User" })).toHaveAttribute("aria-sort", "ascending");
    expect(emails()).toEqual(["anna@example.com", "anna@example.com", "bob@example.com", "cara@example.com", "dana@example.com"]);
    expect(
      within(table())
        .getAllByRole("row")
        .slice(1)
        .map((r) => r.textContent),
    ).toEqual([
      expect.stringContaining("@alpha"),
      expect.stringContaining("@zeta"),
      expect.stringContaining("Telegram 22"),
      expect.stringContaining("@cara"),
      expect.stringContaining("@dana"),
    ]);

    await user.click(screen.getByRole("button", { name: "User" }));
    expect(screen.getByRole("columnheader", { name: "User" })).toHaveAttribute("aria-sort", "descending");
    expect(emails()).toEqual(["dana@example.com", "cara@example.com", "bob@example.com", "anna@example.com", "anna@example.com"]);

    const statusBtn = screen.getByRole("button", { name: "Status" });
    statusBtn.focus();
    await user.keyboard("{Enter}");
    expect(screen.getByRole("columnheader", { name: "Status" })).toHaveAttribute("aria-sort", "ascending");
    expect(statuses()).toEqual(["Blocked the bot", "Delivered", "Failed", "Failed", "Pending"]);

    await user.keyboard("{Enter}");
    expect(screen.getByRole("columnheader", { name: "Status" })).toHaveAttribute("aria-sort", "descending");
    expect(statuses()).toEqual(["Pending", "Failed", "Failed", "Delivered", "Blocked the bot"]);

    await user.click(screen.getByRole("button", { name: "Error code" }));
    expect(codes()).toEqual(["403", "429", "500", "", ""]);
    await user.click(screen.getByRole("button", { name: "Error code" }));
    expect(codes()).toEqual(["500", "429", "403", "", ""]);

    await user.selectOptions(screen.getByRole("combobox", { name: "Status" }), "error");
    await waitFor(() => expect(emails()).toEqual(["cara@example.com", "dana@example.com"]));
    expect(screen.getByRole("columnheader", { name: "Error code" })).toHaveAttribute("aria-sort", "descending");
    expect(codes()).toEqual(["500", "429"]);
    await user.click(screen.getByRole("button", { name: "Error code" }));
    expect(codes()).toEqual(["429", "500"]);
  });

  it("sorts the whole recipient list before paging", async () => {
    const user = userEvent.setup();
    const recipients: Schema<"BroadcastRecipientRow">[] = Array.from({ length: 51 }, (_, i) => {
      const n = String(50 - i).padStart(2, "0");
      return { userId: `u${n}`, email: `user${n}@example.com`, status: "delivered" };
    });
    mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/broadcasts/{id}": {
        broadcast: row({ total: 51, delivered: 51, blocked: 0 }),
        messageHtml: "Hello",
        hasPhoto: false,
        recipients,
      },
    });
    renderApp("/admin?tab=broadcasts&id=b1");
    await screen.findByRole("table", { name: "Recipient results" });
    const firstEmail = () =>
      within(screen.getByRole("table", { name: "Recipient results" }))
        .getAllByRole("row")[1]!
        .querySelector("b")?.textContent;
    expect(firstEmail()).toBe("user50@example.com");
    expect(screen.getByText("Page 1 of 2")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "User" }));
    expect(firstEmail()).toBe("user00@example.com");
    expect(screen.getByText("Page 1 of 2")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    expect(firstEmail()).toBe("user50@example.com");
  });
});
