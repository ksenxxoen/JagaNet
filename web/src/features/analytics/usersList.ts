/** Sort keys, filters and helpers of the Analytics Users list. The server applies the same rules. */
import type { Schema } from "@/api/typed";
import { sortRows } from "@/components/admin/DataTable";
import { isOnline, torrentShare, userName } from "./model";

export const USERS_SORT_KEYS = [
  "user",
  "email",
  "plan",
  "devices",
  "allDevices",
  "servers",
  "traffic",
  "down",
  "up",
  "torrents",
  "seen",
] as const;
export type UsersSortKey = (typeof USERS_SORT_KEYS)[number];

export const USERS_PLANS = ["pro", "test", "free"] as const;
export type UsersPlan = (typeof USERS_PLANS)[number];

export const USERS_ONLINE = ["online", "offline", "never"] as const;
export type UsersOnline = (typeof USERS_ONLINE)[number];

export const USERS_DEFAULT_SORT = "-traffic";

export interface UsersListQuery {
  q: string;
  plan: string;
  online: string;
  node: string;
  sort: string;
}

type User = Schema<"AnalyticsUser">;

const planRank = (plan: string) => (plan === "pro" ? 2 : plan === "test" ? 1 : 0);

const serversKey = (u: User) =>
  u.servers
    .map((s) => s.trim())
    .filter(Boolean)
    .sort((a, b) => a.localeCompare(b))
    .join(", ") || null;

/** The value a sort key reads; empty values are null so they go last. */
export function usersSortValue(u: User, key: string): string | number | null {
  switch (key) {
    case "user":
      return userName(u);
    case "email":
      return u.email || null;
    case "plan":
      return planRank(u.plan);
    case "devices":
      return u.activeDevices;
    case "allDevices":
      return u.devices;
    case "servers":
      return serversKey(u);
    case "traffic":
      return u.traffic.down + u.traffic.up;
    case "down":
      return u.traffic.down;
    case "up":
      return u.traffic.up;
    case "torrents":
      return torrentShare(u.traffic);
    case "seen":
      return u.lastSeenAt ?? null;
    default:
      return null;
  }
}

/** "traffic" or "-traffic"; unknown keys fall back to the default. */
export function parseUsersSort(sort: string | undefined): { key: UsersSortKey; desc: boolean; value: string } {
  const raw = sort?.trim() || USERS_DEFAULT_SORT;
  const desc = raw.startsWith("-");
  const key = (desc ? raw.slice(1) : raw) as UsersSortKey;
  if (!(USERS_SORT_KEYS as readonly string[]).includes(key)) return parseUsersSort(USERS_DEFAULT_SORT);
  return { key, desc, value: desc ? `-${key}` : key };
}

export function sortAnalyticsUsers(users: readonly User[], sort: string): User[] {
  const { key, desc } = parseUsersSort(sort);
  return sortRows(users, (u) => usersSortValue(u, key), desc);
}

const includes = (hay: string | null | undefined, q: string) => (hay ?? "").toLowerCase().includes(q);

/** Client-side copy of the server filters, for tests and as a last check of a mocked list. */
export function filterAnalyticsUsers(
  users: readonly User[],
  f: Pick<UsersListQuery, "q" | "plan" | "online" | "node">,
  now = Date.now(),
): User[] {
  const q = f.q.trim().toLowerCase();
  return users.filter((u) => {
    if (q) {
      const hit =
        includes(u.email, q) ||
        includes(u.name, q) ||
        includes(u.telegramUsername, q) ||
        includes(u.telegramFirstName, q) ||
        includes(u.telegramLastName, q) ||
        includes(userName(u), q);
      if (!hit) return false;
    }
    if (f.plan && u.plan !== f.plan) return false;
    if (f.online === "online" && !(u.lastSeenAt && isOnline(u.lastSeenAt, now))) return false;
    if (f.online === "offline" && !(u.lastSeenAt && !isOnline(u.lastSeenAt, now))) return false;
    if (f.online === "never" && u.lastSeenAt) return false;
    if (f.node && !u.servers.includes(f.node) && !u.servers.some((s) => s === f.node)) return false;
    return true;
  });
}

export function usersFiltersActive(f: Pick<UsersListQuery, "q" | "plan" | "online" | "node">): boolean {
  return Boolean(f.q.trim() || f.plan || f.online || f.node);
}

/** Query object for GET /admin/analytics/users; empty filters are omitted. */
export function usersApiQuery(period: string, f: UsersListQuery): Record<string, string> {
  const sort = parseUsersSort(f.sort).value;
  return {
    period,
    sort,
    ...(f.q.trim() ? { q: f.q.trim() } : {}),
    ...(f.plan ? { plan: f.plan } : {}),
    ...(f.online ? { online: f.online } : {}),
    ...(f.node ? { node: f.node } : {}),
  };
}
