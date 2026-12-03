<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# UX spec: the FAQ pages

**Status:** written 2026-12-02 at the maintainer's request ("a FAQ page like Telegram's",
<https://telegram.org/faq>). Reworked 2026-12-03 after the maintainer's review: a wide
layout, plain answers framed around safety, a verified comparison with Telegram, WhatsApp
and Signal, a privacy-law section, the truth about what is free, and a second page for
technical readers (section 6). Built on the web build; Settings > About links to the FAQ
on web and desktop, iOS and Android (section 3).
**Surfaces:** `https://lakko.me/faq`, `https://lakko.me/faq/advanced`.

## 1. The pages

- `https://lakko.me/faq` and `https://lakko.me/faq/advanced`: static HTML pages in the web
  build, written by `apps/web/scripts/legal-pages.mjs` from
  [`docs/faq/faq.md`](../faq/faq.md) and [`docs/faq/advanced.md`](../faq/advanced.md),
  served by nginx as files (`try_files $uri $uri/index.html`, no nginx change for the
  second page), readable without signing in, without JavaScript and without the app.
  The service worker never caches them and never answers them with the app shell
  (as for `/terms` and `/privacy`, [`legal-pages.md`](legal-pages.md)).
- English only during the beta, like the legal pages.
- Light and dark follow the system.
- **Width (2026-12-03).** The FAQ pages are wider than the legal pages, which keep their
  42rem column. The page box is at most 78rem with 32px side padding (16px below 600px).
  From 1100px the contents sit in a 19rem column of their own on the left, sticky and
  scrolling on its own, and the answers in a column of at most 54rem beside it; below
  1100px the contents are a framed block above the answers and the answers take the
  whole width. No horizontal page scroll at any width: a table scrolls sideways inside
  its own frame, with its first column held in place.

## 2. Shape (the Telegram FAQ shape)

From top to bottom:

1. The title and one or two lines of introduction. The FAQ's introduction links to the
   Advanced FAQ; the Advanced FAQ's links back.
2. **Contents**: every section as a link, under it every question of that section as a
   link (a sidebar on a wide screen, section 1).
3. The sections, each a heading followed by its questions. A question is a heading of
   its own with its answer under it. An answer may hold paragraphs, bullet lists and a
   table.

Every section and every question has a stable anchor made from its text
(`#what-is-lakko`), so a question can be linked to on its own, as in Telegram. A
question heading is itself a link to its anchor. When two headings would make the same
anchor, the second gets `-2`, the third `-3`.

Under each section a "Back to top" link returns to the contents; it is hidden where the
contents are a sidebar. No search box, no collapsing: the browser's own find works on the
whole page.

States: a page has one state. While its source still carries `TODO` or
`FIX BEFORE PUBLISHING`, it says "This page is being prepared." (the legal pages' rule).
The FAQ sources must never carry either marker; a test checks it.

## 3. Where the app links to it

**Settings > About**, a row "Questions and answers" (`settings.about.faq`, info-circle
icon) right above "Terms of Service", opening the FAQ in the system browser (a new tab
on the web), as the legal rows do. No in-app web view. Decided by the maintainer
2026-12-02. The app does not link to the Advanced FAQ; the FAQ does.

## 4. Writing the FAQ

- **Questions are about safety, not about encryption:** "Can anyone read my
  messages?", "Can Lakko see who I talk to?", "What happens if my phone is lost or
  stolen?", "Can someone take over my account?", "Can my messages be read if Lakko's
  servers are hacked or seized?", "Can my government block Lakko?". Each answer says
  what happens and what it means for the reader, then how that is achieved, in plain
  words.
- No protocol or crate names, no filler, no vague claims; the copy checklist of the
  design system applies. Protocols belong on the Advanced FAQ.
- Each answer describes what Lakko does today. A feature that is not built is not
  mentioned; a protection that is not finished says so and points to the Advanced FAQ.
- The beta (1000 accounts), the missing independent audit and the small team are stated
  in the first section, and again in "Where is Lakko weaker?".
- **Money (maintainer, 2026-12-03):** the core features are free, some advanced
  features will be paid later, everything is free during the beta, no ads, donations
  support the project (`/donations`). No paid feature is named: none is decided.
- **The comparison** with Telegram, WhatsApp and Signal is a table plus a short text per
  app. Every statement about another app is taken from that company's own documents and
  its source link is kept in the HTML comment at the top of `docs/faq/faq.md`, with the
  date it was checked. A statement that could not be checked is left out (independent
  audits of the other apps are not compared). Where Lakko is weaker, the page says so.
- **Privacy law:** what Lakko's servers hold and do not hold comes from
  [`docs/legal/privacy.md`](../legal/privacy.md) and must stay consistent with it; the
  FAQ claims no certification, data protection officer or legal status, and repeats none
  of the Privacy Policy's open gaps.

## 5. Sections of the FAQ (2026-12-03)

1. About Lakko: what it is, who it is for, whether it is ready, whether it is free, open
   source, who makes it.
2. Your safety: the safety questions of section 4, how to check you talk to the right
   person, calls, blocking, audit, reporting a security problem.
3. Lakko, Telegram, WhatsApp and Signal: the table and its text; where Lakko is weaker.
4. Your data and privacy law: what the servers hold and do not hold, where they are, the
   GDPR, rights in the United States, Export my data, Delete account, what Lakko could
   give to authorities.
5. Using Lakko: devices, phone number and email, being found, several devices, the
   recovery phrase, a forgotten password, groups and channels, editing, files,
   translation, blocking and reporting.

## 6. The Advanced FAQ

`https://lakko.me/faq/advanced` (maintainer's request 2026-12-03, modelled on
<https://core.telegram.org/techfaq>; the path chosen 2026-12-03). For technical readers:
protocol names are allowed here. Sections: Encryption (MLS for every conversation, group
roles and proposals, channels, calls with SFrame and what the SFU can read, files);
Accounts and sign-in (OPAQUE, OPRF username lookup, key transparency and witnesses);
What the servers see (the three classes of ADR-0078, journals, sealed sender, anonymous
tokens, calls, push, logs); Devices and recovery (per-device leaves, adding a device,
device keys, the recovery phrase and passkeys, key reset); Blocking and censorship;
Not finished yet (the external review, built but not yet run in real use, what servers
can still learn, key transparency, no message backup, continuous integration).

Every statement comes from the repository: the ADRs, `docs/security/`, and
`docs/PRODUCT-READINESS.md` for what has actually been seen working. Where the
repository says something is built but not yet run in real use, the page says so.
Links to ADRs and security notes point at `https://github.com/lakkome/lakko/blob/main/`.

## 7. Data

Nothing new. The pages are fixed paths on the deployment's web origin.
