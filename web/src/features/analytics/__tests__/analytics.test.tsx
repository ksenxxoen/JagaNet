import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { useSession } from "@/store/session";
import { mockApi, resetApi, type MockRequest } from "@/test/api";
import { analyticsServer, analyticsUser, ownerMe, renderApp, siteInfo, trafficPoints, trafficSplit } from "@/test/app";
import { devCount, segmentHint, torrentShare, userName } from "../model";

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

const owner = { "GET /site": siteInfo(), "GET /me": ownerMe() } as const;
const asked = (reqs: MockRequest[], url: string) => reqs.filter((r) => r.url === url);

const overview = {
  period: "7d",
  bucket: "day",
  totals: trafficSplit(),
  users: 5,
  activeDevices: 6,
  online: 3,
  points: trafficPoints(),
  servers: [
    analyticsServer({ id: "off", name: "Old node", active: false }),
    analyticsServer(),
    analyticsServer({ id: "nl", name: "NL 1", classes: "no nDPI" }),
  ],
};

const commercialUser = analyticsUser({
  commercial: {
    subStatus: "active",
    planName: "Yearly",
    expiresAt: "2027-01-15T00:00:00Z",
    daysLeft: 18,
    ltvMinor: 196000,
    paidOrders: 4,
    renewals: 3,
    avgCheckMinor: 49000,
    abandonedOrders: 0,
    abandonedAmountMinor: 0,
    referralClicks: 18,
    invitedFriends: 3,
    bonusDays: 21,
    funnelStage: "renewed",
    botBlocked: false,
    segments: ["vip", "loyal"],
    source: "referral",
    referrerHandle: "marina_v",
  },
  technical: {
    online: true,
    traffic: trafficSplit(),
    trafficAllTime: trafficSplit(),
    torrentSharePct: 1,
    activeDays: 26,
    periodDays: 30,
    client: "Happ",
    os: "iPhone",
    subFetchCount: 2,
    devices: 2,
    uniqueIps: 3,
    ipLimitRejects: 0,
    ipLimitKicks: 0,
    fingerprintOverlap: 0,
    failures: 0,
    diagnostics: 1,
  },
});

const usersList = {
  period: "7d",
  mode: "commercial",
  total: 1,
  page: 1,
  pageSize: 10,
  users: [commercialUser],
  commercialSummary: {
    usersTotal: 1,
    usersNew: 0,
    paidActive: 1,
    paidSharePct: 100,
    trialActive: 0,
    ltvMinor: 196000,
    avgCheckMinor: 49000,
    paidOrders: 4,
    churnRisk: 0,
    hotLeads: 0,
  },
  technicalSummary: {
    onlineNow: 1,
    usersTotal: 1,
    traffic: trafficSplit(),
    torrentSharePct: 10,
    torrentHeavyUsers: 0,
    ipLimitUsers: 0,
  },
};

describe("analytics helpers", () => {
  it("torrent share, device counts and Telegram accounts", () => {
    expect(torrentShare(trafficSplit())).toBe(10);
    expect(torrentShare(trafficSplit({ down: 0, up: 0 }))).toBeNull();
    expect(devCount(3, 2)).toBe("3 / 3");
    expect(userName({ name: "x@telegram.invalid", email: "x@telegram.invalid" })).toBe("Telegram account");
    expect(userName({ name: "x@telegram.invalid", email: "x@telegram.invalid", telegramUsername: "ann" })).toBe("@ann");
    expect(userName({ name: "x@telegram.invalid", email: "x@telegram.invalid", telegramFirstName: "Ann", telegramLastName: "S" })).toBe(
      "Ann S",
    );
    expect(userName({ name: "x@telegram.invalid", email: "x@telegram.invalid", telegramUsername: "ann", telegramFirstName: "Ann" })).toBe(
      "@ann",
    );
    expect(userName({ name: "Anna", email: "anna@example.test" })).toBe("Anna");
  });
});

describe("#/analytics", () => {
  it("servers: the totals, the chart and the servers, switched-off ones last; the period is remembered", async () => {
    const reqs = mockApi({ ...owner, "GET /admin/analytics": overview });
    renderApp("/analytics?period=30d");
    const table = await screen.findByRole("table", { name: "Servers" });
    expect(asked(reqs, "/admin/analytics")[0].query).toEqual({ period: "30d" });
    expect(localStorage.getItem("anPeriod")).toBe("30d");
    expect(screen.getAllByText(/^10[,.]0 (GB|ГБ)$/).length).toBeGreaterThan(0);
    expect(screen.getByRole("img", { name: "Traffic" })).toBeInTheDocument();
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows.map((r) => within(r).getAllByRole("cell")[0].textContent)).toEqual([
      "Germany 1Frankfurt, DE",
      "NL 1Frankfurt, DE",
      "Old nodeFrankfurt, DE",
    ]);
    expect(rows[0]).toHaveTextContent("10%");
    expect(rows[1]).toHaveTextContent("no data");
    expect(within(rows[0]).getByRole("link", { name: "Germany 1" })).toHaveAttribute("href", "/analytics?period=30d&server=de-1");
    expect(screen.getByRole("link", { name: "Users" })).toHaveAttribute("href", "/analytics?period=30d&view=users");
  });

  it("uses the saved period and changes it from the chips", async () => {
    localStorage.setItem("anPeriod", "90d");
    const user = userEvent.setup();
    const reqs = mockApi({ ...owner, "GET /admin/analytics": overview });
    renderApp("/analytics");
    await screen.findByRole("table", { name: "Servers" });
    expect(asked(reqs, "/admin/analytics")[0].query).toEqual({ period: "90d" });
    await user.click(screen.getByRole("button", { name: "24 hours" }));
    await waitFor(() => expect(asked(reqs, "/admin/analytics").at(-1)!.query).toEqual({ period: "24h" }));
    expect(localStorage.getItem("anPeriod")).toBe("24h");
  });

  it("users: commercial mode, search and technical switch go to the server", async () => {
    const user = userEvent.setup();
    const reqs = mockApi({
      ...owner,
      "GET /admin/analytics/users": (r) => ({
        ...usersList,
        period: String(r.query.period ?? "7d"),
        mode: String(r.query.mode ?? "commercial"),
        users: r.query.q ? [commercialUser] : [commercialUser, analyticsUser({ id: "u8", name: "Ben", email: "ben@example.test" })],
        total: r.query.q ? 1 : 2,
      }),
    });
    const { router } = renderApp("/analytics?view=users");
    expect(await screen.findByRole("button", { name: "Commerce and marketing" })).toBeInTheDocument();
    expect(screen.getByText("Users total")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Users" })).toHaveAttribute("aria-current", "page");
    await user.type(screen.getByRole("searchbox", { name: "Search" }), "anna{Enter}");
    await waitFor(() =>
      expect(asked(reqs, "/admin/analytics/users").at(-1)!.query).toMatchObject({ period: "7d", q: "anna", mode: "commercial" }),
    );
    expect(router.state.location.search).toMatchObject({ view: "users", q: "anna" });
    await user.click(screen.getByRole("button", { name: "Technical" }));
    await waitFor(() => expect(asked(reqs, "/admin/analytics/users").at(-1)!.query).toMatchObject({ mode: "technical" }));
    expect(router.state.location.search).toMatchObject({ view: "users", mode: "technical" });
    expect(await screen.findByText("Currently online")).toBeInTheDocument();
  });

  it("users: Table / Chart toggle loads the chart and keeps it in the address", async () => {
    const user = userEvent.setup();
    const point = {
      ts: "2026-10-15T00:00:00Z",
      newUsers: 2,
      paidActive: 1,
      trial: 0,
      paySumMinor: 30000,
      payCount: 1,
      firstPays: 1,
      renewals: 0,
      activeUsers: 1,
      newDevices: 0,
      trafficBytes: 1000,
      onlinePeak: 1,
      newBySource: { organic: 2 },
      payBySource: { organic: 30000 },
      paidBySource: { organic: 1 },
    };
    mockApi({
      ...owner,
      "GET /admin/analytics/users": usersList,
      "GET /admin/analytics/users/chart": {
        period: "7d",
        bucket: "day",
        points: [point, { ...point, ts: "2026-10-16T00:00:00Z", newUsers: 1, paidActive: 1 }],
        sources: [{ key: "organic", newUsers: 3, paySumMinor: 30000, paidActive: 1 }],
        snapshotsFiltered: false,
        filteredUsers: 1,
      },
    });
    const { router } = renderApp("/analytics?view=users");
    expect(await screen.findByRole("button", { name: "Table" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Chart" }));
    expect(await screen.findByText("Users over time")).toBeInTheDocument();
    expect(router.state.location.search).toMatchObject({ view: "users", chart: "1" });
    expect(localStorage.getItem("anUsersChart")).toBe("1");
    await user.click(screen.getByRole("button", { name: "Table" }));
    expect(await screen.findByRole("table")).toBeInTheDocument();
  });

  it("a segment pill shows what the status means on hover", async () => {
    const user = userEvent.setup();
    mockApi({
      ...owner,
      "GET /admin/analytics/users": usersList,
    });
    renderApp("/analytics?view=users");
    const pill = await screen.findByLabelText(`VIP. ${segmentHint("vip")}`);
    expect(pill).toHaveAttribute("title", segmentHint("vip"));
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    await user.hover(pill);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(segmentHint("vip"));
    expect(segmentHint("abuse")).toBe(
      "Torrent share of 20% or more, IP limit rejects or kicks, or a fingerprint shared with another account",
    );
    expect(segmentHint("new")).toBe("Registered in the last 7 days");
  });

  it("a server's page with the breadcrumbs back and its users", async () => {
    mockApi({
      ...owner,
      "GET /admin/analytics/servers/{id}": {
        period: "7d",
        bucket: "hour",
        server: analyticsServer(),
        points: trafficPoints(),
        users: [analyticsUser()],
      },
    });
    renderApp("/analytics?server=de-1");
    expect(await screen.findByRole("heading", { name: "Germany 1" })).toBeInTheDocument();
    const crumbs = screen.getByRole("navigation", { name: "Breadcrumbs" });
    expect(within(crumbs).getByRole("link", { name: "All servers" })).toHaveAttribute("href", "/analytics?period=7d");
    expect(within(screen.getByRole("table", { name: "Users" })).getByRole("link", { name: "Anna" })).toHaveAttribute(
      "href",
      "/analytics?period=7d&user=u7",
    );
  });

  it("a person's page has commercial and technical sections and no servers table", async () => {
    mockApi({
      ...owner,
      "GET /admin/analytics/users/{id}": {
        period: "7d",
        bucket: "day",
        user: commercialUser,
        points: trafficPoints(),
        servers: [{ id: "de-1", name: "Germany 1", countryCode: "DE", traffic: trafficSplit() }],
        devices: [
          {
            id: "dev1",
            name: "Pixel",
            platform: "android",
            serverName: "Germany 1",
            countryCode: "DE",
            traffic: trafficSplit(),
            removed: false,
            outsideLimit: false,
          },
        ],
        commercial: {
          funnel: [
            { key: "registered", at: "2023-12-01T00:00:00Z", done: true },
            { key: "bot", at: "2023-12-01T00:00:00Z", done: true },
            { key: "key", at: "2023-12-01T00:00:00Z", done: true },
            { key: "connected", at: "2023-12-02T00:00:00Z", done: true },
            { key: "paid", at: "2023-12-03T00:00:00Z", done: true },
            { key: "renewed", at: "2024-01-15T00:00:00Z", done: true },
          ],
          funnelDone: 6,
          funnelTotal: 6,
          orders: [{ id: "o1", at: "2023-12-03T00:00:00Z", label: "Yearly", amountMinor: 49000, currency: "RUB", status: "paid" }],
          communications: [],
          supportOpen: 0,
          supportTotal: 0,
        },
        technical: {
          days: [{ ts: "2026-11-08T00:00:00Z", down: 3e9, up: 1e9, torrent: 5e8, active: true }],
          protocols: [{ name: "vless", count: 10, sharePct: 100 }],
          recentIps: [],
          events: [],
        },
      },
    });
    renderApp("/analytics?user=u7");
    expect(await screen.findByRole("heading", { name: "Anna" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Users" })).toHaveAttribute("aria-current", "page");
    expect(within(screen.getByRole("navigation", { name: "Breadcrumbs" })).getByRole("link", { name: "All users" })).toHaveAttribute(
      "href",
      "/analytics?period=7d&view=users",
    );
    expect(screen.getByRole("heading", { name: "Commerce and marketing" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Technical data" })).toBeInTheDocument();
    expect(screen.queryByRole("table", { name: "By server" })).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open in Clients" })).toHaveAttribute("href", "/admin?tab=users&id=u7");
    expect(screen.getByText("Pixel")).toBeInTheDocument();
    const pill = screen.getByLabelText(`Loyal. ${segmentHint("loyal")}`);
    expect(pill).toHaveAttribute("title", segmentHint("loyal"));
  });
});
