import { describe, expect, it } from "vitest";
import { fromEditorHtml, isAllowedImage, isHttpsUrl, renderTelegramHtml, toTelegramHtml, visibleLength } from "../html";

describe("broadcast html", () => {
  it("serializes editor markup to Telegram HTML and counts visible characters", () => {
    const root = document.createElement("div");
    root.innerHTML =
      'Hello <b>BoopVPN</b> <a href="https://example.com">site</a><blockquote expandable="">quoted</blockquote><pre><code class="language-kotlin">fun x()</code></pre><tg-spoiler>secret</tg-spoiler>';
    const html = toTelegramHtml(root);
    expect(html).toContain("<b>BoopVPN</b>");
    expect(html).toContain('<a href="https://example.com">site</a>');
    expect(html).toContain("<blockquote expandable>quoted</blockquote>");
    expect(html).toContain('<pre><code class="language-kotlin">fun x()</code></pre>');
    expect(html).toContain("<tg-spoiler>secret</tg-spoiler>");
    expect(visibleLength("<b>Hi</b>")).toBe(2);
    expect(visibleLength("<blockquote expandable>ab</blockquote>")).toBe(2);
    expect(renderTelegramHtml("<b>Hi</b>")).toContain("<b>Hi</b>");
    expect(fromEditorHtml("<p>Hello <strong>BoopVPN</strong></p>")).toBe("Hello <b>BoopVPN</b>");
  });

  it("validates pictures and https button links", () => {
    expect(isAllowedImage(new File(["x"], "a.png", { type: "image/png" }))).toBeNull();
    expect(isAllowedImage(new File(["x"], "a.txt", { type: "text/plain" }))).toBe("Use a JPG, PNG, WEBP or GIF picture");
    expect(isHttpsUrl("https://boop.example/path")).toBe(true);
    expect(isHttpsUrl("http://boop.example/path")).toBe(false);
  });
});
