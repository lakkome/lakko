// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Post-build: write the Terms of Service, the Privacy Policy, the FAQ and the
 * Advanced FAQ as static pages, `dist/terms/index.html`,
 * `dist/privacy/index.html`, `dist/faq/index.html` and
 * `dist/faq/advanced/index.html` (docs/ux/legal-pages.md section 1,
 * docs/ux/faq.md).
 * Readable without signing in, without JavaScript and without the app; nginx
 * serves them as files.
 *
 * Sources are `docs/legal/terms.md`, `docs/legal/privacy.md`,
 * `docs/faq/faq.md` and `docs/faq/advanced.md`. While a source still says TODO or FIX BEFORE
 * PUBLISHING, its page is a stub that says the page is being prepared, and
 * the build prints a warning (it does not fail). With LAKKO_LEGAL_DRAFTS=1
 * (the test stack) such a source is rendered as a marked draft instead. Zero dependencies beyond `node:*`.
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

import { faqPage, isUnfinished, legalPage } from "./legal-render.mjs";

const HERE = fileURLToPath(new URL(".", import.meta.url));
const DIST = join(HERE, "..", "dist");
const DOCS = join(HERE, "..", "..", "..", "docs");

const PAGES = [
  { source: "legal/terms.md", dir: "terms", title: "Terms of Service", render: legalPage },
  { source: "legal/privacy.md", dir: "privacy", title: "Privacy Policy", render: legalPage },
  // docs/ux/faq.md: questions and answers, with contents and anchors.
  { source: "faq/faq.md", dir: "faq", title: "Lakko FAQ", render: faqPage },
  // docs/ux/faq.md section 6: the technical FAQ, same shape.
  { source: "faq/advanced.md", dir: "faq/advanced", title: "Lakko Advanced FAQ", render: faqPage },
];

if (!existsSync(DIST)) {
  console.error(`legal-pages: ${DIST} does not exist; run vite build first`);
  process.exit(1);
}

for (const page of PAGES) {
  const sourcePath = join(DOCS, page.source);
  const source = readFileSync(sourcePath, "utf8");
  const drafts = process.env.LAKKO_LEGAL_DRAFTS === "1";
  const { html, stub } = page.render(source, page.title, { drafts });
  if (drafts && isUnfinished(source)) {
    console.warn(`legal-pages: WARN docs/${page.source} rendered as a draft (LAKKO_LEGAL_DRAFTS=1)`);
  }
  const outDir = join(DIST, page.dir);
  mkdirSync(outDir, { recursive: true });
  writeFileSync(join(outDir, "index.html"), html);
  if (stub) {
    console.warn(
      `legal-pages: WARN docs/${page.source} still has TODO or FIX BEFORE PUBLISHING; wrote a stub to dist/${page.dir}/index.html`,
    );
  } else {
    console.log(`legal-pages: wrote dist/${page.dir}/index.html`);
  }
}
