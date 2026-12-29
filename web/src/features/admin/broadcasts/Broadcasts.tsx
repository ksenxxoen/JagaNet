/**
 * Owner tab: broadcast history, one broadcast's recipient results, and a composer
 * that sends through the same durable queue as the Telegram /broadcast command.
 */
import { useQuery } from "@tanstack/react-query";
import { Link, useNavigate, useSearch } from "@tanstack/react-router";
import { useEffect, useMemo, useRef, useState } from "react";
import { keys } from "@/api/keys";
import { post } from "@/api/typed";
import { DataTable } from "@/components/admin/DataTable";
import { Button, Card, Input, Select } from "@/components/ui";
import { useApiMutation } from "@/hooks/useApiMutation";
import { useConfirm } from "@/hooks/useConfirm";
import { dateTime, useI18n } from "@/i18n";
import { who } from "@/lib/funnel";
import { UserLink } from "../common";
import { broadcastQuery, broadcastsQuery, usersQuery } from "../queries";
import { renderTelegramHtml, toTelegramHtml, visibleLength } from "./html";

const AUDIENCES = [
  { id: "all", label: "All bot users" },
  { id: "paid", label: "Users with an active subscription" },
  { id: "unpaid", label: "Users without an active subscription" },
  { id: "trial_only", label: "Trial only" },
  { id: "past_buyers", label: "Past buyers" },
  { id: "selected", label: "Selected users" },
] as const;

const BUTTONS = [
  { id: "none", label: "No button" },
  { id: "renew", label: "Renew subscription" },
  { id: "guide", label: "Connect VPN" },
  { id: "support", label: "Write to support" },
] as const;

type Audience = (typeof AUDIENCES)[number]["id"];
type ButtonId = (typeof BUTTONS)[number]["id"];
type Picked = { id: string; email: string; telegramUsername?: string | null; telegramId?: number | null };

export default function Broadcasts() {
  const { id } = useSearch({ strict: false }) as { id?: string };
  return id ? <BroadcastDetail id={id} /> : <BroadcastHome />;
}

function BroadcastHome() {
  const { t } = useI18n();
  const list = useQuery({
    ...broadcastsQuery,
    refetchInterval: (q) => (q.state.data?.broadcasts.some((b) => b.status === "sending") ? 2000 : false),
  });
  const [composing, setComposing] = useState(false);
  return (
    <>
      <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
        <h2 className="m-0 text-[22px] font-bold tracking-tight">{t("Broadcasts")}</h2>
        <Button onClick={() => setComposing((v) => !v)}>{composing ? t("Broadcast history") : `+ ${t("New broadcast")}`}</Button>
      </div>
      {composing ? <Composer onSent={() => setComposing(false)} /> : null}
      <h3 className="mb-3 mt-0 text-sm font-semibold">{t("Broadcast history")}</h3>
      <DataTable
        columns={[
          {
            key: "at",
            header: t("Date"),
            sort: (b) => b.createdAt,
            cell: (b) => (
              <Link to="/admin" search={{ tab: "broadcasts", id: b.id }} className="text-link underline-offset-2 hover:underline">
                {dateTime(b.createdAt)}
              </Link>
            ),
          },
          {
            key: "author",
            header: t("User"),
            cell: (b) => (
              <>
                <b>{who(b.authorEmail)}</b>
                {b.authorUsername ? <div className="text-muted">@{b.authorUsername}</div> : null}
              </>
            ),
          },
          { key: "source", header: t("Source"), cell: (b) => (b.source === "site" ? t("Site") : t("Bot")) },
          { key: "audience", header: t("Recipients"), cell: (b) => audienceText(b.audience, b.selectedCount, t) },
          { key: "button", header: t("Button under the message"), cell: (b) => buttonText(b.button, t) },
          { key: "status", header: t("Status"), cell: (b) => statusText(b.status, t) },
          {
            key: "counts",
            header: t("Delivery"),
            cell: (b) => `${b.delivered}/${b.total}, ${b.blocked}, ${b.otherErrors}`,
          },
        ]}
        rows={list.data?.broadcasts ?? []}
        rowKey={(b) => b.id}
        empty={t("No broadcasts yet")}
        loading={list.isPending}
        error={list.error}
      />
    </>
  );
}

function BroadcastDetail({ id }: { id: string }) {
  const { t } = useI18n();
  const nav = useNavigate();
  const [status, setStatus] = useState("");
  const q = useQuery({
    ...broadcastQuery(id, status),
    placeholderData: (prev, prevQuery) => (prevQuery?.queryKey[2] === id ? prev : undefined),
    refetchInterval: (query) => (query.state.data?.broadcast.status === "sending" ? 2000 : false),
  });
  const b = q.data?.broadcast;
  return (
    <>
      <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
        <h2 className="m-0 text-[22px] font-bold tracking-tight">{t("Broadcasts")}</h2>
        <Button variant="secondary" onClick={() => void nav({ to: "/admin", search: { tab: "broadcasts" } })}>
          {t("Back to history")}
        </Button>
      </div>
      {b ? (
        <div className="grid gap-4 xl:grid-cols-[minmax(0,1fr)_minmax(250px,300px)]">
          <Card className="p-4 sm:p-5">
            <dl className="m-0 grid grid-cols-[auto_1fr] gap-x-4 gap-y-2 text-sm">
              <dt className="text-muted">{t("Date")}</dt>
              <dd className="m-0">{dateTime(b.createdAt)}</dd>
              <dt className="text-muted">{t("Source")}</dt>
              <dd className="m-0">{b.source === "site" ? t("Site") : t("Bot")}</dd>
              <dt className="text-muted">{t("Recipients")}</dt>
              <dd className="m-0">{audienceText(b.audience, b.selectedCount, t)}</dd>
              <dt className="text-muted">{t("Status")}</dt>
              <dd className="m-0">{statusText(b.status, t)}</dd>
              <dt className="text-muted">{t("Delivery")}</dt>
              <dd className="m-0">
                {b.delivered}/{b.total}, {t("Blocked the bot")} {b.blocked}, {t("Send errors")} {b.otherErrors}
              </dd>
            </dl>
            <div className="mt-4">
              <Select aria-label={t("Status")} value={status} onChange={(e) => setStatus(e.target.value)}>
                <option value="">{t("All statuses")}</option>
                <option value="pending">{t("Pending")}</option>
                <option value="delivered">{t("Delivered")}</option>
                <option value="blocked">{t("Blocked the bot")}</option>
                <option value="error">{t("Errors")}</option>
              </Select>
            </div>
            <h3 className="mb-3 mt-5 text-sm font-semibold">{t("Recipient results")}</h3>
            <DataTable
              label={t("Recipient results")}
              columns={[
                {
                  key: "user",
                  header: t("User"),
                  sort: (r) => recipientUserSort(r),
                  cell: (r) => (
                    <>
                      <UserLink id={r.userId}>
                        <b>{who(r.email)}</b>
                      </UserLink>
                      {r.telegramUsername ? (
                        <div className="text-muted">@{r.telegramUsername}</div>
                      ) : r.telegramId ? (
                        <div className="text-muted">Telegram {r.telegramId}</div>
                      ) : null}
                    </>
                  ),
                },
                { key: "status", header: t("Status"), sort: (r) => statusText(r.status, t), cell: (r) => statusText(r.status, t) },
                { key: "code", header: t("Error code"), sort: (r) => r.telegramErrorCode, cell: (r) => r.telegramErrorCode ?? "" },
              ]}
              rows={q.data?.recipients ?? []}
              rowKey={(r) => r.userId}
              empty={t("Nobody found")}
            />
          </Card>
          <TelegramPreview html={q.data?.messageHtml || b.preview || ""} button={b.button} photo={q.data?.hasPhoto} />
        </div>
      ) : null}
    </>
  );
}

function Composer({ onSent }: { onSent: () => void }) {
  const { t } = useI18n();
  const editor = useRef<HTMLDivElement>(null);
  const [html, setHtml] = useState("");
  const [audience, setAudience] = useState<Audience>("all");
  const [button, setButton] = useState<ButtonId>("none");
  const [picked, setPicked] = useState<Picked[]>([]);
  const [q, setQ] = useState("");
  const [photo, setPhoto] = useState<{ base64: string; mime: string; url: string } | null>(null);
  const [match, setMatch] = useState<number | null>(null);
  const { confirm, dialog } = useConfirm();
  const search = useQuery({ ...usersQuery(q, 1), enabled: audience === "selected" && q.trim().length > 0 });
  const limit = photo ? 1024 : 4096;
  const count = visibleLength(html);

  const sync = () => {
    if (editor.current) setHtml(toTelegramHtml(editor.current));
  };

  useEffect(() => {
    const body = { audience, userIds: audience === "selected" ? picked.map((p) => p.id) : undefined };
    const timer = setTimeout(() => {
      post("/admin/broadcasts/estimate", { body })
        .then((r) => setMatch(r.matching))
        .catch(() => setMatch(null));
    }, 200);
    return () => clearTimeout(timer);
  }, [audience, picked]);

  const payload = () => ({
    messageHtml: html,
    audience,
    button,
    userIds: audience === "selected" ? picked.map((p) => p.id) : undefined,
    photoBase64: photo?.base64,
    photoMime: photo?.mime,
  });

  const test = useApiMutation({
    mutationFn: () => post("/admin/broadcasts/test", { body: payload() }),
    success: t("Test sent to your Telegram"),
  });
  const send = useApiMutation({
    mutationFn: () => post("/admin/broadcasts", { body: payload() }),
    success: t("Broadcast started"),
    invalidate: [keys.admin.broadcasts()],
    onSuccess: onSent,
  });

  const wrap = (tag: string) => {
    editor.current?.focus();
    document.execCommand(tag);
    sync();
  };
  const addLink = () => {
    const href = window.prompt(t("Link"));
    if (!href) return;
    editor.current?.focus();
    document.execCommand("createLink", false, href);
    sync();
  };
  const spoiler = () => {
    editor.current?.focus();
    const sel = window.getSelection();
    if (!sel || sel.rangeCount === 0) return;
    const span = document.createElement("span");
    span.className = "tg-spoiler";
    span.append(sel.getRangeAt(0).extractContents());
    sel.getRangeAt(0).insertNode(span);
    sync();
  };

  return (
    <>
      {dialog}
      <div className="mb-6 grid gap-4 xl:grid-cols-[minmax(0,1fr)_minmax(250px,300px)]">
        <Card className="p-4 sm:p-5">
          <div className="mb-3 flex flex-wrap gap-2">
            <Button variant="secondary" onClick={() => wrap("bold")}>
              {t("Bold")}
            </Button>
            <Button variant="secondary" onClick={() => wrap("italic")}>
              {t("Italic")}
            </Button>
            <Button variant="secondary" onClick={() => wrap("underline")}>
              {t("Underline")}
            </Button>
            <Button variant="secondary" onClick={() => wrap("strikeThrough")}>
              {t("Strikethrough")}
            </Button>
            <Button
              variant="secondary"
              onClick={() => {
                editor.current?.focus();
                document.execCommand("fontName", false, "monospace");
                sync();
              }}
            >
              {t("Code")}
            </Button>
            <Button variant="secondary" onClick={addLink}>
              {t("Link")}
            </Button>
            <Button variant="secondary" onClick={spoiler}>
              {t("Spoiler")}
            </Button>
          </div>
          <div
            ref={editor}
            role="textbox"
            aria-label={t("Message text")}
            contentEditable
            className="mb-2 min-h-[140px] w-full rounded-ctl border border-line-strong bg-surface px-3 py-2.5 text-[15px] leading-[22px] text-ink-heading"
            onInput={sync}
          />
          <p className="mb-4 mt-0 text-xs text-muted">{t("{n} / {max}", { n: count, max: limit })}</p>
          <label className="mb-4 block text-sm">
            {t("Attach a picture")}
            <Input
              className="mt-1.5"
              type="file"
              accept="image/*"
              aria-label={t("Attach a picture")}
              onChange={(e) => {
                const file = e.target.files?.[0];
                if (!file) return;
                const reader = new FileReader();
                reader.onload = () => {
                  const url = String(reader.result ?? "");
                  setPhoto({ base64: url, mime: file.type || "image/jpeg", url });
                };
                reader.readAsDataURL(file);
              }}
            />
          </label>
          {photo ? (
            <Button variant="secondary" className="mb-4" onClick={() => setPhoto(null)}>
              {t("Remove picture")}
            </Button>
          ) : null}
          <label className="mb-3 block">
            <span className="mb-1.5 block text-xs text-muted">{t("Button under the message")}</span>
            <Select aria-label={t("Button under the message")} value={button} onChange={(e) => setButton(e.target.value as ButtonId)}>
              {BUTTONS.map((x) => (
                <option key={x.id} value={x.id}>
                  {t(x.label)}
                </option>
              ))}
            </Select>
          </label>
          <label className="mb-3 block">
            <span className="mb-1.5 block text-xs text-muted">{t("Recipients")}</span>
            <Select aria-label={t("Recipients")} value={audience} onChange={(e) => setAudience(e.target.value as Audience)}>
              {AUDIENCES.map((x) => (
                <option key={x.id} value={x.id}>
                  {t(x.label)}
                </option>
              ))}
            </Select>
          </label>
          {audience === "selected" ? (
            <div className="mb-4">
              <Input
                aria-label={t("Find users")}
                placeholder={t("E-mail, Telegram id or @name, key UUID, key link, IP")}
                value={q}
                onChange={(e) => setQ(e.target.value)}
              />
              <ul className="mt-2 list-none p-0">
                {(search.data?.users ?? []).map((u) => (
                  <li key={u.id}>
                    <button
                      type="button"
                      className="w-full rounded-ctl px-2 py-1.5 text-left text-sm hover:bg-subtle"
                      onClick={() => {
                        setPicked((prev) => (prev.some((p) => p.id === u.id) ? prev : [...prev, u]));
                        setQ("");
                      }}
                    >
                      {who(u.email)}
                      {u.telegramUsername ? ` @${u.telegramUsername}` : u.telegramId ? ` ${u.telegramId}` : ""}
                    </button>
                  </li>
                ))}
              </ul>
              <div className="mt-2 flex flex-wrap gap-2">
                {picked.map((p) => (
                  <button
                    key={p.id}
                    type="button"
                    className="rounded-full border border-line bg-subtle px-2.5 py-1 text-xs"
                    onClick={() => setPicked((prev) => prev.filter((x) => x.id !== p.id))}
                  >
                    {who(p.email)} ×
                  </button>
                ))}
              </div>
            </div>
          ) : null}
          <p className="mb-4 mt-0 text-sm text-muted">
            {t("Who gets it now")}: {match ?? "…"}
          </p>
          <div className="flex flex-wrap gap-2">
            <Button variant="secondary" disabled={test.isPending || send.isPending} onClick={() => test.mutate()}>
              {t("Send a test to yourself in Telegram")}
            </Button>
            <Button
              disabled={send.isPending || test.isPending || count === 0 || count > limit}
              onClick={async () => {
                if (await confirm({ title: t("Send this broadcast to {n} recipients?", { n: match ?? 0 }), confirm: t("Send broadcast") }))
                  send.mutate();
              }}
            >
              {t("Send broadcast")}
            </Button>
          </div>
        </Card>
        <TelegramPreview html={html} button={button} photo={!!photo} photoUrl={photo?.url} />
      </div>
    </>
  );
}

function TelegramPreview({ html, button, photo, photoUrl }: { html: string; button: string; photo?: boolean; photoUrl?: string }) {
  const { t } = useI18n();
  const rendered = useMemo(() => renderTelegramHtml(html || " "), [html]);
  return (
    <Card className="p-4">
      <h3 className="mb-3 mt-0 text-sm font-semibold">{t("How the user will see it")}</h3>
      <div className="rounded-panel bg-[#0e1621] p-3">
        <div className="mb-2 flex items-center gap-2">
          <span className="inline-flex size-8 items-center justify-center rounded-full bg-primary text-sm font-bold text-white">B</span>
          <span>
            <span className="block text-sm font-semibold text-white">{t("BoopVPN Bot")}</span>
            <span className="block text-[11px] text-[#6d7f8f]">{t("Bot")}</span>
          </span>
        </div>
        <div className="rounded-ctl bg-[#182533] px-3 py-2 text-sm leading-5 text-white">
          {photoUrl ? (
            <img src={photoUrl} alt="" className="mb-2 max-h-40 w-full rounded-ctl object-cover" />
          ) : photo ? (
            <p className="mt-0 text-xs text-[#6d7f8f]">{t("Attach a picture")}</p>
          ) : null}
          <p className="m-0 whitespace-pre-wrap" dangerouslySetInnerHTML={{ __html: rendered }} />
        </div>
        {button !== "none" && button !== "pay" && button !== "connect" ? (
          <div className="mt-2 rounded-ctl bg-[#2b5278] px-3 py-2 text-center text-sm font-semibold text-[#6ab3f3]">
            {buttonText(button, t)}
          </div>
        ) : button === "pay" || button === "connect" ? (
          <div className="mt-2 rounded-ctl bg-[#2b5278] px-3 py-2 text-center text-sm font-semibold text-[#6ab3f3]">
            {buttonText(button, t)}
          </div>
        ) : null}
      </div>
    </Card>
  );
}

function audienceText(audience: string, selected: number, t: (k: string, a?: Record<string, unknown>) => string) {
  if (audience === "selected") return t("Selected users ({n})", { n: selected });
  return t(AUDIENCES.find((x) => x.id === audience)?.label ?? audience);
}

function buttonText(button: string, t: (k: string) => string) {
  if (button === "pay" || button === "renew") return t("Renew subscription");
  if (button === "connect" || button === "guide") return t("Connect VPN");
  if (button === "support") return t("Write to support");
  if (button === "invite") return t("Invite a friend");
  if (button === "menu") return t("Main menu (all menu)");
  return t("No button");
}

/** Displayed name/email, then Telegram username. */
function recipientUserSort(r: { email: string; telegramUsername?: string | null }) {
  const name = who(r.email).toLowerCase();
  const username = (r.telegramUsername ?? "").toLowerCase();
  return `${name}\t${username}`;
}

function statusText(status: string, t: (k: string) => string) {
  if (status === "sending") return t("Sending");
  if (status === "done") return t("Done");
  if (status === "delivered") return t("Delivered");
  if (status === "failed" || status === "error") return t("Failed");
  if (status === "blocked") return t("Blocked the bot");
  if (status === "pending") return t("Pending");
  if (status === "draft") return t("Draft");
  return status;
}
