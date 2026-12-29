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
});
