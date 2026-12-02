// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The twelve preset backgrounds (UX `docs/ux/call-backgrounds.md` section 5,
 * ADR-0089 amendment of 2026-12-01): pictures that ship with Lakko, drawn
 * exactly like an own photo. Only where the picture comes from differs.
 *
 * The files live once, in the repository's `assets/call-backgrounds/`
 * (`<id>.jpg` at 1672 x 941 and `<id>-thumb.jpg` at 320 x 180), shared with
 * the iOS and Android builds. Vite takes them from there through the glob
 * below: in a build they are emitted as hashed files under `assets/` (kept out
 * of the service worker's precache by `scripts/build-sw.mjs`, so a cold
 * install does not download 4 MB of pictures nobody may ever pick), on the
 * dev server they are served from the repository (`server.fs.allow` in
 * `vite.config.ts`). Nothing is copied into this app's tree.
 *
 * The id list and its order come from the core (`backgroundPresetIds`), so
 * no id is written down here.
 */

import { wasmSync } from "../wasm";

const files = import.meta.glob<string>("../../../../assets/call-backgrounds/*.jpg", {
  query: "?url",
  import: "default",
  eager: true,
});

/** The file's name without its directory and `.jpg`. */
function baseName(path: string): string {
  const last = path.slice(path.lastIndexOf("/") + 1);
  return last.endsWith(".jpg") ? last.slice(0, -4) : last;
}

const urlByName = new Map<string, string>(
  Object.entries(files).map(([path, url]) => [baseName(path), url]),
);

/** The preset ids in picker order, from the core; empty when the core is not
 *  loaded (the app loads it at start). */
export function presetIds(): readonly string[] {
  try {
    return wasmSync().backgroundPresetIds();
  } catch {
    return [];
  }
}

/** Whether `id` names a preset. */
export function isPresetId(id: string): boolean {
  return presetIds().includes(id);
}

/** The URL of preset `id`'s full picture, or `undefined` when the build
 *  carries none. */
export function presetPictureUrl(id: string): string | undefined {
  return urlByName.get(id);
}

/** The URL of preset `id`'s small picture for the grid tile. */
export function presetThumbUrl(id: string): string | undefined {
  return urlByName.get(`${id}-thumb`);
}

/** Every bundled file name (tests: the build carries each preset). */
export function bundledPresetFiles(): readonly string[] {
  return [...urlByName.keys()].sort();
}

/**
 * Preset `id`'s full picture decoded, or `null` when it is not a preset or
 * cannot be loaded (the caller then draws a blur, never the camera).
 * Browser-bound (`fetch`, `createImageBitmap`).
 */
export async function loadPresetBitmap(id: string): Promise<ImageBitmap | null> {
  if (!isPresetId(id)) return null;
  const url = presetPictureUrl(id);
  if (url === undefined) return null;
  try {
    const response = await fetch(url);
    if (!response.ok) return null;
    return await createImageBitmap(await response.blob());
  } catch {
    return null;
  }
}
