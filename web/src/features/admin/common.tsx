/**
 * What the admin tabs share: state and status
 * labels, the payment channels, platform names, "last seen", the log details as text, links to a
 * user's card, the node states, and the user list of the dashboard and the users tab.
 */
import { Link } from "@tanstack/react-router";
import type { Schema } from "@/api/typed";
import { DataTable, type Column } from "@/components/admin/DataTable";
import { Level } from "@/components/ui";
import { bytes, date, dateTime, localDay, money, t } from "@/i18n";
import { who } from "@/lib/funnel";

type Tone = "ok" | "warn" | "danger" | "neutral";
export type Badge = readonly [Tone, string];

/** lvl classes of the old site → Level tones. */
export const USER_STATES: Record<string, Badge> = {
  owner: ["ok", "Owner"],
  active: ["ok", "Active"],
  free: ["neutral", "Free"],
  free_ended: ["warn", "Free period over"],
  expired: ["warn", "Expired"],
};
export const DEVICE_KINDS: Record<string, string> = { device: "Boop app", key: "VPN key", vless: "VLESS key" };
export const SUB_KINDS: Record<string, string> = {
  order: "Purchase",
  admin: "Admin",
  gift: "Gift",
  test: "Test account",
  referral: "Invite reward",
  store: "Store",
  other: "Other",
};
export const SUB_STATUS: Record<string, Badge> = {
  active: ["ok", "Active"],
  upcoming: ["neutral", "Upcoming"],
  expired: ["neutral", "Expired"],
  cancelled: ["warn", "Cancelled"],
  refunded: ["warn", "Refunded"],
};
export const PAY_STATUS: Record<string, Badge> = {
  paid: ["ok", "Payment received"],
  pending: ["warn", "Awaiting payment"],
  cancelled: ["neutral", "Cancelled"],
};
export const ACTIONS: Record<string, string> = {
  extend: "Extended",
  grant: "Free period granted",
  plan: "Plan changed",
  block: "Blocked",
  unblock: "Unblocked",
  note: "Note changed",
  reissue: "Key reissued",
  delete_device: "Device removed",
  settings: "Settings changed",
  ip_limit: "IP cap changed",
  ip_reset: "IP reset",
  ip_reset_all: "All IPs reset",
};
export const MATCHES: Record<string, string> = {
  email: "E-mail",
  telegram: "Telegram",
  uuid: "Key UUID",
  token: "Key link",
  ip: "IP address",
  id: "Id",
  note: "Note",
};
export const NODE_STATES: Record<string, Badge> = {
  waiting: ["warn", "Waiting for install"],
  online: ["ok", "Online"],
  offline: ["danger", "No contact"],
  disabled: ["neutral", "Turned off"],
};

/** What the owner tells the apps about a node (issue #10); "ok" shows nothing in the list. */
export const NODE_STATUSES: Record<string, Badge> = {
  ok: ["ok", "Works normally"],
  degraded: ["warn", "Unstable"],
  blocked: ["danger", "Blocked in some networks"],
  maintenance: ["neutral", "Maintenance"],
};
export const INSTALL_STATES: Record<string, Badge> = {
  running: ["warn", "Installing"],
  done: ["ok", "Installed"],
  failed: ["danger", "Install failed"],
};

/** A state as text with its dot; an unknown key is shown as it is. */
export function StateBadge({ pair, fallback }: { pair: Badge | undefined; fallback?: string }) {
  if (!pair) return fallback ? <Level>{fallback}</Level> : null;
  return <Level tone={pair[0]}>{t(pair[1])}</Level>;
}

export const BLOCKED: Badge = ["danger", "Blocked"];

/** Where a payment was made: the website, Telegram or the app. */
export const payChannel = (k: string) =>
  ({ web: t("Website"), telegram: "Telegram", app: t("Boop app"), apple: "App Store", google: "Google Play", dev: t("Test payments") })[
    k
  ] ?? k;

export { platformName } from "@/lib/platforms";

/** When a device was last seen: "online" in the last 3 minutes, else the time, or "never". */
export function seen(at: string | null | undefined, now = Date.now()) {
  if (!at) return <span className="text-muted">{t("never")}</span>;
  if (now - Date.parse(at) < 3 * 60_000) return <Level tone="ok">{t("online")}</Level>;
  return dateTime(at);
}

/** ctlUntil(): the day, or "no end". */
export function Until({ at }: { at: string | null | undefined }) {
  return at ? <>{date(localDay(at))}</> : <span className="text-muted">{t("no end")}</span>;
}

/** ctlDetails(): the log's details as short text, "days 30, until 2026-11-30 10:00". */
export function detailsText(d: Record<string, unknown> | null | undefined): string {
  return Object.entries(d ?? {})
    .map(([k, v]) => {
      const s =
        typeof v === "string" && /^\d{4}-\d\d-\d\dT/.test(v)
          ? v.slice(0, 16).replace("T", " ")
          : typeof v === "object" && v !== null
            ? JSON.stringify(v)
            : String(v);
      return `${k} ${s}`;
    })
    .join(", ");
}

/** A link to a user's card on the users tab. */
export function UserLink({ id, children }: { id: string; children: React.ReactNode }) {
  return (
    <Link to="/admin" search={{ tab: "users", id }} className="text-link underline-offset-2 hover:underline">
      {children}
    </Link>
  );
}

/** ctlUserRows(): e-mail or Telegram, state, plan, until, devices, seen in 24 hours, addresses in 24 hours. */
export function UserTable({
  users,
  empty,
  inUrl,
  label,
  total,
  pageSize,
  ipsNow,
  full,
  preset,
  serverSort,
  defaultSort,
}: {
  users: Schema<"CtlUserRow">[];
  empty: string;
  inUrl?: boolean;
  label?: string;
  /** When set, `users` is already one server page and the pager uses this count. */
  total?: number;
  pageSize?: number;
  /** Shows each row's unique client addresses online now. */
  ipsNow?: boolean;
  /** Extra payment, traffic and activity columns of the users tab. */
  full?: boolean;
  /** Compact column set of the users tab. */
  preset?: "main" | "payments" | "activity";
  /** The server already sorted this page. */
  serverSort?: boolean;
  defaultSort?: string;
}) {
  const nowColumn: Column<Schema<"CtlUserRow">> = {
    key: "ipsNow",
    header: t("IPs now"),
    title: t("Different IP addresses online now"),
    sort: (u) => u.ipsNow,
    cell: (u) => u.ipsNow,
  };
  const userCol: Column<Schema<"CtlUserRow">> = {
    key: serverSort ? "email" : "user",
    header: t("User"),
    sort: (u) => who(u.email).toLowerCase(),
    cell: (u) => (
      <>
        <UserLink id={u.id}>
          <b>{who(u.email)}</b>
        </UserLink>
        {u.telegramUsername ? (
          <div className="text-muted">@{u.telegramUsername}</div>
        ) : u.telegramId ? (
          <div className="text-muted">Telegram {u.telegramId}</div>
        ) : null}
      </>
    ),
  };
  const stateCol: Column<Schema<"CtlUserRow">> = {
    key: "state",
    header: t("Status"),
    sort: (u) => (u.blocked ? "blocked" : u.state),
    cell: (u) => (
      <>
        <StateBadge pair={u.blocked ? BLOCKED : USER_STATES[u.state]} fallback={u.state} />
        {u.matched ? <div className="text-[13px] text-muted">{t(MATCHES[u.matched] ?? u.matched)}</div> : null}
      </>
    ),
  };
  const devicesCol: Column<Schema<"CtlUserRow">> = {
    key: "devices",
    header: t("Devices"),
    sort: (u) => u.devices,
    cell: (u) => (
      <span className="inline-flex flex-wrap items-center gap-2">
        {u.devices}
        {u.online ? <Level tone="ok">{t("online")}</Level> : null}
      </span>
    ),
  };
  if (preset) {
    const presetColumns: Record<NonNullable<typeof preset>, Column<Schema<"CtlUserRow">>[]> = {
      main: [
        userCol,
        stateCol,
        {
          key: "createdAt",
          header: t("Registration date"),
          sort: (u) => u.createdAt,
          className: "whitespace-nowrap",
          cell: (u) => date(u.createdAt),
        },
        {
          key: serverSort ? "accessUntil" : "until",
          header: t("Access until"),
          sort: (u) => (u.state === "owner" ? null : u.accessUntil),
          className: "whitespace-nowrap",
          cell: (u) => (
            <>
              {u.state === "owner" ? "" : <Until at={u.accessUntil} />}
              {u.tariffName ? <div className="text-[13px] text-muted">{u.tariffName}</div> : null}
            </>
          ),
        },
        {
          key: "lastPaidAt",
          header: t("Last payment"),
          className: "whitespace-nowrap",
          sort: (u) => u.lastPaidAt,
          cell: (u) => (
            <>
              {u.lastPaidAt ? date(u.lastPaidAt) : <span className="text-muted">{t("never")}</span>}
              {u.totalPaid ? <div className="text-[13px] text-muted">{money(u.totalPaid, "RUB")}</div> : null}
            </>
          ),
        },
        devicesCol,
      ],
      payments: [
        userCol,
        stateCol,
        { key: serverSort ? "tariffName" : "plan", header: t("Plan"), sort: (u) => u.tariffName, cell: (u) => u.tariffName ?? "" },
        {
          key: "lastPaidAt",
          header: t("Last payment"),
          className: "whitespace-nowrap",
          sort: (u) => u.lastPaidAt,
          cell: (u) => (u.lastPaidAt ? date(u.lastPaidAt) : <span className="text-muted">{t("never")}</span>),
        },
        {
          key: "totalPaid",
          header: t("Paid total"),
          className: "whitespace-nowrap",
          sort: (u) => u.totalPaid ?? 0,
          cell: (u) => (u.totalPaid ? money(u.totalPaid, "RUB") : <span className="text-muted">0</span>),
        },
        {
          key: "paidUntil",
          header: t("Paid until"),
          className: "whitespace-nowrap",
          sort: (u) => u.paidUntil,
          cell: (u) =>
            u.state === "owner" ? "" : u.paidUntil ? <Until at={u.paidUntil} /> : <span className="text-muted">{t("nothing paid")}</span>,
        },
      ],
      activity: [
        userCol,
        stateCol,
        devicesCol,
        {
          key: serverSort ? "devicesActive24h" : "active24h",
          header: t("Seen 24 h"),
          title: t("Devices and keys seen in 24 hours"),
          sort: (u) => u.devicesActive24h,
          cell: (u) => u.devicesActive24h,
        },
        {
          key: serverSort ? "ips24h" : "ips",
          header: t("IP in 24 h"),
          title: t("Different IP addresses in 24 hours"),
          sort: (u) => u.ips24h,
          cell: (u) => (u.sharing ? <Level tone="danger">{u.ips24h}</Level> : u.ips24h),
        },
        {
          key: "traffic30d",
          header: t("Traffic 30 d"),
          title: t("Traffic in 30 days"),
          className: "whitespace-nowrap",
          sort: (u) => u.traffic30d ?? 0,
          cell: (u) => bytes(u.traffic30d ?? 0),
        },
        {
          key: "lastSeenAt",
          header: t("Last activity"),
          className: "whitespace-nowrap",
          sort: (u) => u.lastSeenAt,
          cell: (u) => (u.lastSeenAt ? date(u.lastSeenAt) : seen(u.lastSeenAt)),
        },
      ],
    };
    return (
      <DataTable
        columns={presetColumns[preset]}
        rows={users}
        rowKey={(u) => u.id}
        empty={empty}
        inUrl={inUrl}
        label={label}
        total={total}
        pageSize={pageSize}
        serverSort={serverSort}
        defaultSort={defaultSort}
      />
    );
  }
  const columns: Column<Schema<"CtlUserRow">>[] = [
    userCol,
    stateCol,
    {
      key: serverSort ? "tariffName" : "plan",
      header: t("Plan"),
      optional: true,
      sort: (u) => u.tariffName,
      cell: (u) => u.tariffName ?? "",
    },
    ...(full
      ? [
          {
            key: "createdAt",
            header: t("Registration date"),
            sort: (u: Schema<"CtlUserRow">) => u.createdAt,
            className: "whitespace-nowrap",
            cell: (u: Schema<"CtlUserRow">) => date(u.createdAt),
          } satisfies Column<Schema<"CtlUserRow">>,
        ]
      : []),
    {
      key: serverSort ? "accessUntil" : "until",
      header: t("Access until"),
      sort: (u) => (u.state === "owner" ? null : u.accessUntil),
      className: "whitespace-nowrap",
      cell: (u) => (u.state === "owner" ? "" : <Until at={u.accessUntil} />),
    },
    ...(full
      ? [
          {
            key: "paidUntil",
            header: t("Paid until"),
            wide: true,
            className: "whitespace-nowrap",
            sort: (u: Schema<"CtlUserRow">) => u.paidUntil,
            cell: (u: Schema<"CtlUserRow">) =>
              u.state === "owner" ? "" : u.paidUntil ? <Until at={u.paidUntil} /> : <span className="text-muted">{t("nothing paid")}</span>,
          } satisfies Column<Schema<"CtlUserRow">>,
          {
            key: "lastPaidAt",
            header: t("Last payment"),
            wide: true,
            className: "whitespace-nowrap",
            sort: (u: Schema<"CtlUserRow">) => u.lastPaidAt,
            cell: (u: Schema<"CtlUserRow">) => (u.lastPaidAt ? date(u.lastPaidAt) : <span className="text-muted">{t("never")}</span>),
          } satisfies Column<Schema<"CtlUserRow">>,
          {
            key: "totalPaid",
            header: t("Paid total"),
            wide: true,
            className: "whitespace-nowrap",
            sort: (u: Schema<"CtlUserRow">) => u.totalPaid ?? 0,
            cell: (u: Schema<"CtlUserRow">) => (u.totalPaid ? money(u.totalPaid, "RUB") : <span className="text-muted">0</span>),
          } satisfies Column<Schema<"CtlUserRow">>,
        ]
      : []),
    {
      key: "devices",
      header: t("Devices"),
      optional: true,
      sort: (u) => u.devices,
      cell: (u) => (
        <span className="inline-flex flex-wrap items-center gap-2">
          {u.devices}
          {u.online ? <Level tone="ok">{t("online")}</Level> : null}
        </span>
      ),
    },
    {
      key: serverSort ? "devicesActive24h" : "active24h",
      header: t("Seen 24 h"),
      title: t("Devices and keys seen in 24 hours"),
      optional: true,
      sort: (u) => u.devicesActive24h,
      cell: (u) => u.devicesActive24h,
    },
    ...(ipsNow ? [nowColumn] : []),
    {
      key: serverSort ? "ips24h" : "ips",
      header: t("IP in 24 h"),
      title: t("Different IP addresses in 24 hours"),
      sort: (u) => u.ips24h,
      cell: (u) => (u.sharing ? <Level tone="danger">{u.ips24h}</Level> : u.ips24h),
    },
    ...(full
      ? [
          {
            key: "traffic30d",
            header: t("Traffic 30 d"),
            title: t("Traffic in 30 days"),
            wide: true,
            className: "whitespace-nowrap",
            sort: (u: Schema<"CtlUserRow">) => u.traffic30d ?? 0,
            cell: (u: Schema<"CtlUserRow">) => bytes(u.traffic30d ?? 0),
          } satisfies Column<Schema<"CtlUserRow">>,
          {
            key: "lastSeenAt",
            header: t("Last activity"),
            wide: true,
            className: "whitespace-nowrap",
            sort: (u: Schema<"CtlUserRow">) => u.lastSeenAt,
            cell: (u: Schema<"CtlUserRow">) => (u.lastSeenAt ? date(u.lastSeenAt) : seen(u.lastSeenAt)),
          } satisfies Column<Schema<"CtlUserRow">>,
        ]
      : []),
  ];
  return (
    <DataTable
      columns={columns}
      rows={users}
      rowKey={(u) => u.id}
      empty={empty}
      inUrl={inUrl}
      label={label}
      total={total}
      pageSize={pageSize}
      serverSort={serverSort}
      defaultSort={defaultSort}
    />
  );
}
