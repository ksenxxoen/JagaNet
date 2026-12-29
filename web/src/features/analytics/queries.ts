/** The analytics' requests by view (keys in api/keys.ts). */
import { queryOptions } from "@tanstack/react-query";
import { keys } from "@/api/keys";
import { get } from "@/api/typed";
import type { AnalyticsPeriod, UserMode } from "./model";

export type UsersAnalyticsFilter = {
  period: AnalyticsPeriod;
  q: string;
  mode: UserMode;
  sort: string;
  page: number;
  segment?: string;
  subStatus?: string;
  payment?: string;
  source?: string;
  activity?: string;
  client?: string;
  protocol?: string;
  ipLimit?: string;
  torrent?: string;
  online?: "online" | "offline" | "never";
};

export const overviewQuery = (period: AnalyticsPeriod) =>
  queryOptions({ queryKey: keys.analytics.overview(period), queryFn: () => get("/admin/analytics", { query: { period } }) });

export const serverQuery = (id: string, period: AnalyticsPeriod) =>
  queryOptions({
    queryKey: keys.analytics.server(id, period),
    queryFn: () => get("/admin/analytics/servers/{id}", { params: { id }, query: { period } }),
  });

export const usersQuery = (period: AnalyticsPeriod, q: string) =>
  queryOptions({
    queryKey: keys.analytics.users(period, q),
    queryFn: () => get("/admin/analytics/users", { query: { period, ...(q ? { q } : {}) } }),
  });

export const usersChartQuery = (f: UsersAnalyticsFilter) =>
  queryOptions({
    queryKey: keys.analytics.usersChart(f),
    queryFn: () =>
      get("/admin/analytics/users/chart", {
        query: {
          period: f.period,
          mode: f.mode,
          ...(f.q ? { q: f.q } : {}),
          ...(f.segment ? { segment: f.segment } : {}),
          ...(f.subStatus ? { subStatus: f.subStatus } : {}),
          ...(f.payment ? { payment: f.payment } : {}),
          ...(f.source ? { source: f.source } : {}),
          ...(f.activity ? { activity: f.activity } : {}),
          ...(f.client ? { client: f.client } : {}),
          ...(f.protocol ? { protocol: f.protocol } : {}),
          ...(f.ipLimit ? { ipLimit: f.ipLimit } : {}),
          ...(f.torrent ? { torrent: f.torrent } : {}),
          ...(f.online ? { online: f.online } : {}),
        },
      }),
  });

export const usersAnalyticsQuery = (f: UsersAnalyticsFilter) =>
  queryOptions({
    queryKey: keys.analytics.usersList(f),
    queryFn: () =>
      get("/admin/analytics/users", {
        query: {
          period: f.period,
          mode: f.mode,
          sort: f.sort,
          page: f.page,
          pageSize: 10,
          ...(f.q ? { q: f.q } : {}),
          ...(f.segment ? { segment: f.segment } : {}),
          ...(f.subStatus ? { subStatus: f.subStatus } : {}),
          ...(f.payment ? { payment: f.payment } : {}),
          ...(f.source ? { source: f.source } : {}),
          ...(f.activity ? { activity: f.activity } : {}),
          ...(f.client ? { client: f.client } : {}),
          ...(f.protocol ? { protocol: f.protocol } : {}),
          ...(f.ipLimit ? { ipLimit: f.ipLimit } : {}),
          ...(f.torrent ? { torrent: f.torrent } : {}),
          ...(f.online ? { online: f.online } : {}),
        },
      }),
  });

export const userQuery = (id: string, period: AnalyticsPeriod) =>
  queryOptions({
    queryKey: keys.analytics.user(id, period),
    queryFn: () => get("/admin/analytics/users/{id}", { params: { id }, query: { period } }),
  });

/** The nodes a device can move to (the same query and key as the admin panel's nodes tab). */
export const nodesQuery = queryOptions({ queryKey: keys.admin.nodes(), queryFn: () => get("/admin/nodes") });
