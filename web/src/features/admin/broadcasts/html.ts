/** Convert editor HTML to the Telegram HTML subset and count visible characters. */

const ALLOWED = new Set([
  "B",
  "STRONG",
  "I",
  "EM",
  "U",
  "INS",
  "S",
  "STRIKE",
  "DEL",
  "CODE",
  "PRE",
  "A",
  "TG-SPOILER",
  "BLOCKQUOTE",
  "BR",
  "DIV",
  "P",
  "SPAN",
]);

export function toTelegramHtml(root: HTMLElement): string {
  return serialize(root).replace(/\n+$/, "");
}

export function fromEditorHtml(html: string): string {
  const root = document.createElement("div");
  root.innerHTML = html;
  return toTelegramHtml(root);
}

export function visibleLength(html: string): number {
  return html
    .replace(/<[^>]+>/g, "")
    .replace(/&nbsp;/g, " ")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"').length;
}

export function renderTelegramHtml(html: string): string {
  return html
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/&lt;(\/?)(b|strong|i|em|u|ins|s|strike|del|code|pre|tg-spoiler|blockquote)&gt;/gi, "<$1$2>")
    .replace(/&lt;blockquote expandable(?:="")?&gt;/gi, '<blockquote class="tg-quote expandable">')
    .replace(/&lt;blockquote&gt;/gi, '<blockquote class="tg-quote">')
    .replace(/&lt;pre&gt;&lt;code class="language-([a-zA-Z0-9_+-]+)"&gt;/gi, '<pre><code class="language-$1">')
    .replace(/&lt;a href="([^"]+)"&gt;/gi, '<a href="$1">')
    .replace(/&lt;\/a&gt;/gi, "</a>")
    .replace(/\n/g, "<br>");
}

export function isAllowedImage(file: File): string | null {
  const type = file.type.toLowerCase();
  if (!["image/jpeg", "image/png", "image/webp", "image/gif"].includes(type)) return "Use a JPG, PNG, WEBP or GIF picture";
  if (file.size > 10_000_000) return "The picture is too large";
  return null;
}

export function isHttpsUrl(url: string): boolean {
  try {
    const parsed = new URL(url);
    return parsed.protocol === "https:";
  } catch {
    return false;
  }
}

export function formatBytes(n: number): string {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / (1024 * 1024)).toFixed(1)} MB`;
}

function serialize(node: Node): string {
  if (node.nodeType === Node.TEXT_NODE) return escapeText(node.textContent ?? "");
  if (node.nodeType !== Node.ELEMENT_NODE) return "";
  const el = node as HTMLElement;
  const tag = el.tagName;
  if (tag === "BR") return "\n";
  const inner = Array.from(el.childNodes).map(serialize).join("");
  if (tag === "DIV" || tag === "P") return inner + (inner.endsWith("\n") ? "" : "\n");
  if (tag === "SPAN" && el.classList.contains("tg-spoiler")) return `<tg-spoiler>${inner}</tg-spoiler>`;
  if (tag === "TG-SPOILER") return `<tg-spoiler>${inner}</tg-spoiler>`;
  if (tag === "BLOCKQUOTE") {
    const expandable = el.hasAttribute("expandable") || el.classList.contains("expandable");
    return expandable ? `<blockquote expandable>${inner}</blockquote>` : `<blockquote>${inner}</blockquote>`;
  }
  if (tag === "PRE") {
    const code = el.querySelector("code");
    const lang = code?.className.match(/language-([a-zA-Z0-9_+-]+)/)?.[1];
    const body = code ? Array.from(code.childNodes).map(serialize).join("") : inner;
    return lang ? `<pre><code class="language-${lang}">${body}</code></pre>` : `<pre>${body}</pre>`;
  }
  if (tag === "A") {
    const href = el.getAttribute("href") ?? "";
    return href ? `<a href="${escapeAttr(href)}">${inner}</a>` : inner;
  }
  if (!ALLOWED.has(tag)) return inner;
  const out = tag.toLowerCase();
  if (out === "strong") return `<b>${inner}</b>`;
  if (out === "em") return `<i>${inner}</i>`;
  if (out === "ins") return `<u>${inner}</u>`;
  if (out === "strike" || out === "del") return `<s>${inner}</s>`;
  if (out === "code" && el.parentElement?.tagName === "PRE") return inner;
  return `<${out}>${inner}</${out}>`;
}

function escapeText(s: string) {
  return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

function escapeAttr(s: string) {
  return s.replace(/&/g, "&amp;").replace(/"/g, "&quot;");
}
