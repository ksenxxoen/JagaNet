import type { ReactNode } from "react";
import { cn } from "@/lib/cn";
import { Card } from "./Card";

export interface KpiItem {
  label: string;
  value: ReactNode;
  /** A line under the number; kept even when empty, so the tiles of a row line up. */
  note?: ReactNode;
  /** When set, the tile scrolls to this element on the same page. */
  scrollTo?: string;
  /** When set, the tile is a button that runs this action. */
  onClick?: () => void;
}

function KpiBody({ label, value, note }: KpiItem) {
  return (
    <>
      <div className="text-[13px] text-muted">{label}</div>
      <div className="mt-1 text-2xl font-extrabold leading-tight tracking-tight text-ink-heading tnum">{value}</div>
      <div className="mt-0.5 min-h-[1.25rem] text-xs text-muted">{note}</div>
    </>
  );
}

/** .kpi: a number tile with its label and a note line. */
export function KpiTile({ label, value, note, scrollTo, onClick }: KpiItem) {
  if (onClick) {
    return (
      <Card className="flex flex-col p-0">
        <button type="button" className="flex w-full flex-col p-4 text-left" onClick={onClick}>
          <KpiBody label={label} value={value} note={note} />
        </button>
      </Card>
    );
  }
  if (!scrollTo) {
    return (
      <Card className="flex flex-col p-4">
        <KpiBody label={label} value={value} note={note} />
      </Card>
    );
  }
  return (
    <Card className="flex flex-col p-0">
      <button
        type="button"
        className="flex w-full flex-col p-4 text-left"
        onClick={() => {
          const el = document.getElementById(scrollTo);
          if (!el?.scrollIntoView) return;
          const reduce = typeof matchMedia === "function" && matchMedia("(prefers-reduced-motion: reduce)").matches;
          el.scrollIntoView({ behavior: reduce ? "auto" : "smooth", block: "start" });
        }}
      >
        <KpiBody label={label} value={value} note={note} />
      </button>
    </Card>
  );
}

/** .kpis: a full row of tiles (two a row on phones). */
export function KpiGrid({ items, className }: { items: KpiItem[]; className?: string }) {
  return (
    <div className={cn("mb-4 grid grid-cols-2 gap-3 sm:grid-cols-[repeat(auto-fit,minmax(150px,1fr))]", className)}>
      {items.map((x) => (
        <KpiTile key={x.label} {...x} />
      ))}
    </div>
  );
}
