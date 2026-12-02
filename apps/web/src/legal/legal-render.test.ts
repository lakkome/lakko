// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The renderer behind the static Terms of Service and Privacy Policy pages
 * (`scripts/legal-pages.mjs`, docs/ux/legal-pages.md section 1).
 */
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { describe, expect, it } from "vitest";

import {
  DRAFT_GAP,
  DRAFT_LINE,
  STUB_LINE,
  anchorFor,
  faqPage,
  isUnfinished,
  legalPage,
  renderInline,
  renderMarkdown,
} from "../../scripts/legal-render.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));

describe("legal page renderer", () => {
  it("renders headings, paragraphs and lists", () => {
    const { title, html } = renderMarkdown(
      "# Lakko Terms\n\nFirst line\nsame paragraph.\n\n## 1. Who\n\n- one\n  continued\n- two\n\nAfter.",
    );
    expect(title).toBe("Lakko Terms");
    expect(html).toBe(
      [
        "<h1>Lakko Terms</h1>",
        "<p>First line same paragraph.</p>",
        "<h2>1. Who</h2>",
        "<ul>\n<li>one continued</li>\n<li>two</li>\n</ul>",
        "<p>After.</p>",
      ].join("\n"),
    );
  });

  it("renders bold, links and code, escaping everything else", () => {
    expect(renderInline("**VVG** & <b> [Privacy](https://lakko.me/privacy) `a<b>`")).toBe(
      '<strong>VVG</strong> &amp; &lt;b&gt; <a href="https://lakko.me/privacy">Privacy</a> <code>a&lt;b&gt;</code>',
    );
  });

  it("keeps no link with an unsafe scheme", () => {
    expect(renderInline("[x](javascript:alert(1))")).not.toContain("href");
    expect(renderInline('[x](https://a.example/"onload=)')).toBe(
      '<a href="https://a.example/&quot;onload=">x</a>',
    );
  });

  it("drops HTML comments", () => {
    expect(renderMarkdown("<!-- secret\nnote -->\n# T\n\nBody").html).toBe("<h1>T</h1>\n<p>Body</p>");
  });

  it("writes a complete standalone page with no script", () => {
    const { html, stub } = legalPage("# Terms <x>\n\nBody.", "Terms of Service");
    expect(stub).toBe(false);
    expect(html.startsWith("<!doctype html>")).toBe(true);
    expect(html).toContain('<html lang="en">');
    expect(html).toContain('<meta charset="utf-8">');
    expect(html).toContain('name="viewport"');
    expect(html).toContain("<title>Terms &lt;x&gt;</title>");
    expect(html).toContain("prefers-color-scheme: dark");
    expect(html).not.toContain("<script");
  });

  it("writes the stub while the source still has TODO or FIX BEFORE PUBLISHING", () => {
    expect(isUnfinished("# T\n\nLast updated: TODO")).toBe(true);
    expect(isUnfinished("# T\n\n[FIX BEFORE PUBLISHING: x]")).toBe(true);
    // A marker inside a comment alone does not count.
    expect(isUnfinished("<!-- Fill every TODO. -->\n# T\n\nDone.")).toBe(false);
    const { html, stub } = legalPage("# T\n\nTODO", "Privacy Policy");
    expect(stub).toBe(true);
    expect(html).toContain("<title>Privacy Policy</title>");
    expect(html).toContain(STUB_LINE);
    expect(html).not.toContain("TODO");
  });

  it("renders an unfinished source as a marked draft on a test deployment", () => {
    const source = "# T\n\nKvK [TODO: number], [TODO: postal\naddress]. Done.";
    const { html, stub } = legalPage(source, "Terms of Service", { drafts: true });
    expect(stub).toBe(false);
    expect(html).toContain(DRAFT_LINE);
    expect(html).toContain(`KvK ${DRAFT_GAP}, ${DRAFT_GAP}. Done.`);
    expect(html).not.toContain("TODO");
    // Without the option the same source is still the stub.
    expect(legalPage(source, "Terms of Service").stub).toBe(true);
  });

  it("the current sources leave no TODO on a draft page", () => {
    for (const name of ["terms.md", "privacy.md"]) {
      const source = readFileSync(join(HERE, "../../../../docs/legal", name), "utf8");
      const { html } = legalPage(source, name, { drafts: true });
      expect(html, name).not.toContain("TODO");
      expect(html, name).not.toContain("FIX BEFORE PUBLISHING");
    }
  });

  it("the current sources render without throwing", () => {
    for (const name of ["terms.md", "privacy.md"]) {
      const source = readFileSync(join(HERE, "../../../../docs/legal", name), "utf8");
      const { html } = renderMarkdown(source);
      expect(html).toContain("<h1>");
      expect(html).not.toContain("<!--");
    }
  });
});

describe("FAQ page renderer (docs/ux/faq.md)", () => {
  it("makes anchors from the heading text, numbering repeats", () => {
    const seen = new Map<string, number>();
    expect(anchorFor("What is Lakko?", seen)).toBe("what-is-lakko");
    expect(anchorFor("What is **Lakko**?", seen)).toBe("what-is-lakko-2");
    expect(anchorFor("Is it free? Yes & no", seen)).toBe("is-it-free-yes-no");
    expect(anchorFor("???", seen)).toBe("section");
  });

  it("writes contents, sections, questions and anchors", () => {
    const { html, stub } = faqPage(
      "<!-- note -->\n# Lakko FAQ\n\nIntro <x>.\n\n## General\n\n### What is it?\n\nA messenger.\n\n- one\n\n## Calls\n\n### Encrypted?\n\nYes.",
      "FAQ",
    );
    expect(stub).toBe(false);
    expect(html).toContain("<title>Lakko FAQ</title>");
    expect(html).toContain('<h1 id="top">Lakko FAQ</h1>');
    expect(html).toContain("<p>Intro &lt;x&gt;.</p>");
    expect(html).toContain('<li><a href="#what-is-it">What is it?</a></li>');
    expect(html).toContain('<h2 id="general"><a href="#general">General</a></h2>');
    expect(html).toContain('<h3 id="encrypted"><a href="#encrypted">Encrypted?</a></h3>');
    expect(html).toContain("<p>A messenger.</p>\n<ul>\n<li>one</li>\n</ul>");
    expect(html.indexOf('nav class="toc"')).toBeLessThan(html.indexOf('<h2 id="general">'));
    expect(html.match(/Back to top/g)?.length).toBe(2);
    expect(html).not.toContain("<script");
    expect(html).not.toContain("note");
  });

  it("writes the stub while the source is unfinished", () => {
    const { html, stub } = faqPage("# Lakko FAQ\n\n## A\n\n### Q\n\nTODO", "Lakko FAQ");
    expect(stub).toBe(true);
    expect(html).toContain(STUB_LINE);
  });

  it("the current FAQ renders finished, with unique anchors", () => {
    const source = readFileSync(join(HERE, "../../../../docs/faq/faq.md"), "utf8");
    const { html, stub } = faqPage(source, "Lakko FAQ");
    expect(stub).toBe(false);
    const ids = [...html.matchAll(/ id="([^"]+)"/g)].map((m) => m[1]);
    expect(ids.length).toBeGreaterThan(10);
    expect(new Set(ids).size).toBe(ids.length);
    for (const id of ids) {
      if (id !== "top") expect(html).toContain(`href="#${id}"`);
    }
  });
});
