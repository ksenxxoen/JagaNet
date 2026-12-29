/** Convert the composer HTML to the Telegram HTML subset and count visible characters. */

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
  "BR",
  "DIV",
  "P",
  "SPAN",
]);

export function toTelegramHtml(root: HTMLElement): string {
  return serialize(root).replace(/\n+$/, "");
}

export function visibleLength(html: string): number {
  return html
    .replace(/<[^>]+>/g, "")
    .replace(/&nbsp;/g, " ")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">").length;
}

export function renderTelegramHtml(html: string): string {
  return html
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/&lt;(\/?)(b|strong|i|em|u|ins|s|strike|del|code|pre|tg-spoiler)&gt;/gi, "<$1$2>")
    .replace(/&lt;a href="([^"]+)"&gt;/gi, '<a href="$1">')
    .replace(/&lt;\/a&gt;/gi, "</a>")
    .replace(/\n/g, "<br>");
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
  return `<${out}>${inner}</${out}>`;
}

function escapeText(s: string) {
  return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

function escapeAttr(s: string) {
  return s.replace(/&/g, "&amp;").replace(/"/g, "&quot;");
}
