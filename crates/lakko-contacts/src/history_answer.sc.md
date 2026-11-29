<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC: codespeak behavioral spec for crates/lakko-contacts/src/history_answer.rs; keep in lock-step with the source (just spec-check). -->

# `history_answer` — what a history request is answered with (spec)

**Module:** `crates/lakko-contacts/src/history_answer.rs`   **One line:** which
earlier segments of a conversation the answerer of an ADR-0101 history
request serves, which of their rows go on one page, and under which author
key each row is returned.

## Why this module exists

After two key resets a conversation has two earlier segments. Each client
served exactly one of them (iOS and Android the newest, web the oldest), so a
second reset brought back nothing when the newest earlier segment was empty.
The rule is now written once and exposed on both FFI surfaces.

## Public contract

`history_answer_segments(lineage, request_group_id) -> Vec<group id>`:

- `lineage` is the conversation's segments oldest first.
- The earlier segments are those before the request's group; when the
  request's group is not in the lineage, every segment but that group.
- A segment is served when the device holds it and the requester's account
  was in its roster. A group id listed twice is served once.
- The result is newest first. Empty: the device does not answer.

`history_page_rows(candidates, before_message_id, page_size) -> Vec<index>`:

- Candidates are the rows of every served segment, after the caller's own
  filters (bookkeeping rows, and in a one-to-one the rows the successor gets
  as re-sends).
- Left out: an id not above 0; an id at or above `before_message_id` when it
  is above 0; a second row with an id already taken; a re-send whose origin
  id is the id of another candidate (the original is served instead).
- Of what is left, the newest `page_size` rows, as indices in ascending id
  order.
- A negative `before_message_id` or a `page_size` of 0 serves nothing.

`history_row_author(stored_author, requester_retired, requester_current) -> key`:

- `stored_author` is the key the answering device attributed the row to at
  receipt; `requester_retired` the keys the requester's accepted resets
  retired (any order); `requester_current` the key the request's sender
  resolves to.
- A stored author equal to any retired key is returned as
  `requester_current`; every other author is returned unchanged.
- For history pages only, not the ADR-0091 re-entry bundle (that device's
  identity did not change).
- Why: a reset runs on a device without keys, which learns only the
  immediately previous key from the directory, so after two resets the
  requester cannot recognise rows written under older keys and drew its own
  messages as incoming. The answerer accepted every reset and knows the
  whole chain. No new power: a row's author key is already the answerer's
  choice, and the page is accepted only from a signer the requester trusts
  for it.

`HISTORY_PAGE_SIZE` is 200 (chosen, not measured).

## Invariants

- One `before` cursor pages across segments because a Delivery Service
  message id is one counter over every group journal
  (`services/ds/migrations/0001_init.sql`). If that changes, the request
  needs a segment field.
- Paging by the oldest id of each page serves every surviving row exactly
  once (property test).
- No served row is a re-send of another served row (property test).
- A row author changes only from a retired key of the requester to its
  current key, and the order of the retired keys does not matter (property
  test).
- Pure: no clock, no I/O, no secret.

## Not here

Who may answer (the reset accepted and sealed, the answerer's role) stays
with the clients' `answerAllowed`; the requester's next `before` (the
oldest id it filed) stays with their `nextStep`.
