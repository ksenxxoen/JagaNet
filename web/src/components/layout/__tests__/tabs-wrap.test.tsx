import { render } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { LinkTabs } from "@/components/LinkTabs";
import { Tabs } from "@/components/ui";

describe("tab bars wrap instead of scrolling", () => {
  it("LinkTabs uses wrap and visible overflow", () => {
    const { container } = render(
      <LinkTabs
        label="Admin panel"
        items={[
          { href: "#/a", label: "One", on: true },
          { href: "#/b", label: "Two", on: false },
        ]}
      />,
    );
    const nav = container.querySelector("nav")!;
    expect(nav.className).toContain("flex-wrap");
    expect(nav.className).toContain("overflow-visible");
    expect(nav.className).not.toContain("overflow-x-auto");
    expect(nav.className).not.toContain("overflow-auto");
  });

  it("Tabs uses wrap and visible overflow", () => {
    const { container } = render(<Tabs items={[{ key: "a", label: "One" }]} value="a" onChange={() => {}} />);
    const list = container.querySelector("[role=tablist]")!;
    expect(list.className).toContain("flex-wrap");
    expect(list.className).toContain("overflow-visible");
    expect(list.className).not.toContain("overflow-x-auto");
  });
});
