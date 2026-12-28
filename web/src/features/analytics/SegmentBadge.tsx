/** A segment pill. Hover or focus shows what the segment means, above the table's scroll box. */
import { useEffect, useId, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { StatusBadge } from "@/components/ui";
import { segmentHint, segmentLabel } from "./model";

const WIDTH = 280;

export function SegmentBadge({ seg, tone }: { seg: string; tone: "ok" | "warn" | "danger" }) {
  const hint = segmentHint(seg);
  const label = segmentLabel(seg);
  const tipId = useId();
  const ref = useRef<HTMLButtonElement>(null);
  const [box, setBox] = useState<{ top: number; left: number; above: boolean } | null>(null);

  const place = () => {
    const r = ref.current?.getBoundingClientRect();
    if (!r || !hint) return;
    const left = Math.min(Math.max(8, r.left), Math.max(8, window.innerWidth - WIDTH - 8));
    const above = r.bottom + 96 > window.innerHeight && r.top > 96;
    setBox({ top: above ? r.top - 8 : r.bottom + 8, left, above });
  };

  useEffect(() => {
    if (!box) return;
    const hide = () => setBox(null);
    window.addEventListener("scroll", hide, true);
    window.addEventListener("resize", hide);
    return () => {
      window.removeEventListener("scroll", hide, true);
      window.removeEventListener("resize", hide);
    };
  }, [box]);

  return (
    <button
      ref={ref}
      type="button"
      title={hint || undefined}
      aria-label={hint ? `${label}. ${hint}` : undefined}
      aria-describedby={box ? tipId : undefined}
      className="inline-flex rounded-full border-0 bg-transparent p-0 outline-none focus-visible:ring-2 focus-visible:ring-focus"
      onMouseEnter={place}
      onMouseLeave={() => setBox(null)}
      onFocus={place}
      onBlur={() => setBox(null)}
    >
      <StatusBadge tone={tone}>{label}</StatusBadge>
      {box && hint
        ? createPortal(
            <span
              id={tipId}
              role="tooltip"
              className="pointer-events-none fixed z-50 max-w-[280px] rounded-ctl border border-line bg-surface px-3 py-2 text-xs leading-snug text-ink shadow-lg"
              style={{ top: box.top, left: box.left, width: WIDTH, transform: box.above ? "translateY(-100%)" : undefined }}
            >
              {hint}
            </span>,
            document.body,
          )
        : null}
    </button>
  );
}
