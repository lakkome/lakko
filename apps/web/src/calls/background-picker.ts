// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The `Background` grid of the call's Settings sheet (UX
 * `docs/ux/call-backgrounds.md` section 2.1), as plain data so a test can
 * reach it: which tiles it shows in which order, which one is selected, how
 * many the collapsed grid shows, and where the arrow keys move.
 *
 * The order is the core's one rule (`backgroundPickerTiles`): None, Blur,
 * Strong blur, the presets, the own photos newest first, Add photo, with a
 * selected picture moved to the fourth tile. Nothing here re-derives it.
 * On a phone (`backgroundPicturesAllowed`) only the three fixed tiles are
 * offered: no presets, no own photos, no Add photo, so no `More` either.
 */

import { wasmSync } from "../wasm";
import { decodeChoice, encodeChoice, type BackgroundChoice } from "./background-choice";
import type { PhotoEntry } from "./background-photos";

export type PickerItem =
  | { readonly kind: "choice"; readonly choice: BackgroundChoice; readonly key: string }
  | { readonly kind: "add"; readonly key: "add-photo" };

/** The core's tile list for a selection and the own photo ids, newest
 *  first: `none`, `blur`, `strong-blur`, `builtin:<id>`, `photo:<id>`,
 *  `add-photo`. */
export type TileRule = (selected: string, ownPhotoIds: string[]) => string[];

/** Tiles per row, and tiles in the collapsed grid. */
export type RowLenRule = () => number;

function coreTiles(selected: string, ownPhotoIds: string[]): string[] {
  return wasmSync().backgroundPickerTiles(selected, ownPhotoIds);
}

function coreRowLen(): number {
  return wasmSync().backgroundPickerRowLen();
}

/** Six, the UX's row; what the grid falls back to when the core cannot be
 *  asked (the app loads it at start). */
export const FALLBACK_ROW_LEN = 6;

/** Tiles per row, from the core. */
export function pickerRowLen(rule: RowLenRule = coreRowLen): number {
  try {
    const n = rule();
    return Number.isInteger(n) && n > 0 ? n : FALLBACK_ROW_LEN;
  } catch {
    return FALLBACK_ROW_LEN;
  }
}

/** The three tiles every device offers, phones included. */
const FIXED_TILES = new Set(["none", "blur", "strong-blur"]);

/**
 * The grid's tiles in order for `selected` and `photos` (newest first, as the
 * photo store lists them). When the core cannot be asked, the three fixed
 * tiles and Add photo, so the sheet still offers a way to hide the room.
 * With `picturesAllowed` false (a phone), the three fixed tiles only.
 */
export function pickerItems(
  selected: BackgroundChoice,
  photos: readonly PhotoEntry[],
  picturesAllowed = true,
  rule: TileRule = coreTiles,
): PickerItem[] {
  let tiles: string[];
  try {
    tiles = rule(
      encodeChoice(selected),
      photos.map((p) => p.id),
    );
  } catch {
    tiles = ["none", "blur", "strong-blur", "add-photo"];
  }
  if (!picturesAllowed) tiles = tiles.filter((tile) => FIXED_TILES.has(tile));
  const out: PickerItem[] = [];
  for (const tile of tiles) {
    if (tile === "add-photo") {
      out.push({ kind: "add", key: "add-photo" });
      continue;
    }
    const choice = decodeChoice(tile);
    // `decodeChoice` reads anything it does not know as blur; a tile the
    // core never gives would then repeat Blur, so it is left out.
    if (encodeChoice(choice) !== tile) continue;
    out.push({ kind: "choice", choice, key: tile });
  }
  return out;
}

/**
 * The grid's order for one open Settings sheet (maintainer, 2026-12-01): the
 * order follows the choice stored when the sheet opened, never a selection
 * made inside it, so picking a tile only moves the selection ring and the
 * picked picture comes fourth the next time the sheet opens. The own photos
 * still follow the store while the sheet is open: a removed photo leaves its
 * place and the rest close up; a newly added photo appears where the core puts
 * the newest one, right after the presets (behind a picture that was selected
 * when the sheet opened, which stays fourth).
 */
export function openSheetOrder(
  openedWith: BackgroundChoice,
  picturesAllowed = true,
  rule: TileRule = coreTiles,
): (photos: readonly PhotoEntry[]) => PickerItem[] {
  return (photos) => pickerItems(openedWith, photos, picturesAllowed, rule);
}

/** The tiles shown: the first row while collapsed, all of them expanded. */
export function shownItems<T>(items: readonly T[], expanded: boolean, rowLen: number): readonly T[] {
  return expanded ? items : items.slice(0, rowLen);
}

/** Whether the grid has more tiles than one row, so `More` is offered. */
export function hasMore(count: number, rowLen: number): boolean {
  return count > rowLen;
}

/** Whether `item` is the selected tile. */
export function isSelectedItem(item: PickerItem, selected: BackgroundChoice): boolean {
  return item.kind === "choice" && item.key === encodeChoice(selected);
}

/** The id of the selected own photo, or `null`. */
export function selectedPhotoId(selected: BackgroundChoice): string | null {
  return selected.kind === "photo" ? selected.id : null;
}

/**
 * Where focus moves in a grid of `count` tiles, `rowLen` to a row, on `key`:
 * left and right through the tiles in reading order (mirrored right to left),
 * up and down by a row, Home and End to its ends. Down from a tile with no
 * tile under it goes to the last tile when there is a row below; `null` when
 * the key does not move focus.
 */
export function nextGridIndex(
  current: number,
  key: string,
  count: number,
  rowLen: number,
  rtl = false,
): number | null {
  if (count <= 0) return null;
  const row = Math.max(1, rowLen);
  const forward = rtl ? "ArrowLeft" : "ArrowRight";
  const back = rtl ? "ArrowRight" : "ArrowLeft";
  if (key === forward) return Math.min(count - 1, current + 1);
  if (key === back) return Math.max(0, current - 1);
  if (key === "ArrowUp") return current - row >= 0 ? current - row : null;
  if (key === "ArrowDown") {
    if (current + row < count) return current + row;
    return Math.floor(current / row) < Math.floor((count - 1) / row) ? count - 1 : null;
  }
  if (key === "Home") return 0;
  if (key === "End") return count - 1;
  return null;
}
