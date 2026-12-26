import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { useSession } from "@/store/session";
import { mockApi, resetApi } from "@/test/api";
import { ownerMe, renderApp, serversOverview, siteInfo } from "@/test/app";
import type { Schema } from "@/api/typed";
import { bezier, place, placeBadges } from "../model";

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

export const graph = (): Schema<"TopologyRes"> => ({
  now: "2026-12-26T12:00:00Z",
  entry: { connectedClients: 4 },
  hostkeyConfigured: true,
  inactive: [{ id: "off-1", name: "Spare", reason: "maintenance" }],
  nodes: [
    { id: "clients", role: "clients", name: "Clients", health: "ok", online: 4, serverIds: [] },
    {
      id: "b1",
      role: "balancer",
      name: "Entry 1",
      health: "ok",
      online: 4,
      pingMs: 12,
      rxMbps: 20,
      txMbps: 10,
      healthyExits: 1,
      uptime: 63576,
      serverIds: ["b1"],
    },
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
      hosting: { location: "Region A", trafficUsedTb: 0, trafficLimitTb: 3, overQuota: false, dueDate: "2027-01-26", daysRemaining: 31 },
      serverIds: [],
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

describe("topology layout", () => {
  it("centers the clients card and draws a cubic curve", () => {
    const nodes = [...graph().nodes, { id: "x2", role: "exit" as const, name: "Exit 2", health: "ok", serverIds: [] }];
    const layout = place(nodes);
    const clients = layout.pos.get("clients")!;
    const first = layout.pos.get("x1")!;
    const second = layout.pos.get("x2")!;
    expect(clients.y).toBeGreaterThan(first.y);
    expect(clients.y).toBeLessThan(second.y);
    expect(layout.colX.balancers - (layout.colX.clients + 236)).toBeGreaterThanOrEqual(140);
    expect(layout.colX.exits - (layout.colX.balancers + 236)).toBeGreaterThanOrEqual(140);
    expect(bezier(10, 20, 80, 60).d).toContain("C ");
  });

  it("keeps hop badges from overlapping", () => {
    const nodes: Schema<"TopologyNode">[] = [
      { id: "clients", role: "clients", name: "Clients", health: "ok", serverIds: [] },
      { id: "b1", role: "balancer", name: "B1", health: "ok", serverIds: ["b1"] },
      { id: "b2", role: "balancer", name: "B2", health: "ok", serverIds: ["b2"] },
      { id: "x1", role: "exit", name: "X1", health: "ok", serverIds: [] },
      { id: "x2", role: "exit", name: "X2", health: "ok", serverIds: [] },
      { id: "x3", role: "exit", name: "X3", health: "ok", serverIds: [] },
    ];
    const layout = place(nodes);
    const hops = [
      ["b1", "x1"],
      ["b1", "x2"],
      ["b1", "x3"],
      ["b2", "x1"],
      ["b2", "x2"],
      ["b2", "x3"],
    ] as const;
    const badges = placeBadges(
      hops.map(([from, to]) => {
        const a = layout.pos.get(from)!;
        const b = layout.pos.get(to)!;
        return {
          key: `${from}>${to}`,
          x1: a.x + 236,
          y1: a.y + 68,
          x2: b.x,
          y2: b.y + 68,
          w: 78,
          source: from === "b1" ? 0 : 1,
          sources: 2,
          target: Number(to.slice(1)) - 1,
          targets: 3,
        };
      }),
    );
    expect(badges).toHaveLength(6);
    for (let i = 0; i < badges.length; i++) {
      for (let j = i + 1; j < badges.length; j++) {
        const a = badges[i];
        const b = badges[j];
        const hit = a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y;
        expect(hit, `${a.key} overlaps ${b.key}`).toBe(false);
      }
    }
  });
});

describe("#/status topology", () => {
  it("draws the three columns, opens node details and filters users by node", async () => {
    const user = userEvent.setup();
    const reqs = mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/topology": graph(),
      "GET /admin/servers/overview": serversOverview(),
      "GET /admin/users": { users: [], sharingThreshold: 5, telegramUsernames: false, total: 0, page: 1, pageSize: 50, offset: 0 },
    });
    const { router } = renderApp("/status");
    expect(await screen.findByText("1. ENTRY POINT")).toBeInTheDocument();
    expect(screen.getByText("2. BALANCERS")).toBeInTheDocument();
    expect(screen.getByText("3. EXIT NODES")).toBeInTheDocument();
    expect(screen.getByText("Clients")).toBeInTheDocument();
    expect(screen.getByText("Exit server, Region A")).toBeInTheDocument();
    expect(screen.getByText("12 ms, 100%")).toBeInTheDocument();
    expect(screen.getByText("Quota: 0 / 3 TB")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Entry 1" }));
    expect(await screen.findByText("17 h 39 min")).toBeInTheDocument();
    expect(screen.getByText("30 Mbit/s short")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Exit 1" }));
    expect(await screen.findByText("Users online")).toBeInTheDocument();
    expect(screen.getByText("Hosting (Hostkey)")).toBeInTheDocument();
    await user.click(screen.getByRole("link", { name: "User list (3)" }));
    await waitFor(() => expect(router.state.location.search).toMatchObject({ tab: "users", server: "x1" }));
    await waitFor(() => expect(reqs.some((r) => r.url === "/admin/users" && r.query.server === "x1")).toBe(true));
  });

  it("an edge shows the full route ping and an incident opens the matching node", async () => {
    const user = userEvent.setup();
    mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/topology": graph(),
      "GET /admin/servers/overview": serversOverview(),
    });
    renderApp("/status");
    await screen.findByText("1. ENTRY POINT");
    await user.click(screen.getByText("16 ms, 100%"));
    expect(await screen.findByText("Full route ping Clients -> Exit 1: 28 ms")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Hide incident list" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Show incident list (1)" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "11:00 Exit 1" }));
    expect(await screen.findByText("Ping to the node")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Hide incident list" })).toBeInTheDocument();
  });

  it("keeps routing revision in the balancer card and formats balancer events", async () => {
    const user = userEvent.setup();
    mockApi({
      "GET /site": siteInfo(),
      "GET /me": ownerMe(),
      "GET /admin/topology": {
        ...graph(),
        sticky: {
          enabled: true,
          exits: [],
          revisions: [{ entryId: "b1", latest: "2", applied: "2" }],
          recent: [
            {
              ts: "2026-12-26T12:00:00Z",
              kind: "drain",
              entryId: "b1",
              exitId: "x1",
              userCount: 2,
              message: "Drained 2 users from a degraded exit (b1, x1)",
            },
          ],
        },
      },
      "GET /admin/servers/overview": serversOverview(),
    });
    renderApp("/status");
    await screen.findByText("1. ENTRY POINT");
    expect(screen.queryByText("b1: 2 / 2")).not.toBeInTheDocument();
    await user.click(screen.getByText("Recent balancer events"));
    expect(await screen.findByText(/Drained 2 users from a degraded exit/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Entry 1" }));
    expect(await screen.findByText("Routing revision")).toBeInTheDocument();
    expect(screen.getByText("Routing revision 2 of 2")).toBeInTheDocument();
  });
});
