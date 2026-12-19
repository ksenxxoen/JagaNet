/**
 * The users tab: a search by e-mail, Telegram, key UUID, key link or IP
 * in ?q= (the newest users without it), pages in ?page=, sort in ?sort=,
 * registration and state filters, a column preset in ?cols=, and a user's card on ?id=.
 */
import { useQuery } from "@tanstack/react-query";
import { useNavigate, useSearch } from "@tanstack/react-router";
import { Toolbar } from "@/components/layout";
import { SearchBox } from "@/components/SearchBox";
import { Button, Chips, ErrorState, KpiGrid, Select, Spinner } from "@/components/ui";
import { useI18n } from "@/i18n";
import { UserTable } from "../common";
import { usersQuery } from "../queries";
import { UserCard } from "./UserCard";

const REGISTERED = ["all", "today", "yesterday", "7d"] as const;
const STATES = ["all", "active", "free", "expired", "blocked"] as const;
const EXPIRING = ["all", "1d", "3d", "7d"] as const;
const SEGMENTS = ["all", "never_connected", "pending_order"] as const;
const PRESETS = ["main", "payments", "activity"] as const;
const SORTS = [
  { key: "-createdAt", label: "Registration date" },
  { key: "-lastPaidAt", label: "Last payment" },
  { key: "-totalPaid", label: "Paid total" },
  { key: "-accessUntil", label: "Access until" },
  { key: "-traffic30d", label: "Traffic 30 d" },
  { key: "-lastSeenAt", label: "Last activity" },
] as const;

type Registered = (typeof REGISTERED)[number];
type StateFilter = (typeof STATES)[number];
type Expiring = (typeof EXPIRING)[number];
type Preset = (typeof PRESETS)[number];

export default function Users() {
  const { id } = useSearch({ strict: false }) as { id?: string };
  return id ? <UserCard id={id} /> : <UserList />;
}

function pick<T extends string>(value: unknown, allowed: readonly T[], fallback: T): T {
  return typeof value === "string" && (allowed as readonly string[]).includes(value) ? (value as T) : fallback;
}

function expiringOf(value: unknown): Expiring {
  if (value === "1" || value === "1d") return "1d";
  if (value === "3" || value === "3d") return "3d";
  if (value === "7" || value === "7d") return "7d";
  return pick(value, EXPIRING, "all");
}

function UserList() {
  const { t } = useI18n();
  const navigate = useNavigate();
  const search = useSearch({ strict: false }) as Record<string, unknown>;
  const q = typeof search.q === "string" ? search.q : "";
  const page = Math.max(1, Number.parseInt(String(search.page ?? "1"), 10) || 1);
  const sort = typeof search.sort === "string" && search.sort ? search.sort : "-createdAt";
  const registered = pick(search.reg ?? search.registered, REGISTERED, "all");
  const state = pick(search.status ?? search.state, STATES, "all");
  const expiring = expiringOf(search.expiring);
  const segment = pick(search.segment, SEGMENTS, "all");
  const preset = pick(search.cols, PRESETS, "main");
  const r = useQuery({
    ...usersQuery({ q, page, sort, registered, state, expiring, segment }),
    placeholderData: (prev) => prev,
  });
  const placeholder = r.data?.telegramUsernames
    ? t("E-mail, Telegram id or @name, key UUID, key link, IP")
    : t("E-mail, Telegram id, key UUID, key link, IP");
  const setFilter = (next: Record<string, string | undefined>) =>
    void navigate({
      to: ".",
      search: ((prev: Record<string, unknown>) => {
        const out: Record<string, unknown> = { ...prev, ...next, page: undefined };
        for (const [k, v] of Object.entries(next)) if (!v || v === "all" || (k === "cols" && v === "main")) out[k] = undefined;
        if (next.reg !== undefined) out.registered = undefined;
        if (next.status !== undefined) out.state = undefined;
        return out;
      }) as never,
      replace: true,
    });
  const counts = r.data;
  const filtered = q || registered !== "all" || state !== "all" || expiring !== "all" || segment !== "all";
  const sortValue = SORTS.some((s) => s.key === sort || s.key.slice(1) === sort)
    ? sort.startsWith("-") || !sort
      ? sort
      : `-${sort}`
    : "-createdAt";
  return (
    <>
      <KpiGrid
        items={[
          { label: t("Today"), value: counts?.registeredToday ?? "…" },
          { label: t("Yesterday"), value: counts?.registeredYesterday ?? "…" },
          { label: t("7 days"), value: counts?.registered7d ?? "…" },
          { label: t("30 days"), value: counts?.registered30d ?? "…" },
        ]}
      />
      <Toolbar>
        <SearchBox label={t("Find")} placeholder={placeholder} className="sm:max-w-md" />
        <label className="flex min-w-[180px] items-center gap-2 text-sm text-muted">
          {t("Sort")}
          <Select
            aria-label={t("Sort")}
            value={sortValue}
            onChange={(e) => setFilter({ sort: e.target.value === "-createdAt" ? undefined : e.target.value })}
          >
            {SORTS.map((s) => (
              <option key={s.key} value={s.key}>
                {t(s.label)}
              </option>
            ))}
          </Select>
        </label>
      </Toolbar>
      <div className="mb-3 flex flex-col gap-2">
        <Chips
          label={t("Columns")}
          value={preset}
          onChange={(v: Preset) => setFilter({ cols: v })}
          items={[
            { key: "main", label: t("Main") },
            { key: "payments", label: t("Charges") },
            { key: "activity", label: t("Activity") },
          ]}
        />
        <Chips
          label={t("Registration date")}
          value={registered}
          onChange={(v: Registered) => setFilter({ reg: v })}
          items={[
            { key: "all", label: t("All") },
            { key: "today", label: `${t("Today")}${counts ? ` (${counts.registeredToday})` : ""}` },
            { key: "yesterday", label: `${t("Yesterday")}${counts ? ` (${counts.registeredYesterday})` : ""}` },
            { key: "7d", label: `${t("7 days")}${counts ? ` (${counts.registered7d})` : ""}` },
          ]}
        />
        <Chips
          label={t("Status")}
          value={state}
          onChange={(v: StateFilter) => setFilter({ status: v })}
          items={[
            { key: "all", label: t("All") },
            { key: "active", label: t("Active") },
            { key: "free", label: t("Free") },
            { key: "expired", label: t("Expired") },
            { key: "blocked", label: t("Blocked") },
          ]}
        />
        <Chips
          label={t("Expiring")}
          value={expiring}
          onChange={(v: Expiring) => setFilter({ expiring: v })}
          items={[
            { key: "all", label: t("All") },
            { key: "1d", label: t("Expires in 1 day") },
            { key: "3d", label: t("Expires in 3 days") },
            { key: "7d", label: t("Expires in 7 days") },
          ]}
        />
      </div>
      {filtered ? (
        <div className="mb-3 flex flex-wrap items-center gap-2">
          <span className="text-sm text-muted">{t("Filtered list")}</span>
          {segment === "never_connected" ? <span className="text-sm">{t("Never connected")}</span> : null}
          {segment === "pending_order" ? <span className="text-sm">{t("Unpaid orders")}</span> : null}
          <Button
            size="sm"
            variant="secondary"
            onClick={() =>
              setFilter({
                q: undefined,
                reg: undefined,
                registered: undefined,
                status: undefined,
                state: undefined,
                expiring: undefined,
                segment: undefined,
              })
            }
          >
            {t("Reset filters")}
          </Button>
        </div>
      ) : (
        <p className="mb-3 mt-0 text-muted">{t("Newest users")}</p>
      )}
      {r.isError ? (
        <ErrorState error={r.error} onRetry={() => void r.refetch()} />
      ) : !r.data ? (
        <Spinner />
      ) : (
        <UserTable
          users={r.data.users}
          total={r.data.total}
          pageSize={r.data.pageSize}
          empty={t("Nobody found")}
          inUrl
          serverSort
          defaultSort="-createdAt"
          preset={preset}
          label={t("Users")}
        />
      )}
    </>
  );
}
