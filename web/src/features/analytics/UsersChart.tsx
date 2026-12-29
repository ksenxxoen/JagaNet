/** Concept chart for users analytics: sample series, source split, snapshot note. */
import { useState, type KeyboardEvent, type MouseEvent } from "react";
import { Card, CardHeader, Chips } from "@/components/ui";
import { niceTop } from "@/components/charts/DayBars";
import { nearest } from "@/components/charts/LineChart";
import { useWidth } from "@/components/charts/useWidth";
import { useI18n } from "@/i18n";
import { formatShortDate, type Lang } from "@/i18n/format";
import { cn } from "@/lib/cn";
import type { UserMode } from "./model";
import {
  SAMPLE_DAYS,
  SNAPSHOT_FROM,
  SOURCE_COLOR,
  SOURCE_KEYS,
  dayValue,
  seriesFor,
  sourceSplit,
  type ChartDay,
  type SeriesDef,
  type SeriesKey,
  type SourceKey,
} from "./usersChartSample";

type SplitMetric = "newUsers" | "paySum" | "paidActive";

const SOURCE_LABEL: Record<SourceKey, string> = {
  artikl02: "Referral from @{h}",
  marina: "Referral from @{h}",
  darginec: "Referral from @{h}",
  other: "Other referrals",
  organic: "No referral (organic)",
};

const SOURCE_HANDLE: Partial<Record<SourceKey, string>> = {
  artikl02: "artikl02",
  marina: "marina_v",
  darginec: "darginec_63",
};

export function UsersChart({
  mode,
  series,
  onSeries,
  split,
  onSplit,
  filtersOn,
}: {
  mode: UserMode;
  series: SeriesKey[];
  onSeries: (keys: SeriesKey[]) => void;
  split: boolean;
  onSplit: (on: boolean) => void;
  filtersOn: boolean;
}) {
  const { t, money, bytes, num, date, lang } = useI18n();
  const defs = seriesFor(mode);
  const [splitMetric, setSplitMetric] = useState<SplitMetric>("newUsers");
  const visible = defs.filter((s) => series.includes(s.key));
  const snapshotOn = visible.some((s) => s.snapshot);

  const formatOf = (s: SeriesDef, v: number) => (s.money ? money(v, "RUB") : s.bytes ? bytes(v) : num(v, 0));

  const toggle = (key: SeriesKey, snapshot?: boolean) => {
    if (snapshot && filtersOn) return;
    const next = series.includes(key) ? series.filter((k) => k !== key) : [...series, key];
    onSeries(next.length ? next : [key]);
  };

  return (
    <div className="mb-4">
      <div className={cn("mb-3 grid grid-cols-2 gap-3", split ? "lg:grid-cols-5" : "lg:grid-cols-4")}>
        {(split ? [] : visible).slice(0, 4).map((s) => {
          const delta = periodDelta(s);
          return (
            <Card key={s.key} className="p-4">
              <div className="flex items-center gap-2 text-[13px] text-muted">
                <i aria-hidden="true" className="size-2.5 rounded-sm" style={{ background: s.color }} />
                {t(s.label)}
              </div>
              <div className="mt-1 text-2xl font-extrabold text-ink-heading tnum">{formatOf(s, delta.end)}</div>
              <div className="mt-0.5 text-xs text-muted">
                {delta.change === 0
                  ? t("no change vs start")
                  : t("{d} vs start of period", { d: `${delta.change > 0 ? "+" : ""}${formatOf(s, delta.change)}` })}
              </div>
            </Card>
          );
        })}
        {split
          ? SOURCE_KEYS.map((k) => {
              const total = SAMPLE_DAYS.reduce((a, d) => a + sourceSplit(d, splitMetric)[k], 0);
              return (
                <Card key={k} className="p-4">
                  <div className="flex items-center gap-2 text-[13px] text-muted">
                    <i aria-hidden="true" className="size-2.5 rounded-sm" style={{ background: SOURCE_COLOR[k] }} />
                    {sourceName(k, t)}
                  </div>
                  <div className="mt-1 text-2xl font-extrabold text-ink-heading tnum">
                    {splitMetric === "paySum" ? money(total, "RUB") : num(total, 0)}
                  </div>
                  <div className="mt-0.5 text-xs text-muted">{t("in the period")}</div>
                </Card>
              );
            })
          : null}
      </div>

      <Card className="relative p-4">
        <CardHeader
          title={t("Users over time")}
          actions={
            mode === "commercial" ? (
              <Chips
                label={t("Breakdown")}
                items={[
                  { key: "off", label: t("By metric") },
                  { key: "source", label: t("Breakdown: by source") },
                ]}
                value={split ? "source" : "off"}
                onChange={(k) => onSplit(k === "source")}
              />
            ) : undefined
          }
        />

        {split && mode === "commercial" ? (
          <div className="mb-3">
            <Chips
              label={t("Split metric")}
              items={[
                { key: "newUsers", label: t("New users") },
                { key: "paySum", label: t("Total LTV") },
                { key: "paidActive", label: t("Active paid") },
              ]}
              value={splitMetric}
              onChange={setSplitMetric}
            />
          </div>
        ) : (
          <div className="mb-3 flex flex-wrap gap-2">
            {defs.map((s) => {
              const on = series.includes(s.key);
              const blocked = !!s.snapshot && filtersOn;
              return (
                <button
                  key={s.key}
                  type="button"
                  aria-pressed={on}
                  disabled={blocked}
                  title={
                    blocked
                      ? t("Segment snapshots cannot follow the current filters")
                      : s.snapshot
                        ? t("data from {d}", { d: date(SNAPSHOT_FROM) })
                        : undefined
                  }
                  onClick={() => toggle(s.key, s.snapshot)}
                  className={cn(
                    "inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-semibold",
                    on ? "border-line-strong bg-subtle text-ink-heading" : "border-line text-muted",
                    blocked && "cursor-not-allowed opacity-50",
                  )}
                >
                  <i aria-hidden="true" className="size-2 rounded-sm" style={{ background: s.color, opacity: on ? 1 : 0.35 }} />
                  {t(s.label)}
                </button>
              );
            })}
          </div>
        )}

        {snapshotOn && !split ? <p className="mb-3 mt-0 text-xs text-muted">{t("data from {d}", { d: date(SNAPSHOT_FROM) })}</p> : null}

        {split && mode === "commercial" ? (
          <SplitBars metric={splitMetric} />
        ) : (
          <LinePlot days={SAMPLE_DAYS} series={visible} formatOf={formatOf} lang={lang} />
        )}

        {split && mode === "commercial" ? (
          <div className="mt-3 flex flex-wrap gap-x-4 gap-y-2 text-xs text-muted">
            {SOURCE_KEYS.map((k) => {
              const total = SAMPLE_DAYS.reduce((a, d) => a + sourceSplit(d, splitMetric)[k], 0);
              return (
                <span key={k} className="inline-flex items-center gap-1.5">
                  <i aria-hidden="true" className="size-2.5 rounded-sm" style={{ background: SOURCE_COLOR[k] }} />
                  {sourceName(k, t)}
                  <b className="font-semibold text-ink-heading tnum">{splitMetric === "paySum" ? money(total, "RUB") : num(total, 0)}</b>
                </span>
              );
            })}
          </div>
        ) : null}
      </Card>
    </div>
  );
}

function sourceName(k: SourceKey, t: (s: string, a?: Record<string, unknown>) => string) {
  const h = SOURCE_HANDLE[k];
  return h ? t("Referral from @{h}", { h }) : t(SOURCE_LABEL[k]);
}

function periodDelta(s: SeriesDef) {
  const vals = SAMPLE_DAYS.map((d) => dayValue(d, s.key)).filter((v): v is number => v != null);
  if (s.kind === "flow") {
    const end = vals.reduce((a, b) => a + b, 0);
    return { end, change: (vals.at(-1) ?? 0) - (vals[0] ?? 0) };
  }
  const start = vals[0] ?? 0;
  const end = vals.at(-1) ?? 0;
  return { end, change: end - start };
}

function LinePlot({
  days,
  series,
  formatOf,
  lang,
}: {
  days: ChartDay[];
  series: SeriesDef[];
  formatOf: (s: SeriesDef, v: number) => string;
  lang: Lang;
}) {
  const { t, date } = useI18n();
  const [box, measured] = useWidth();
  const [at, setAt] = useState<number | null>(null);
  const W = Math.max(280, Math.min(1100, measured));
  const H = W < 600 ? 200 : 260;
  const T = 12,
    B = 28,
    R = series.some((s) => s.axis === "right") ? 68 : 12;
  const left = series.filter((s) => s.axis === "left");
  const right = series.filter((s) => s.axis === "right");
  const maxL = Math.max(0, ...days.flatMap((d) => left.map((s) => dayValue(d, s.key) ?? 0)));
  const maxR = Math.max(0, ...days.flatMap((d) => right.map((s) => dayValue(d, s.key) ?? 0)));
  const topL = niceTop(maxL);
  const topR = right[0]?.bytes ? Math.max(maxR, 1) : right[0]?.money ? niceTop(maxR) : niceTop(maxR);
  const ticks = [0, topL / 2, topL];
  const L = Math.max(36, 12 + String(Math.round(topL)).length * 8);
  const times = days.map((_, i) => i);
  const x = (i: number) => L + ((W - L - R) * i) / Math.max(1, days.length - 1);
  const yL = (v: number) => T + (H - T - B) * (1 - v / topL);
  const yR = (v: number) => T + (H - T - B) * (1 - v / Math.max(1, topR));
  const nLabels = Math.max(2, Math.min(6, Math.floor((W - L) / 90)));
  const labels = Array.from({ length: nLabels }, (_, i) => Math.round(((days.length - 1) * i) / (nLabels - 1)));
  const tip = at != null ? days[at] : undefined;

  const onMove = (e: MouseEvent<HTMLDivElement>) => {
    const r = e.currentTarget.getBoundingClientRect();
    if (!r.width) return;
    const px = ((e.clientX - r.left) / r.width) * W;
    setAt(nearest(times, ((px - L) / (W - L - R)) * (days.length - 1)));
  };
  const onKey = (e: KeyboardEvent<HTMLDivElement>) => {
    const last = days.length - 1;
    const cur = at ?? last;
    const next = { ArrowLeft: cur - 1, ArrowRight: cur + 1, Home: 0, End: last }[e.key];
    if (next === undefined) return;
    e.preventDefault();
    setAt(Math.min(last, Math.max(0, next)));
  };

  const pathOf = (s: SeriesDef) => {
    const y = s.axis === "right" ? yR : yL;
    const parts: string[] = [];
    let drawing = false;
    days.forEach((d, i) => {
      const v = dayValue(d, s.key);
      if (v == null) {
        drawing = false;
        return;
      }
      parts.push(`${drawing ? "L" : "M"}${x(i).toFixed(1)} ${y(v).toFixed(1)}`);
      drawing = true;
    });
    return parts.join("");
  };

  return (
    <div
      ref={box}
      role="slider"
      aria-label={t("Users over time")}
      aria-valuemin={0}
      aria-valuemax={days.length - 1}
      aria-valuenow={at ?? days.length - 1}
      tabIndex={0}
      onKeyDown={onKey}
      onMouseMove={onMove}
      onMouseLeave={() => setAt(null)}
      className="relative rounded-lg"
    >
      <svg viewBox={`0 0 ${W} ${H}`} aria-hidden="true" className="block h-auto w-full">
        {ticks.map((v) => (
          <g key={v}>
            <line x1={L} x2={W - R} y1={yL(v)} y2={yL(v)} className="stroke-line-soft" />
            <text x={L - 6} y={yL(v) + 4} textAnchor="end" className="fill-muted text-[11px] tnum">
              {v ? Math.round(v) : "0"}
            </text>
          </g>
        ))}
        {right.length ? (
          <text x={W - 4} y={yR(topR) + 4} textAnchor="end" className="fill-muted text-[11px] tnum">
            {formatOf(right[0], topR)}
          </text>
        ) : null}
        <line x1={L} x2={W - R} y1={yL(0)} y2={yL(0)} className="stroke-line-strong" />
        {series.map((s) => (
          <path key={s.key} d={pathOf(s)} fill="none" stroke={s.color} strokeWidth={2} strokeLinejoin="round" strokeLinecap="round" />
        ))}
        {labels.map((i) => (
          <text
            key={i}
            x={x(i)}
            y={H - 8}
            textAnchor={i === 0 ? "start" : i === days.length - 1 ? "end" : "middle"}
            className="fill-muted text-[11px] tnum"
          >
            {formatShortDate(lang, days[i].day)}
          </text>
        ))}
        {tip && at != null ? (
          <g>
            <line x1={x(at)} x2={x(at)} y1={T} y2={H - B} className="stroke-line-strong" strokeDasharray="3 3" />
            {series.map((s) => {
              const v = dayValue(tip, s.key);
              if (v == null) return null;
              const y = s.axis === "right" ? yR : yL;
              return <circle key={s.key} cx={x(at)} cy={y(v)} r={4} fill={s.color} />;
            })}
          </g>
        ) : null}
      </svg>
      {tip ? (
        <div
          role="tooltip"
          className="pointer-events-none absolute top-0 z-10 min-w-[180px] rounded-lg border border-line bg-surface px-3 py-2 text-xs shadow tnum"
          style={{ left: `${Math.min(72, Math.max(0, (x(at!) / W) * 100 - 8))}%` }}
        >
          <b className="text-ink-heading">{date(tip.day)}</b>
          {series.map((s) => {
            const v = dayValue(tip, s.key);
            return (
              <div key={s.key} className="flex items-center justify-between gap-4">
                <span className="inline-flex items-center gap-1.5">
                  <i aria-hidden="true" className="size-2 rounded-sm" style={{ background: s.color }} />
                  {t(s.label)}
                </span>
                <span>{v == null ? t("no data") : formatOf(s, v)}</span>
              </div>
            );
          })}
        </div>
      ) : null}
    </div>
  );
}

function SplitBars({ metric }: { metric: SplitMetric }) {
  const { t, money, num, date, lang } = useI18n();
  const [box, measured] = useWidth();
  const [hover, setHover] = useState<number | null>(null);
  const days = SAMPLE_DAYS;
  const W = Math.max(300, Math.min(1100, measured));
  const H = W < 600 ? 200 : 260;
  const R = 8,
    T = 10,
    B = 28;
  const totals = days.map((d) => SOURCE_KEYS.reduce((a, k) => a + sourceSplit(d, metric)[k], 0));
  const top = metric === "paySum" ? niceTop(Math.max(0, ...totals)) : niceTop(Math.max(0, ...totals));
  const L = Math.max(36, 12 + String(Math.round(top)).length * 8);
  const n = days.length;
  const cw = (W - L - R) / n;
  const bw = Math.max(4, Math.min(18, cw * 0.62));
  const y = (v: number) => T + (H - T - B) * (1 - v / top);
  const every = Math.ceil(n / Math.max(3, Math.floor(W / 110)));
  const tip = hover != null ? days[hover] : undefined;
  const fmt = (v: number) => (metric === "paySum" ? money(v, "RUB") : num(v, 0));

  return (
    <div ref={box} className="relative">
      <svg viewBox={`0 0 ${W} ${H}`} role="img" aria-label={t("Users over time")} className="block h-auto w-full">
        {[0, top / 2, top].map((v) => (
          <g key={v}>
            <line x1={L} x2={W - R} y1={y(v)} y2={y(v)} className="stroke-line-soft" />
            <text x={L - 6} y={y(v) + 4} textAnchor="end" className="fill-muted text-[11px] tnum">
              {v ? (metric === "paySum" ? money(v, "RUB") : Math.round(v)) : "0"}
            </text>
          </g>
        ))}
        <line x1={L} x2={W - R} y1={y(0)} y2={y(0)} className="stroke-line-strong" />
        {days.map((d, i) => {
          const split = sourceSplit(d, metric);
          let base = y(0);
          return (
            <g key={d.day} onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}>
              <rect x={L + i * cw} y={T} width={cw} height={H - T - B} className="fill-transparent" />
              {SOURCE_KEYS.map((k) => {
                const v = split[k];
                if (!v) return null;
                const h = Math.max(1, y(0) - y(v));
                base -= h;
                return <rect key={k} x={L + i * cw + (cw - bw) / 2} y={base} width={bw} height={h} fill={SOURCE_COLOR[k]} />;
              })}
              {i % every === 0 ? (
                <text x={L + i * cw + cw / 2} y={H - 8} textAnchor="middle" className="fill-muted text-[11px] tnum">
                  {formatShortDate(lang, d.day)}
                </text>
              ) : null}
            </g>
          );
        })}
      </svg>
      {tip && hover != null ? (
        <div
          role="tooltip"
          className="pointer-events-none absolute top-0 z-10 min-w-[200px] rounded-lg border border-line bg-surface px-3 py-2 text-xs shadow tnum"
          style={{ left: `${Math.min(70, Math.max(0, ((hover + 0.5) / n) * 100 - 10))}%` }}
        >
          <b className="text-ink-heading">{date(tip.day)}</b>
          {SOURCE_KEYS.map((k) => (
            <div key={k} className="flex items-center justify-between gap-4">
              <span className="inline-flex items-center gap-1.5">
                <i aria-hidden="true" className="size-2 rounded-sm" style={{ background: SOURCE_COLOR[k] }} />
                {sourceName(k, t)}
              </span>
              <span>{fmt(sourceSplit(tip, metric)[k])}</span>
            </div>
          ))}
          <div className="mt-1 border-t border-line pt-1 font-semibold text-ink-heading">
            {t("Total")} {fmt(SOURCE_KEYS.reduce((a, k) => a + sourceSplit(tip, metric)[k], 0))}
          </div>
        </div>
      ) : null}
    </div>
  );
}
