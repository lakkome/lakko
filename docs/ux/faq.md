<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# UX spec: the FAQ page

**Status:** written 2026-12-02 at the maintainer's request ("a FAQ page like Telegram's",
<https://telegram.org/faq>). The page is built on the web build;
Settings > About links to it on web and desktop, iOS and Android (section 3).
**Surfaces:** `https://lakko.me/faq`.

## 1. The page

- `https://lakko.me/faq`: a static HTML page in the web build, written by
  `apps/web/scripts/legal-pages.mjs` from [`docs/faq/faq.md`](../faq/faq.md), served by
  nginx as a file, readable without signing in, without JavaScript and without the app.
  The service worker never caches it and never answers it with the app shell
  (as for `/terms` and `/privacy`, [`legal-pages.md`](legal-pages.md)).
- English only during the beta, like the legal pages.
- Light and dark follow the system; phone width works without horizontal scroll.

## 2. Shape (the Telegram FAQ shape)

From top to bottom:

1. The title, "Lakko FAQ", and one or two lines of introduction.
2. **Contents**: one block per section, the section name as a link, under it every
   question of that section as a link.
3. The sections, each a heading followed by its questions. A question is a heading of
   its own with its answer under it.

Every section and every question has a stable anchor made from its text
(`#what-is-lakko`), so a question can be linked to on its own, as in Telegram. A
question heading is itself a link to its anchor. When two headings would make the same
anchor, the second gets `-2`, the third `-3`.

Under each section a "Back to top" link returns to the contents. No search box, no
collapsing: the browser's own find works on the whole page.

States: the page has one state. While the source still carries `TODO` or
`FIX BEFORE PUBLISHING`, the page says "This page is being prepared." (the legal pages'
rule).

## 3. Where the app links to it

**Settings > About**, a row "Questions and answers" (`settings.about.faq`, info-circle
icon) right above "Terms of Service", opening the page in the system browser (a new tab
on the web), as the legal rows do. No in-app web view. Decided by the maintainer
2026-12-02.

## 4. Writing the answers

- Each answer describes what Lakko does today, not a plan. A feature that is not built
  is not mentioned.
- The copy checklist of the design system applies: no protocol or crate names, plain
  sentences, no exclamation marks.
- The beta and the missing independent audit are stated in the first section.

## 5. Data

Nothing new. The page is a fixed path on the deployment's web origin.
