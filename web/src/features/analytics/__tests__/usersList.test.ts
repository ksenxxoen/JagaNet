import { describe, expect, it } from "vitest";
import { analyticsUser, trafficSplit } from "@/test/app";
import { filterAnalyticsUsers, parseUsersSort, sortAnalyticsUsers, usersApiQuery, usersFiltersActive, usersSortValue } from "../usersList";

const anna = analyticsUser({
  id: "a",
  name: "Anna",
  email: "anna@example.test",
  plan: "pro",
  devices: 3,
  activeDevices: 2,
  servers: ["West 1"],
  traffic: trafficSplit({ down: 100, up: 50, torrentDown: 15, torrentUp: 0 }),
  lastSeenAt: "2026-11-08T10:00:00Z",
});
const ben = analyticsUser({
  id: "b",
  name: "Ben",
  email: "ben@example.test",
  plan: "free",
  devices: 1,
  activeDevices: 1,
  servers: ["East 1", "West 1"],
  traffic: trafficSplit({ down: 10, up: 5, torrentDown: 0, torrentUp: 0 }),
  lastSeenAt: "2026-11-01T10:00:00Z",
});
const cara = analyticsUser({
  id: "c",
  name: "tg1@telegram.invalid",
  email: "tg1@telegram.invalid",
  plan: "test",
  devices: 0,
  activeDevices: 0,
  servers: [],
  traffic: trafficSplit({ down: 0, up: 0, torrentDown: 0, torrentUp: 0 }),
  lastSeenAt: undefined,
  telegramUsername: "cara",
});

describe("analytics users sort and filter", () => {
  it("parses sort keys and falls back to traffic descending", () => {
    expect(parseUsersSort(undefined)).toEqual({ key: "traffic", desc: true, value: "-traffic" });
    expect(parseUsersSort("user")).toEqual({ key: "user", desc: false, value: "user" });
    expect(parseUsersSort("-seen")).toEqual({ key: "seen", desc: true, value: "-seen" });
    expect(parseUsersSort("nope").value).toBe("-traffic");
  });

  it("sorts every metric and puts empty values last in both directions", () => {
    const rows = [cara, anna, ben];
    expect(sortAnalyticsUsers(rows, "user").map((u) => u.id)).toEqual(["c", "a", "b"]);
    expect(sortAnalyticsUsers(rows, "-traffic").map((u) => u.id)).toEqual(["a", "b", "c"]);
    expect(sortAnalyticsUsers(rows, "traffic").map((u) => u.id)).toEqual(["c", "b", "a"]);
    expect(sortAnalyticsUsers(rows, "down").map((u) => u.id)).toEqual(["c", "b", "a"]);
    expect(sortAnalyticsUsers(rows, "-up").map((u) => u.id)).toEqual(["a", "b", "c"]);
    expect(sortAnalyticsUsers(rows, "-plan").map((u) => u.id)).toEqual(["a", "c", "b"]);
    expect(sortAnalyticsUsers(rows, "devices").map((u) => u.id)).toEqual(["c", "b", "a"]);
    expect(sortAnalyticsUsers(rows, "-allDevices").map((u) => u.id)).toEqual(["a", "b", "c"]);
    expect(sortAnalyticsUsers(rows, "servers").map((u) => u.id)).toEqual(["b", "a", "c"]);
    expect(sortAnalyticsUsers(rows, "-torrents").map((u) => u.id)).toEqual(["a", "b", "c"]);
    expect(sortAnalyticsUsers(rows, "seen").map((u) => u.id)).toEqual(["b", "a", "c"]);
    expect(sortAnalyticsUsers(rows, "-seen").map((u) => u.id)).toEqual(["a", "b", "c"]);
    expect(usersSortValue(cara, "torrents")).toBeNull();
    expect(usersSortValue(cara, "seen")).toBeNull();
    expect(usersSortValue(cara, "servers")).toBeNull();
    expect(usersSortValue(cara, "user")).toBe("@cara");
  });

  it("filters by search, plan, activity and server name", () => {
    const now = Date.parse("2026-11-08T10:01:00Z");
    const rows = [anna, ben, cara];
    expect(filterAnalyticsUsers(rows, { q: "CARA", plan: "", online: "", node: "" }, now).map((u) => u.id)).toEqual(["c"]);
    expect(filterAnalyticsUsers(rows, { q: "", plan: "pro", online: "", node: "" }, now).map((u) => u.id)).toEqual(["a"]);
    expect(filterAnalyticsUsers(rows, { q: "", plan: "", online: "online", node: "" }, now).map((u) => u.id)).toEqual(["a"]);
    expect(filterAnalyticsUsers(rows, { q: "", plan: "", online: "offline", node: "" }, now).map((u) => u.id)).toEqual(["b"]);
    expect(filterAnalyticsUsers(rows, { q: "", plan: "", online: "never", node: "" }, now).map((u) => u.id)).toEqual(["c"]);
    expect(filterAnalyticsUsers(rows, { q: "", plan: "", online: "", node: "East 1" }, now).map((u) => u.id)).toEqual(["b"]);
    expect(usersFiltersActive({ q: "", plan: "", online: "", node: "" })).toBe(false);
    expect(usersFiltersActive({ q: "a", plan: "", online: "", node: "" })).toBe(true);
  });

  it("builds the API query without empty filters", () => {
    expect(usersApiQuery("30d", { q: "  anna ", plan: "pro", online: "", node: "n1", sort: "user" })).toEqual({
      period: "30d",
      sort: "user",
      q: "anna",
      plan: "pro",
      node: "n1",
    });
    expect(usersApiQuery("7d", { q: "", plan: "", online: "", node: "", sort: "" })).toEqual({ period: "7d", sort: "-traffic" });
  });
});
