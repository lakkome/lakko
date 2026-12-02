// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Chat backgrounds (`docs/ux/settings.md` section 7.2): the ONE place the six
 * built-in backgrounds are defined, as concrete colour stops and pattern
 * parameters. iOS and Android draw the same values (they are copied into
 * their own code from this table; keep the three in step).
 *
 * Every built-in has a light and a dark variant that follows the theme. The
 * patterns are drawn on the theme's plain chat colour at low contrast so
 * bubbles stay readable; the gradients are soft. A person's own photo gets a
 * scrim, dark in dark mode and light in light mode, so text contrast holds.
 *
 * The choice is per device, like the theme: `localStorage` holds which one,
 * and a photo lives in IndexedDB behind the account store gate
 * (`chat-background-store.ts`).
 */
import type { JSX } from "solid-js";

export type BuiltInBackground = "dots" | "waves" | "grid" | "dawn" | "dusk" | "sea";
export type ChatBackgroundId = "none" | BuiltInBackground | "photo";

export const BUILT_IN_BACKGROUNDS: readonly BuiltInBackground[] = ["dots", "waves", "grid", "dawn", "dusk", "sea"];

/** One gradient stop: a colour and its position in percent. */
export interface Stop {
  readonly color: string;
  readonly at: number;
}

export type BackgroundDef =
  | {
      readonly kind: "pattern";
      /** `dots`: a dot of `size` px radius every `tile` px.
       *  `grid`: lines of `size` px every `tile` px.
       *  `waves`: one wave of `size` px stroke per `tile` x `tile / 2` px
       *  tile, path `M0 h/2 Q w/4 h/6 w/2 h/2 T w h/2` (h = tile / 2). */
      readonly pattern: "dots" | "grid" | "waves";
      readonly tile: number;
      readonly size: number;
      /** The plain chat colour under the pattern (the theme's `--surface-bg`). */
      readonly base: { readonly light: string; readonly dark: string };
      readonly ink: { readonly light: string; readonly dark: string };
    }
  | {
      readonly kind: "gradient";
      /** CSS angle convention: 0 = to top, 90 = to the right, 180 = to bottom. */
      readonly angle: number;
      readonly light: readonly Stop[];
      readonly dark: readonly Stop[];
    };

const BASE = { light: "#f6f7fb", dark: "#0f1220" } as const;

/** The six built-ins. Chosen values, not measured. */
export const BACKGROUNDS: Readonly<Record<BuiltInBackground, BackgroundDef>> = {
  dots: {
    kind: "pattern",
    pattern: "dots",
    tile: 18,
    size: 1.6,
    base: BASE,
    ink: { light: "rgba(55, 48, 163, 0.10)", dark: "rgba(165, 180, 252, 0.10)" },
  },
  waves: {
    kind: "pattern",
    pattern: "waves",
    tile: 48,
    size: 1.5,
    base: BASE,
    ink: { light: "rgba(55, 48, 163, 0.08)", dark: "rgba(165, 180, 252, 0.09)" },
  },
  grid: {
    kind: "pattern",
    pattern: "grid",
    tile: 24,
    size: 1,
    base: BASE,
    ink: { light: "rgba(55, 48, 163, 0.07)", dark: "rgba(165, 180, 252, 0.08)" },
  },
  dawn: {
    kind: "gradient",
    angle: 160,
    light: [
      { color: "#fde8dc", at: 0 },
      { color: "#f4e9fb", at: 55 },
      { color: "#e3e9ff", at: 100 },
    ],
    dark: [
      { color: "#2e1d27", at: 0 },
      { color: "#251d38", at: 55 },
      { color: "#161b33", at: 100 },
    ],
  },
  dusk: {
    kind: "gradient",
    angle: 160,
    light: [
      { color: "#ece6ff", at: 0 },
      { color: "#ffe0ec", at: 100 },
    ],
    dark: [
      { color: "#1f1836", at: 0 },
      { color: "#331a2c", at: 100 },
    ],
  },
  sea: {
    kind: "gradient",
    angle: 160,
    light: [
      { color: "#e0f5f7", at: 0 },
      { color: "#e3ecff", at: 100 },
    ],
    dark: [
      { color: "#0d2830", at: 0 },
      { color: "#111d3a", at: 100 },
    ],
  },
};

/** The scrim over a photo in dark mode. */
export const PHOTO_DARK_SCRIM = "rgba(0, 0, 0, 0.45)";
/** The scrim over a photo in light mode, so names and bubbles stay readable
 *  on a bright photo. */
export const PHOTO_LIGHT_SCRIM = "rgba(255, 255, 255, 0.35)";

function svgUrl(svg: string): string {
  return `url("data:image/svg+xml,${encodeURIComponent(svg)}")`;
}

function patternImage(def: Extract<BackgroundDef, { kind: "pattern" }>, ink: string): string {
  const t = def.tile;
  if (def.pattern === "dots") {
    const c = t / 2;
    return svgUrl(`<svg xmlns="http://www.w3.org/2000/svg" width="${t}" height="${t}"><circle cx="${c}" cy="${c}" r="${def.size}" fill="${ink}"/></svg>`);
  }
  if (def.pattern === "grid") {
    return svgUrl(
      `<svg xmlns="http://www.w3.org/2000/svg" width="${t}" height="${t}"><path d="M${t} 0V${t}M0 ${t}H${t}" stroke="${ink}" stroke-width="${def.size}" fill="none"/></svg>`,
    );
  }
  const h = t / 2;
  return svgUrl(
    `<svg xmlns="http://www.w3.org/2000/svg" width="${t}" height="${h}"><path d="M0 ${h / 2} Q${t / 4} ${h / 6} ${t / 2} ${h / 2} T${t} ${h / 2}" stroke="${ink}" stroke-width="${def.size}" fill="none"/></svg>`,
  );
}

function gradient(angle: number, stops: readonly Stop[]): string {
  return `linear-gradient(${angle}deg, ${stops.map((s) => `${s.color} ${s.at}%`).join(", ")})`;
}

/**
 * The inline style that draws `id` in the light or dark variant, or `{}` for
 * None (the theme's plain colour shows). `photoUrl`: an object URL of the
 * person's photo, for `photo`.
 */
export function chatBackgroundStyle(
  id: ChatBackgroundId,
  dark: boolean,
  photoUrl: string | null = null,
): JSX.CSSProperties {
  if (id === "none") return {};
  if (id === "photo") {
    if (photoUrl === null) return {};
    const scrim = dark ? PHOTO_DARK_SCRIM : PHOTO_LIGHT_SCRIM;
    const layers = [`linear-gradient(${scrim}, ${scrim})`, `url("${photoUrl}")`];
    return {
      "background-image": layers.join(", "),
      "background-size": "cover",
      "background-position": "center",
      "background-repeat": "no-repeat",
    };
  }
  const def = BACKGROUNDS[id];
  if (def.kind === "gradient") {
    return { "background-image": gradient(def.angle, dark ? def.dark : def.light) };
  }
  const h = def.pattern === "waves" ? def.tile / 2 : def.tile;
  return {
    "background-color": dark ? def.base.dark : def.base.light,
    "background-image": patternImage(def, dark ? def.ink.dark : def.ink.light),
    "background-size": `${def.tile}px ${h}px`,
    "background-repeat": "repeat",
  };
}
