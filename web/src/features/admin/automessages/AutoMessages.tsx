/**
 * Owner tab: Telegram auto-message rules. Left: the list with a quick on/off switch.
 * Center: the editor. Right: live reach, Telegram preview, test send, delivery counts.
 */
import { useQuery } from "@tanstack/react-query";
import { useEffect, useMemo, useState } from "react";
import { keys } from "@/api/keys";
import { del, post, put } from "@/api/typed";
import { Button, Card, Field, Input, Select, Textarea } from "@/components/ui";
import { useApiMutation } from "@/hooks/useApiMutation";
import { useConfirm } from "@/hooks/useConfirm";
import { useI18n } from "@/i18n";
import { cn } from "@/lib/cn";
import { autoMessagesQuery } from "../queries";
import {
  AUDIENCES,
  BUTTONS,
  FREQUENCIES,
  TRIGGERS,
  VARS,
  emptyDraft,
  renderPreview,
  toReq,
  type ButtonAction,
  type Rule,
  type RuleReq,
} from "./model";

function Toggle({ checked, onChange, label }: { checked: boolean; onChange: (v: boolean) => void; label: string }) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={label}
      onClick={() => onChange(!checked)}
      className={cn("relative h-6 w-11 shrink-0 rounded-full transition-colors", checked ? "bg-primary" : "bg-line-strong")}
    >
      <span
        className={cn("absolute top-0.5 size-5 rounded-full bg-white shadow-sm transition-[left]", checked ? "left-[22px]" : "left-0.5")}
      />
    </button>
  );
}

export default function AutoMessages() {
  const { t } = useI18n();
  const q = useQuery(autoMessagesQuery);
  const rules = q.data?.rules ?? [];
  const [selected, setSelected] = useState<string | "new" | null>(null);
  const current = selected === "new" ? null : (rules.find((r) => r.id === selected) ?? rules[0] ?? null);
  const [edited, setEdited] = useState<RuleReq | null>(null);
  const draft = edited ?? (current ? toReq(current) : emptyDraft());
  const setDraft = (next: RuleReq | ((prev: RuleReq) => RuleReq)) =>
    setEdited((prev) => (typeof next === "function" ? next(prev ?? draft) : next));
  const [match, setMatch] = useState<number | null>(null);
  const { confirm, dialog } = useConfirm();

  useEffect(() => {
    let stop = false;
    const body = {
      triggerType: draft.triggerType,
      offsetValue: draft.offsetValue,
      offsetUnit: draft.offsetUnit,
      audienceFilter: draft.audienceFilter,
      frequency: draft.frequency,
      ruleId: current?.id,
    };
    const timer = setTimeout(() => {
      post("/admin/auto-messages/estimate", { body })
        .then((r) => {
          if (!stop) setMatch(r.matching);
        })
        .catch(() => {
          if (!stop) setMatch(null);
        });
    }, 200);
    return () => {
      stop = true;
      clearTimeout(timer);
    };
  }, [draft.triggerType, draft.offsetValue, draft.offsetUnit, draft.audienceFilter, draft.frequency, current?.id]);

  const save = useApiMutation({
    mutationFn: async (body: RuleReq) => {
      if (selected === "new" || !current) return post("/admin/auto-messages", { body });
      return put("/admin/auto-messages/{id}", { params: { id: current.id }, body });
    },
    success: t("Saved"),
    invalidate: [keys.admin.autoMessages()],
    onSuccess: (rule) => {
      setSelected(rule.id);
      setEdited(null);
    },
  });

  const remove = useApiMutation({
    mutationFn: (id: string) => del("/admin/auto-messages/{id}", { params: { id } }),
    invalidate: [keys.admin.autoMessages()],
    onSuccess: () => {
      setSelected(null);
      setEdited(null);
    },
  });

  const toggle = useApiMutation({
    mutationFn: ({ rule, enabled }: { rule: Rule; enabled: boolean }) =>
      put("/admin/auto-messages/{id}", { params: { id: rule.id }, body: { ...toReq(rule), enabled } }),
    invalidate: [keys.admin.autoMessages()],
  });

  const test = useApiMutation({
    mutationFn: () => {
      if (!current) throw new Error(t("Select a rule or create a new one"));
      return post("/admin/auto-messages/{id}/test", { params: { id: current.id }, body: draft });
    },
    success: t("Test sent to your Telegram"),
  });

  const triggerLabel = (id: RuleReq["triggerType"]) => t(TRIGGERS.find((x) => x.id === id)?.label ?? id);
  const unitLabel = (u: RuleReq["offsetUnit"]) => t(u === "hours" ? "Hours" : "Days");
  const buttonLabel = (id: ButtonAction) => t(BUTTONS.find((x) => x.id === id)?.label ?? id);
  const preview = useMemo(() => renderPreview(draft.messageText || " "), [draft.messageText]);

  const insertVar = (token: string) =>
    setDraft((d) => ({ ...d, messageText: `${d.messageText}${d.messageText && !d.messageText.endsWith(" ") ? " " : ""}${token}` }));

  return (
    <>
      {dialog}
      <div className="mb-5 flex flex-wrap items-end justify-between gap-3">
        <div>
          <h2 className="m-0 text-[22px]">{t("Auto-messages bot")}</h2>
          <p className="mb-0 mt-1 text-sm text-muted">{t("Rules the Telegram bot uses to write to people.")}</p>
        </div>
        <Button
          onClick={() => {
            setSelected("new");
            setEdited({ ...emptyDraft(), name: t("New rule") });
          }}
        >
          + {t("New rule")}
        </Button>
      </div>

      <div className="grid gap-4 xl:grid-cols-[minmax(220px,260px)_minmax(0,1fr)_minmax(240px,300px)]">
        <Card className="p-3">
          <p className="mb-2 mt-0 px-1 text-xs font-semibold uppercase tracking-wide text-faint">{t("Rules")}</p>
          {rules.length === 0 && selected !== "new" ? <p className="px-1 text-sm text-muted">{t("No rules yet")}</p> : null}
          <ul className="m-0 flex list-none flex-col gap-2 p-0">
            {rules.map((rule) => {
              const on = current?.id === rule.id && selected !== "new";
              return (
                <li key={rule.id}>
                  <div
                    className={cn(
                      "flex items-start gap-2 rounded-ctl border px-3 py-2",
                      on ? "border-primary bg-primary-tint" : "border-line bg-surface",
                    )}
                  >
                    <button
                      type="button"
                      className="min-w-0 flex-1 text-left"
                      onClick={() => {
                        setSelected(rule.id);
                        setEdited(null);
                      }}
                    >
                      <span className="flex items-center gap-2">
                        <span className={cn("size-2 rounded-full", rule.enabled ? "bg-success" : "bg-faint")} />
                        <span className="truncate text-sm font-semibold text-ink-heading">{rule.name}</span>
                      </span>
                      <span className="mt-1 block text-xs text-muted">
                        {t("{trigger}, {n} sent", {
                          trigger: `${triggerLabel(rule.triggerType)} ${rule.offsetValue} ${unitLabel(rule.offsetUnit)}`,
                          n: rule.sent,
                        })}
                      </span>
                    </button>
                    <Toggle
                      checked={rule.enabled}
                      label={rule.enabled ? t("On") : t("Off")}
                      onChange={(enabled) => toggle.mutate({ rule, enabled })}
                    />
                  </div>
                </li>
              );
            })}
          </ul>
        </Card>

        <Card>
          {selected !== "new" && !current ? (
            <p className="m-0 text-muted">{t("Select a rule or create a new one")}</p>
          ) : (
            <>
              <div className="mb-4 flex flex-wrap items-center gap-2">
                <Input
                  aria-label={t("Rule name")}
                  className="min-w-[180px] flex-1 font-semibold"
                  value={draft.name}
                  onChange={(e) => setDraft({ ...draft, name: e.target.value })}
                />
                <span className="flex items-center gap-2 text-sm">
                  <Toggle checked={!!draft.enabled} label={t("On")} onChange={(enabled) => setDraft({ ...draft, enabled })} />
                  {draft.enabled ? t("On") : t("Off")}
                </span>
                <Button onClick={() => save.mutate(draft)} disabled={save.isPending}>
                  {t("Save")}
                </Button>
                {current && selected !== "new" ? (
                  <Button
                    variant="danger"
                    onClick={async () => {
                      if (await confirm({ title: t("Delete this rule?"), confirm: t("Delete"), danger: true })) remove.mutate(current.id);
                    }}
                  >
                    {t("Delete")}
                  </Button>
                ) : null}
              </div>

              <h3 className="mb-3 mt-0 text-sm">{t("Start condition")}</h3>
              <div className="mb-4 grid gap-3 sm:grid-cols-[minmax(0,1fr)_80px_110px]">
                <Field label={t("Trigger")} className="mb-0">
                  {(id) => (
                    <Select
                      id={id}
                      value={draft.triggerType}
                      onChange={(e) => setDraft({ ...draft, triggerType: e.target.value as RuleReq["triggerType"] })}
                    >
                      {TRIGGERS.map((x) => (
                        <option key={x.id} value={x.id}>
                          {t(x.label)}
                        </option>
                      ))}
                    </Select>
                  )}
                </Field>
                <Field label={t("N")} className="mb-0">
                  {(id) => (
                    <Input
                      id={id}
                      type="number"
                      min={0}
                      value={draft.offsetValue}
                      onChange={(e) => setDraft({ ...draft, offsetValue: Math.max(0, Number(e.target.value) || 0) })}
                    />
                  )}
                </Field>
                <Field label={t("Unit")} className="mb-0">
                  {(id) => (
                    <Select
                      id={id}
                      value={draft.offsetUnit}
                      onChange={(e) => setDraft({ ...draft, offsetUnit: e.target.value as RuleReq["offsetUnit"] })}
                    >
                      <option value="days">{t("Days")}</option>
                      <option value="hours">{t("Hours")}</option>
                    </Select>
                  )}
                </Field>
              </div>

              <h3 className="mb-3 mt-0 text-sm">{t("Audience and anti-spam")}</h3>
              <div className="mb-4 grid gap-3 sm:grid-cols-2">
                <Field label={t("Who to send to")} className="mb-0">
                  {(id) => (
                    <Select
                      id={id}
                      value={draft.audienceFilter}
                      onChange={(e) => setDraft({ ...draft, audienceFilter: e.target.value as RuleReq["audienceFilter"] })}
                    >
                      {AUDIENCES.map((x) => (
                        <option key={x.id} value={x.id}>
                          {t(x.label)}
                        </option>
                      ))}
                    </Select>
                  )}
                </Field>
                <Field label={t("Repeats")} className="mb-0">
                  {(id) => (
                    <Select
                      id={id}
                      value={draft.frequency}
                      onChange={(e) => setDraft({ ...draft, frequency: e.target.value as RuleReq["frequency"] })}
                    >
                      {FREQUENCIES.map((x) => (
                        <option key={x.id} value={x.id}>
                          {t(x.label)}
                        </option>
                      ))}
                    </Select>
                  )}
                </Field>
              </div>

              <div className="mb-4 flex items-center justify-between gap-3 rounded-ctl border border-line px-3 py-2">
                <div>
                  <p className="m-0 text-sm font-semibold">
                    {t("Quiet hours from {start} to {end}", { start: draft.quietHoursStart, end: draft.quietHoursEnd })}
                  </p>
                  <p className="mb-0 mt-0.5 text-xs text-muted">{t("Do not send at night")}</p>
                </div>
                <Toggle
                  checked={draft.quietHoursEnabled !== false}
                  label={t("Quiet hours from {start} to {end}", { start: draft.quietHoursStart, end: draft.quietHoursEnd })}
                  onChange={(quietHoursEnabled) => setDraft({ ...draft, quietHoursEnabled })}
                />
              </div>

              <Field label={t("Message text")}>
                {(id) => (
                  <Textarea
                    id={id}
                    rows={5}
                    value={draft.messageText}
                    onChange={(e) => setDraft({ ...draft, messageText: e.target.value })}
                  />
                )}
              </Field>
              <div className="mb-4 flex flex-wrap gap-2">
                {VARS.map((token) => (
                  <button
                    key={token}
                    type="button"
                    className="rounded-full border border-line bg-subtle px-2.5 py-1 font-mono text-xs text-ink-heading hover:border-primary"
                    onClick={() => insertVar(token)}
                    aria-label={t("Insert {name}", { name: token })}
                  >
                    {token}
                  </button>
                ))}
              </div>

              <Field label={t("Button under the message")} className="mb-0">
                {(id) => (
                  <Select
                    id={id}
                    value={draft.buttonAction}
                    onChange={(e) => setDraft({ ...draft, buttonAction: e.target.value as ButtonAction })}
                  >
                    {BUTTONS.map((x) => (
                      <option key={x.id} value={x.id}>
                        {t(x.label)}
                      </option>
                    ))}
                  </Select>
                )}
              </Field>
            </>
          )}
        </Card>

        <div className="flex flex-col gap-4">
          <Card>
            <p className="mb-1 mt-0 text-sm text-muted">{t("People matching now: {n}", { n: match ?? current?.matching ?? 0 })}</p>
            <p className="m-0 text-xs text-faint">{t("example")}</p>
          </Card>
          <Card>
            <h3 className="mb-3 mt-0 text-sm">{t("Preview in Telegram")}</h3>
            <div className="rounded-panel bg-subtle p-3">
              <p className="mb-2 mt-0 text-sm font-semibold">{t("BoopVPN Bot")}</p>
              <div className="rounded-ctl bg-surface p-3 text-sm leading-5 text-ink-heading shadow-sm">
                <p className="m-0 whitespace-pre-wrap">{preview}</p>
                {draft.buttonAction !== "none" ? (
                  <div className="mt-3 rounded-ctl bg-primary-tint px-3 py-2 text-center text-sm font-semibold text-primary">
                    {buttonLabel(draft.buttonAction)}
                  </div>
                ) : null}
              </div>
            </div>
            <Button className="mt-3 w-full" variant="secondary" disabled={!current || test.isPending} onClick={() => test.mutate()}>
              {t("Send a test to yourself in Telegram")}
            </Button>
          </Card>
          <Card>
            <div className="mb-2 flex items-center justify-between">
              <h3 className="m-0 text-sm">{t("Delivery")}</h3>
              <span className="text-xs text-faint">{t("example")}</span>
            </div>
            <dl className="m-0 grid grid-cols-[1fr_auto] gap-y-2 text-sm">
              <dt className="text-muted">{t("Delivered")}</dt>
              <dd className="m-0 font-semibold">{current?.sent ?? 0}</dd>
              <dt className="text-muted">{t("Blocked the bot")}</dt>
              <dd className="m-0 font-semibold">{current?.blocked ?? 0}</dd>
              <dt className="text-muted">{t("Errors")}</dt>
              <dd className="m-0 font-semibold">{current?.failed ?? 0}</dd>
            </dl>
          </Card>
        </div>
      </div>
    </>
  );
}
