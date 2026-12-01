// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * `docs/ux/call-links.md` section 3.1 — per conversation and link only the
 * earliest `call ended` message is kept; later ones change nothing.
 */
import { describe, expect, it } from "vitest";

import { callEndsFromStored, NO_CALL_ENDS, withCallEnd } from "./call-ended-store";

const LINK = "AbCd_12-";
const at = (iso: string, messageId: number) => ({ messageId, createdAt: iso });

describe("withCallEnd", () => {
  it("keeps the first message of a link", () => {
    const s = withCallEnd(NO_CALL_ENDS, LINK, at("2026-12-01T10:00:00Z", 5));
    expect(s[LINK]).toEqual(at("2026-12-01T10:00:00Z", 5));
  });

  it("the earliest decides, in either arrival order", () => {
    const early = at("2026-12-01T10:00:00Z", 9);
    const late = at("2026-12-01T10:00:07Z", 8);
    const a = withCallEnd(withCallEnd(NO_CALL_ENDS, LINK, early), LINK, late);
    const b = withCallEnd(withCallEnd(NO_CALL_ENDS, LINK, late), LINK, early);
    expect(a[LINK]).toEqual(early);
    expect(b[LINK]).toEqual(early);
  });

  it("a later or repeated message returns the same state", () => {
    const s = withCallEnd(NO_CALL_ENDS, LINK, at("2026-12-01T10:00:00Z", 5));
    expect(withCallEnd(s, LINK, at("2026-12-01T11:00:00Z", 6))).toBe(s);
    expect(withCallEnd(s, LINK, at("2026-12-01T10:00:00Z", 5))).toBe(s);
  });

  it("a tie on the time goes to the lower message id", () => {
    const s = withCallEnd(NO_CALL_ENDS, LINK, at("2026-12-01T10:00:00Z", 7));
    expect(withCallEnd(s, LINK, at("2026-12-01T10:00:00Z", 3))[LINK]?.messageId).toBe(3);
  });

  it("files nothing for a malformed link id or time", () => {
    expect(withCallEnd(NO_CALL_ENDS, "short", at("2026-12-01T10:00:00Z", 1))).toBe(NO_CALL_ENDS);
    expect(withCallEnd(NO_CALL_ENDS, "AbCd_12-x", at("2026-12-01T10:00:00Z", 1))).toBe(NO_CALL_ENDS);
    expect(withCallEnd(NO_CALL_ENDS, LINK, at("not a time", 1))).toBe(NO_CALL_ENDS);
  });

  it("links are kept apart", () => {
    const s = withCallEnd(withCallEnd(NO_CALL_ENDS, LINK, at("2026-12-01T10:00:00Z", 1)), "ZZZZzzzz", at("2026-12-01T09:00:00Z", 2));
    expect(Object.keys(s).sort()).toEqual([LINK, "ZZZZzzzz"].sort());
  });
});

describe("callEndsFromStored", () => {
  it("reads a stored row and leaves out anything not shaped like one", () => {
    const s = callEndsFromStored({
      [LINK]: at("2026-12-01T10:00:00Z", 5),
      bad: at("2026-12-01T10:00:00Z", 5),
      ZZZZzzzz: { messageId: "5", createdAt: "x" },
    });
    expect(s).toEqual({ [LINK]: at("2026-12-01T10:00:00Z", 5) });
    expect(callEndsFromStored(null)).toEqual({});
    expect(callEndsFromStored([1, 2])).toEqual({});
  });
});
