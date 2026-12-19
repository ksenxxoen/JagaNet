/** The admin panel's queries (keys in api/keys.ts, so actions invalidate exactly these). */
import { queryOptions } from "@tanstack/react-query";
import { keys } from "@/api/keys";
import { get } from "@/api/typed";

export const dashboardQuery = queryOptions({ queryKey: keys.admin.dashboard(), queryFn: () => get("/admin/control/dashboard") });

const USER_SORTS = [
  "createdAt",
  "email",
  "lastPaidAt",
  "totalPaid",
  "accessUntil",
  "paidUntil",
  "state",
  "tariffName",
  "devices",
  "devicesActive24h",
  "ips24h",
  "traffic30d",
  "lastSeenAt",
] as const;
type UserSort = (typeof USER_SORTS)[number];

export interface UsersFilter {
  q?: string;
  page?: number;
  sort?: string;
  registered?: string;
  state?: string;
  expiring?: string;
  segment?: string;
}

const asSort = (key: string | undefined): UserSort | undefined =>
  key && (USER_SORTS as readonly string[]).includes(key) ? (key as UserSort) : undefined;

export const usersQuery = (f: UsersFilter | string, page = 1) => {
  const filter: UsersFilter = typeof f === "string" ? { q: f, page } : f;
  const sort = filter.sort && filter.sort !== "-createdAt" ? filter.sort : undefined;
  const desc = sort?.startsWith("-") ?? false;
  const key = asSort(sort ? (desc ? sort.slice(1) : sort) : undefined);
  const registered = (["today", "yesterday", "7d"] as const).find((v) => v === filter.registered);
  const state = (["active", "free", "expired", "blocked"] as const).find((v) => v === filter.state);
  const expiring = (["1", "3", "7", "1d", "3d", "7d"] as const).find((v) => v === filter.expiring);
  const segment = (["never_connected", "pending_order"] as const).find((v) => v === filter.segment);
  const query = {
    ...(filter.q ? { q: filter.q } : {}),
    ...((filter.page ?? 1) > 1 ? { page: filter.page } : {}),
    ...(key ? { sort: key, dir: (desc ? "desc" : "asc") as "asc" | "desc" } : {}),
    ...(registered ? { registered } : {}),
    ...(state ? { state } : {}),
    ...(expiring ? { expiring } : {}),
    ...(segment ? { segment } : {}),
  };
  return queryOptions({
    queryKey: keys.admin.users(
      filter.q ?? "",
      filter.page ?? 1,
      filter.sort ?? "-createdAt",
      filter.registered ?? "all",
      filter.state ?? "all",
      filter.expiring ?? "all",
      filter.segment ?? "all",
    ),
    queryFn: () => get("/admin/users", { query }),
  });
};

export const userQuery = (id: string) =>
  queryOptions({ queryKey: keys.admin.user(id), queryFn: () => get("/admin/users/{id}", { params: { id } }) });

export interface PaymentFilter {
  from?: string;
  to?: string;
  status?: "paid" | "pending" | "cancelled";
  q?: string;
}

export const paymentsQuery = (f: PaymentFilter) =>
  queryOptions({
    queryKey: keys.admin.payments(f as Record<string, string>),
    queryFn: () => get("/admin/payments", { query: f }),
  });

export const financeQuery = (period: "7d" | "30d" | "90d" | "all") =>
  queryOptions({ queryKey: keys.admin.finance(period), queryFn: () => get("/admin/finance", { query: { period } }) });

export const auditQuery = (user: string) =>
  queryOptions({ queryKey: keys.admin.audit(user), queryFn: () => get("/admin/control/audit", { query: user ? { user } : {} }) });

export const settingsQuery = queryOptions({ queryKey: keys.admin.settings(), queryFn: () => get("/admin/settings") });

export const tariffsQuery = queryOptions({ queryKey: keys.admin.tariffs(), queryFn: () => get("/admin/tariffs") });

export const nodesQuery = queryOptions({ queryKey: keys.admin.nodes(), queryFn: () => get("/admin/nodes") });

export const testersQuery = queryOptions({ queryKey: keys.admin.testers(), queryFn: () => get("/admin/test-accounts") });

export const failuresQuery = (server: string, user: string) =>
  queryOptions({
    queryKey: keys.admin.failures(server, user),
    queryFn: () => get("/admin/connection-failures", { query: { ...(server ? { server } : {}), ...(user ? { user } : {}) } }),
  });

export const reportsQuery = (user: string) =>
  queryOptions({ queryKey: keys.admin.reports(user), queryFn: () => get("/admin/diagnostics", { query: user ? { user } : {} }) });

export const reportQuery = (id: string) =>
  queryOptions({ queryKey: keys.admin.report(id), queryFn: () => get("/admin/diagnostics/{id}", { params: { id } }) });
