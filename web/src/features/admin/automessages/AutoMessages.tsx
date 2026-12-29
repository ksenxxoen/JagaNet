/**
 * Owner tab: Telegram auto-message rules. Left: the rule list. Center: a numbered editor.
 * Right: Telegram preview, live reach, delivery counts.
 */
import { useQuery } from "@tanstack/react-query";
import { useEffect, useMemo, useState } from "react";
import { keys } from "@/api/keys";
import { del, post, put } from "@/api/typed";
import { Button, Card, Input, Select, Textarea } from "@/components/ui";
import { useApiMutation } from "@/hooks/useApiMutation";
import { useConfirm } from "@/hooks/useConfirm";
import { useI18n } from "@/i18n";
import { cn } from "@/lib/cn";
import { autoMessagesQuery } from "../queries";
import { clockHour, offsetFieldLabel, ruleSummary, unitWord } from "./copy";
import {
  BUTTONS,
  FREQUENCIES,
  TRIGGERS,
  VARS,
  audiencesFor,
  emptyDraft,
  normalizeDraft,
  renderPreview,
  toReq,
  type ButtonAction,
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

function Step({ n, title }: { n: number; title: string }) {
  return (
    <div className="mb-3 flex items-center gap-2">
      <span className="inline-flex size-6 items-center justify-center rounded-full bg-subtle text-xs font-semibold text-muted">{n}</span>
      <h3 className="m-0 text-[15px] font-semibold text-ink-heading">{title}</h3>
    </div>
  );
}

function Caption({ children }: { children: string }) {
  return <span className="mb-1.5 block text-xs text-muted">{children}</span>;
}

/** Keeps a control aligned with labeled neighbors when the visible caption would repeat the step title. */
function CaptionSpacer() {
  return (
    <span className="mb-1.5 hidden text-xs sm:block" aria-hidden="true">
      &nbsp;
    </span>
  );
}

export default function AutoMessages() {
  const { t, tp } = useI18n();
  const q = useQuery(autoMessagesQuery);
  const rules = q.data?.rules ?? [];
  const [selected, setSelected] = useState<string | "new" | null>(null);
  const current = selected === "new" ? null : (rules.find((r) => r.id === selected) ?? rules[0] ?? null);
  const [edited, setEdited] = useState<RuleReq | null>(null);
  const draft = normalizeDraft(edited ?? (current ? toReq(current) : emptyDraft()));
  const setDraft = (next: RuleReq | ((prev: RuleReq) => RuleReq)) =>
    setEdited((prev) => (typeof next === "function" ? next(prev ?? draft) : next));
  const [match, setMatch] = useState<number | null>(null);
  const savedCooldown = q.data?.userCooldownMinutes ?? 5;
  const [cooldownDraft, setCooldownDraft] = useState<number | null>(null);
  const cooldown = cooldownDraft ?? savedCooldown;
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

  const test = useApiMutation({
    mutationFn: () => {
      if (!current) throw new Error(t("Select a rule or create a new one"));
      return post("/admin/auto-messages/{id}/test", { params: { id: current.id }, body: draft });
    },
    success: t("Test sent to your Telegram"),
  });

  const saveCooldown = useApiMutation({
    mutationFn: (userCooldownMinutes: number) => put("/admin/auto-messages/settings", { body: { userCooldownMinutes } }),
    success: t("Saved"),
    invalidate: [keys.admin.autoMessages()],
    onSuccess: () => setCooldownDraft(null),
  });

  const buttonLabel = (id: ButtonAction) => t(BUTTONS.find((x) => x.id === id)?.label ?? id);
  const messageText = draft.messageText;
  const preview = useMemo(() => renderPreview(messageText || " "), [messageText]);
  const reach = match ?? current?.matching ?? 0;
  const sent = current?.sent ?? 0;
  const blocked = current?.blocked ?? 0;
  const failed = current?.failed ?? 0;
  const quietOn = draft.quietHoursEnabled !== false;
  const quietStart = draft.quietHoursStart ?? 10;
  const quietEnd = draft.quietHoursEnd ?? 21;
  const enabled = !!draft.enabled;

  const insertVar = (token: string) =>
    setDraft((d) => ({ ...d, messageText: `${d.messageText}${d.messageText && !d.messageText.endsWith(" ") ? " " : ""}${token}` }));

  return (
    <>
      {dialog}
      <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="m-0 text-[22px] font-bold tracking-tight">{t("Auto-messages bot")}</h2>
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

      <Card className="mb-5 p-4 sm:p-5">
        <h3 className="mb-1 mt-0 text-[15px] font-semibold text-ink-heading">{t("Notification frequency")}</h3>
        <p className="mb-1 mt-0 text-sm text-muted">{t("No more than one message every {n} minutes per user", { n: cooldown })}</p>
        <p className="mb-1 mt-0 text-xs text-muted">
          {t("If the condition no longer matches when the wait ends, the message is not sent.")}
        </p>
        <p className="mb-3 mt-0 text-xs text-muted">{t("0 turns the limit off.")}</p>
        <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
          <label className="block sm:w-36">
            <Caption>{t("Minutes")}</Caption>
            <Input
              aria-label={t("Notification frequency")}
              type="number"
              min={0}
              max={1440}
              value={cooldown}
              onChange={(e) => setCooldownDraft(Math.min(1440, Math.max(0, Number(e.target.value) || 0)))}
            />
          </label>
          <Button className="sm:mt-5" onClick={() => saveCooldown.mutate(cooldown)} disabled={saveCooldown.isPending}>
            {t("Save")}
          </Button>
        </div>
      </Card>

      <div className="grid gap-4 xl:grid-cols-[minmax(220px,250px)_minmax(0,1fr)_minmax(250px,300px)]">
        <div>
          <p className="mb-2 mt-0 px-1 text-[11px] font-semibold uppercase tracking-wide text-faint">
            {t("Rules")} {rules.length}
          </p>
          {rules.length === 0 && selected !== "new" ? <p className="px-1 text-sm text-muted">{t("No rules yet")}</p> : null}
          <ul className="m-0 flex list-none flex-col gap-2 p-0">
            {rules.map((rule) => {
              const on = current?.id === rule.id && selected !== "new";
              return (
                <li key={rule.id}>
                  <button
                    type="button"
                    className={cn(
                      "w-full rounded-ctl border px-3 py-2.5 text-left",
                      on ? "border-primary bg-surface shadow-sm" : "border-line bg-surface hover:border-line-strong",
                    )}
                    onClick={() => {
                      setSelected(rule.id);
                      setEdited(null);
                    }}
                  >
                    <span className="block text-sm font-semibold text-ink-heading">{rule.name}</span>
                    <span className="mt-1 block text-xs leading-4 text-muted">
                      {ruleSummary(rule.triggerType, rule.offsetValue, rule.offsetUnit)}
                    </span>
                    <span className="mt-1.5 flex items-center gap-1.5 text-xs text-faint">
                      <span className={cn("size-1.5 rounded-full", rule.enabled ? "bg-green" : "bg-faint")} />
                      {rule.enabled ? t("Rule on") : t("Rule off")}, {t("{n} sent", { n: rule.sent })}
                    </span>
                  </button>
                </li>
              );
            })}
          </ul>
        </div>

        <Card className="p-4 sm:p-5">
          {selected !== "new" && !current ? (
            <p className="m-0 text-muted">{t("Select a rule or create a new one")}</p>
          ) : (
            <>
              <Caption>{t("Rule name")}</Caption>
              <div className="mb-4 flex flex-col gap-2 sm:flex-row sm:items-center">
                <Input
                  aria-label={t("Rule name")}
                  className="w-full font-semibold sm:min-w-[180px] sm:flex-1"
                  value={draft.name}
                  onChange={(e) => setDraft({ ...draft, name: e.target.value })}
                />
                <div className="flex gap-2">
                  {current && selected !== "new" ? (
                    <Button
                      variant="danger"
                      className="flex-1 sm:flex-none"
                      onClick={async () => {
                        if (await confirm({ title: t("Delete this rule?"), confirm: t("Delete"), danger: true })) remove.mutate(current.id);
                      }}
                    >
                      {t("Delete")}
                    </Button>
                  ) : null}
                  <Button className="flex-1 sm:flex-none" onClick={() => save.mutate(draft)} disabled={save.isPending}>
                    {t("Save")}
                  </Button>
                </div>
              </div>

              <div className="mb-5 flex items-center justify-between gap-3 rounded-ctl border border-line bg-subtle px-3.5 py-3">
                <p className="m-0 text-sm font-semibold text-ink-heading">{enabled ? t("Rule is on") : t("Rule is off")}</p>
                <Toggle
                  checked={enabled}
                  label={enabled ? t("Rule on") : t("Rule off")}
                  onChange={(next) => setDraft({ ...draft, enabled: next })}
                />
              </div>

              <Step n={1} title={t("Event")} />
              <div className="mb-5 grid gap-3 sm:grid-cols-[minmax(0,1fr)_88px_120px]">
                <label className="block">
                  <CaptionSpacer />
                  <Select
                    aria-label={t("Event")}
                    value={draft.triggerType}
                    onChange={(e) => {
                      const triggerType = e.target.value as RuleReq["triggerType"];
                      setDraft({
                        ...draft,
                        triggerType,
                        ...(triggerType === "registered_not_connected" ? { offsetValue: 1, offsetUnit: "days" } : {}),
                      });
                    }}
                  >
                    {TRIGGERS.map((x) => (
                      <option key={x.id} value={x.id}>
                        {t(x.label)}
                      </option>
                    ))}
                  </Select>
                </label>
                <label className="block">
                  <Caption>{offsetFieldLabel(draft.triggerType)}</Caption>
                  <Input
                    aria-label={offsetFieldLabel(draft.triggerType)}
                    type="number"
                    min={0}
                    value={draft.offsetValue}
                    onChange={(e) => setDraft({ ...draft, offsetValue: Math.max(0, Number(e.target.value) || 0) })}
                  />
                </label>
                <label className="block">
                  <Caption>{t("Unit")}</Caption>
                  <Select
                    aria-label={t("Unit")}
                    value={draft.offsetUnit}
                    onChange={(e) => setDraft({ ...draft, offsetUnit: e.target.value as RuleReq["offsetUnit"] })}
                  >
                    <option value="minutes">{unitWord(draft.offsetValue, "minutes")}</option>
                    <option value="hours">{unitWord(draft.offsetValue, "hours")}</option>
                    <option value="days">{unitWord(draft.offsetValue, "days")}</option>
                  </Select>
                </label>
              </div>

              <Step n={2} title={t("Recipients")} />
              <div className="mb-3 grid gap-3 sm:grid-cols-2">
                <label className="block">
                  <CaptionSpacer />
                  <Select
                    aria-label={t("Recipients")}
                    value={draft.audienceFilter}
                    onChange={(e) => setDraft({ ...draft, audienceFilter: e.target.value as RuleReq["audienceFilter"] })}
                  >
                    {audiencesFor(draft.triggerType).map((x) => (
                      <option key={x.id} value={x.id}>
                        {t(x.label)}
                      </option>
                    ))}
                  </Select>
                </label>
                <label className="block">
                  <Caption>{t("Repeats")}</Caption>
                  <Select
                    aria-label={t("Repeats")}
                    value={draft.frequency}
                    onChange={(e) => setDraft({ ...draft, frequency: e.target.value as RuleReq["frequency"] })}
                  >
                    {FREQUENCIES.map((x) => (
                      <option key={x.id} value={x.id}>
                        {t(x.label)}
                      </option>
                    ))}
                  </Select>
                </label>
              </div>
              <div className="mb-5 flex items-center justify-between gap-3 rounded-ctl border border-line bg-subtle px-3.5 py-3">
                <div>
                  <p className="m-0 text-sm font-semibold text-ink-heading">{t("Do not disturb at night")}</p>
                  <p className="mb-0 mt-0.5 text-xs text-muted">
                    {t("We send only from {start} to {end}. Night messages wait until morning.", {
                      start: clockHour(quietStart),
                      end: clockHour(quietEnd),
                    })}
                  </p>
                </div>
                <Toggle
                  checked={quietOn}
                  label={t("Do not disturb at night")}
                  onChange={(quietHoursEnabled) => setDraft({ ...draft, quietHoursEnabled })}
                />
              </div>

              <Step n={3} title={t("Message text")} />
              <Textarea
                aria-label={t("Message text")}
                className="mb-3"
                rows={5}
                value={draft.messageText}
                onChange={(e) => setDraft({ ...draft, messageText: e.target.value })}
              />
              <div className="mb-4 flex flex-wrap items-center gap-2">
                <span className="text-xs text-muted">{t("Insert:")}</span>
                {VARS.map((item) => (
                  <button
                    key={item.token}
                    type="button"
                    className="rounded-full border border-line bg-subtle px-2.5 py-1 text-xs text-ink-heading hover:border-primary"
                    onClick={() => insertVar(item.token)}
                    aria-label={t("Insert {name}", { name: t(item.label) })}
                  >
                    {t(item.label)}
                  </button>
                ))}
              </div>
              <label className="block">
                <Caption>{t("Button under the message")}</Caption>
                <Select
                  aria-label={t("Button under the message")}
                  value={draft.buttonAction}
                  onChange={(e) => setDraft({ ...draft, buttonAction: e.target.value as ButtonAction })}
                >
                  {BUTTONS.map((x) => (
                    <option key={x.id} value={x.id}>
                      {t(x.label)}
                    </option>
                  ))}
                </Select>
              </label>
            </>
          )}
        </Card>

        <div className="flex flex-col gap-3">
          <Card className="p-4">
            <h3 className="mb-3 mt-0 text-sm font-semibold">{t("How the user will see it")}</h3>
            <div className="rounded-panel bg-[#0e1621] p-3">
              <div className="mb-2 flex items-center gap-2">
                <span className="inline-flex size-8 items-center justify-center rounded-full bg-primary text-sm font-bold text-white">
                  B
                </span>
                <span>
                  <span className="block text-sm font-semibold text-white">{t("BoopVPN Bot")}</span>
                  <span className="block text-[11px] text-[#6d7f8f]">{t("Bot")}</span>
                </span>
              </div>
              <div className="rounded-ctl bg-[#182533] px-3 py-2 text-sm leading-5 text-white">
                <p className="m-0 whitespace-pre-wrap">{preview}</p>
                <p className="mb-0 mt-1 text-right text-[11px] text-[#6d7f8f]">{clockHour(quietStart)}</p>
              </div>
              {draft.buttonAction !== "none" ? (
                <div className="mt-2 rounded-ctl bg-[#2b5278] px-3 py-2 text-center text-sm font-semibold text-[#6ab3f3]">
                  {buttonLabel(draft.buttonAction)}
                </div>
              ) : null}
            </div>
            <Button className="mt-3 w-full" variant="secondary" disabled={!current || test.isPending} onClick={() => test.mutate()}>
              {t("Send a test to yourself in Telegram")}
            </Button>
          </Card>

          <Card className="p-4">
            <h3 className="mb-2 mt-0 text-sm font-semibold">{t("Who gets it now")}</h3>
            <p className="m-0 flex items-baseline gap-2">
              <span className="text-[28px] font-bold leading-none text-ink-heading">{reach}</span>
              <span className="text-sm text-muted">{tp(reach, "person matches the condition|people match the condition")}</span>
            </p>
          </Card>

          <Card className="p-4">
            <h3 className="mb-3 mt-0 text-sm font-semibold">{t("Delivery")}</h3>
            <dl className="m-0 grid grid-cols-[1fr_auto] gap-y-2 text-sm">
              <dt className="text-muted">{t("Delivered")}</dt>
              <dd className="m-0 font-semibold">{sent}</dd>
              <dt className="text-muted">{t("Blocked the bot")}</dt>
              <dd className="m-0 font-semibold">{blocked}</dd>
              <dt className="text-muted">{t("Send errors")}</dt>
              <dd className="m-0 font-semibold">{failed}</dd>
            </dl>
          </Card>
        </div>
      </div>
    </>
  );
}
