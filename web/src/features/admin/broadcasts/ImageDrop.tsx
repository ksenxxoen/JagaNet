import { ImagePlus } from "lucide-react";
import { useRef, useState } from "react";
import { Button } from "@/components/ui";
import { useI18n } from "@/i18n";
import { cn } from "@/lib/cn";
import { formatBytes, isAllowedImage } from "./html";

export type PickedImage = { file: File; base64: string; mime: string; url: string; name: string; size: number };

export function ImageDrop({ value, onChange }: { value: PickedImage | null; onChange: (next: PickedImage | null) => void }) {
  const { t } = useI18n();
  const input = useRef<HTMLInputElement>(null);
  const [over, setOver] = useState(false);
  const [error, setError] = useState("");

  const take = (file: File | undefined) => {
    if (!file) return;
    const problem = isAllowedImage(file);
    if (problem) {
      setError(t(problem));
      return;
    }
    const reader = new FileReader();
    reader.onload = () => {
      const url = String(reader.result ?? "");
      setError("");
      onChange({ file, base64: url, mime: file.type, url, name: file.name, size: file.size });
    };
    reader.readAsDataURL(file);
  };

  return (
    <div className="mb-4">
      <input
        ref={input}
        type="file"
        accept="image/jpeg,image/png,image/webp,image/gif"
        className="sr-only"
        aria-label={t("Choose file")}
        onChange={(e) => take(e.target.files?.[0])}
      />
      {value ? (
        <div className="flex items-center gap-3 rounded-ctl border border-line bg-subtle p-3">
          <img src={value.url} alt="" className="size-16 rounded-ctl object-cover" />
          <div className="min-w-0 flex-1">
            <p className="m-0 truncate text-sm font-semibold text-ink-heading">{value.name}</p>
            <p className="mb-0 mt-0.5 text-xs text-muted">{formatBytes(value.size)}</p>
          </div>
          <Button variant="secondary" size="sm" onClick={() => input.current?.click()}>
            {t("Replace")}
          </Button>
          <Button variant="secondary" size="sm" onClick={() => onChange(null)}>
            {t("Delete")}
          </Button>
        </div>
      ) : (
        <div
          className={cn(
            "rounded-ctl border border-dashed px-4 py-6 text-center",
            over ? "border-primary bg-primary-tint" : "border-line-strong bg-subtle",
          )}
          onDragOver={(e) => {
            e.preventDefault();
            setOver(true);
          }}
          onDragLeave={() => setOver(false)}
          onDrop={(e) => {
            e.preventDefault();
            setOver(false);
            take(e.dataTransfer.files[0]);
          }}
          onPaste={(e) => {
            const file = Array.from(e.clipboardData.files).find((f) => f.type.startsWith("image/"));
            if (file) take(file);
          }}
        >
          <ImagePlus className="mx-auto mb-2 size-6 text-muted" />
          <p className="m-0 text-sm text-ink-heading">{t("Drop a picture here or click to choose")}</p>
          <Button className="mt-3" variant="secondary" onClick={() => input.current?.click()}>
            {t("Choose file")}
          </Button>
        </div>
      )}
      {error ? <p className="mb-0 mt-2 text-xs text-danger-text">{error}</p> : null}
    </div>
  );
}
