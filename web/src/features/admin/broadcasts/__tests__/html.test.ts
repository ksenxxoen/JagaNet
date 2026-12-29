import { describe, expect, it } from "vitest";
import { renderTelegramHtml, toTelegramHtml, visibleLength } from "../html";

describe("broadcast html", () => {
  it("serializes editor markup to Telegram HTML and counts visible characters", () => {
    const root = document.createElement("div");
    root.innerHTML = 'Hello <b>BoopVPN</b> <a href="https://example.com">site</a>';
    expect(toTelegramHtml(root)).toBe('Hello <b>BoopVPN</b> <a href="https://example.com">site</a>');
    expect(visibleLength("<b>Hi</b>")).toBe(2);
    expect(renderTelegramHtml("<b>Hi</b>")).toContain("<b>Hi</b>");
  });
});
