/**
 * The users tab: a search by e-mail, Telegram, key UUID, key link or IP
 * in ?q= (the newest users without it), pages in ?page=, sort in ?sort=,
 * registration and state filters, and a user's card on ?id=.
 */
import { useQuery } from "@tanstack/react-query";
import { useNavigate, useSearch } from "@tanstack/react-router";
import { Toolbar } from "@/components/layout";
import { SearchBox } from "@/components/SearchBox";
import { Chips, ErrorState, KpiGrid, Spinner } from "@/components/ui";
import { useI18n } from "@/i18n";
import { UserTable } from "../common";
import { usersQuery } from "../queries";
import { UserCard } from "./UserCard";

const REGISTERED = ["all", "today", "yesterday", "7d"] as const;
const STATES = ["all", "active", "free", "expired", "blocked"] as const;
const EXPIRING = ["all", "3", "7"] as const;

type Registered = (typeof REGISTERED)[number];
type StateFilter = (typeof STATES)[number];
type Expiring = (typeof EXPIRING)[number];

export default function Users() {
  const { id } = useSearch({ strict: false }) as { id?: string };
  return id ? <UserCard id={id} /> : <UserList />;
}

function pick<T extends string>(value: unknown, allowed: readonly T[], fallback: T): T {
  return typeof value === "string" && (allowed as readonly string[]).includes(value) ? (value as T) : fallback;
}

function UserList() {
  const { t } = useI18n();
  const navigate = useNavigate();
  const search = useSearch({ strict: false }) as Record<string, unknown>;
  const q = typeof search.q === "string" ? search.q : "";
  const page = Math.max(1, Number.parseInt(String(search.page ?? "1"), 10) || 1);
  const sort = typeof search.sort === "string" && search.sort ? search.sort : "-createdAt";
  const registered = pick(search.registered, REGISTERED, "all");
  const state = pick(search.state, STATES, "all");
  const expiring = pick(search.expiring, EXPIRING, "all");
  const r = useQuery({
    ...usersQuery({ q, page, sort, registered, state, expiring }),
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
        for (const [k, v] of Object.entries(next)) if (!v || v === "all") out[k] = undefined;
        return out;
      }) as never,
      replace: true,
    });
  const counts = r.data;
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
      </Toolbar>
      <div className="mb-3 flex flex-col gap-2">
        <Chips
          label={t("Registration date")}
          value={registered}
          onChange={(v: Registered) => setFilter({ registered: v })}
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
          onChange={(v: StateFilter) => setFilter({ state: v })}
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
            { key: "3", label: t("Expires in 3 days") },
            { key: "7", label: t("Expires in 7 days") },
          ]}
        />
      </div>
      {q || registered !== "all" || state !== "all" || expiring !== "all" ? null : (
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
          full
          label={t("Users")}
        />
      )}
    </>
  );
}
