import { screen, waitFor } from "@testing-library/react";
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

const graph = (): Schema<"TopologyRes"> => ({
  now: "2026-12-26T12:00:00Z",
  entry: { connectedClients: 4 },
  hostkeyConfigured: true,
  nodes: [
    { id: "clients", role: "clients", name: "Clients", health: "ok", online: 4 },
    { id: "b1", role: "balancer", name: "Entry 1", health: "ok", online: 4, pingMs: 12, rxMbps: 20, txMbps: 10, healthyExits: 1 },
    {
      id: "x1",
      role: "exit",
      name: "Exit 1",
      health: "ok",
      location: "DC1",
      online: 3,
      pingMs: 28,
      rxMbps: 18,
      txMbps: 9,
      hosting: { location: "DC1", trafficUsedTb: 1.2, trafficLimitTb: 3, overQuota: false, dueDate: "2027-01-26", daysRemaining: 31 },
    },
  ],
  edges: [
    { from: "clients", to: "b1", pingMs: 12, trafficShare: 1 },
    { from: "b1", to: "x1", pingMs: 16, trafficShare: 1 },
  ],
  incidents: [
    { id: "i1", ts: "2026-12-26T11:00:00Z", level: "warn", kind: "restart", message: "Exit 1", nodeId: "x1", edgeFrom: "b1", edgeTo: "x1" },
  ],
});

describe("#/admin?tab=topology", () => {
  it("draws the three columns, opens node details and filters users by node", async () => {
    const user = userEvent.setup();
    const reqs = mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/topology": graph(),
      "GET /admin/users": { users: [], sharingThreshold: 5, telegramUsernames: false, total: 0, page: 1, pageSize: 50, offset: 0 },
    });
    const { router } = renderApp("/admin?tab=topology");
    expect(await screen.findByText("1. ENTRY POINT")).toBeInTheDocument();
    expect(screen.getByText("2. BALANCERS")).toBeInTheDocument();
    expect(screen.getByText("3. EXIT NODES")).toBeInTheDocument();
    expect(screen.getByText("Clients")).toBeInTheDocument();
    expect(screen.getByText("DC1")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Exit 1" }));
    expect(await screen.findByText("Users online")).toBeInTheDocument();
    expect(screen.getByText("Hosting (Hostkey)")).toBeInTheDocument();
    await user.click(screen.getByRole("link", { name: "User list (3)" }));
    await waitFor(() => expect(router.state.location.search).toMatchObject({ tab: "users", server: "x1" }));
    await waitFor(() => expect(reqs.some((r) => r.url === "/admin/users" && r.query.server === "x1")).toBe(true));
  });

  it("an incident opens the matching node", async () => {
    const user = userEvent.setup();
    mockApi({ "GET /site": siteInfo(), "GET /me": ownerMe(), "GET /admin/topology": graph() });
    renderApp("/admin?tab=topology");
    await screen.findByText("1. ENTRY POINT");
    await user.click(screen.getByRole("button", { name: /2026-12-26T11:00:00Z/ }));
    expect(await screen.findByText("Ping to the node")).toBeInTheDocument();
    expect(screen.getByText("Hosting (Hostkey)")).toBeInTheDocument();
  });
});
