// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * What the camera background keeps on this device (ADR-0089 section 5):
 * the stored choice (read through the shared Rust rule), the own photos
 * (at most twelve, sealed under the device key, wiped with the account), and
 * the strip built from them.
 */

import { afterEach, beforeAll, beforeEach, describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import init from "../../wasm/lakko_ffi_wasm";
import { WebDeviceCipher } from "../auth/device-cipher";
import { resetAccountStoreGateForTests, sealAccountStoresForWipe } from "../auth/account-store-gate";
import { FakeIndexedDb, MemoryStorage } from "../test/fake-storage";
import { wasmSync } from "../wasm";
import {
  backgroundChoice,
  backgroundStorageKey,
  bindBackgroundChoiceAccount,
  choiceForCall,
  clearBackgroundChoice,
  onBackgroundChoiceChange,
  readBackgroundChoice,
  resetBackgroundChoiceForTest,
  setBackgroundChoice,
  setPicturesAllowedForTest,
} from "./background-choice";
import {
  BackgroundPhotoStore,
  MAX_BACKGROUND_PHOTOS,
  deleteBackgroundPhotos,
  newPhotoId,
  photosToEvict,
  scaledPhotoSize,
} from "./background-photos";
import {
  FALLBACK_ROW_LEN,
  hasMore,
  isSelectedItem,
  nextGridIndex,
  openSheetOrder,
  pickerItems,
  pickerRowLen,
  shownItems,
} from "./background-picker";
import { bundledPresetFiles, presetIds, presetPictureUrl, presetThumbUrl } from "./background-presets";
import { backgroundPath, backgroundPicturesAllowed, isPhone } from "./background-support";

beforeAll(async () => {
  const wasmPath = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await init({ module_or_path: readFileSync(wasmPath) });
});

describe("the stored choice", () => {
  const ACCT = "QUNDVA==";
  const store = (value: string | null, account = ACCT): MemoryStorage => {
    const s = new MemoryStorage();
    if (value !== null) s.setItem(backgroundStorageKey(account), value);
    return s;
  };

  it("nothing stored, or nobody signed in, is none", () => {
    expect(readBackgroundChoice(ACCT, store(null))).toEqual({ kind: "none" });
    expect(readBackgroundChoice(ACCT, null)).toEqual({ kind: "none" });
    expect(readBackgroundChoice(null, store("blur"))).toEqual({ kind: "none" });
  });

  it("reads every valid choice through the Rust rule", () => {
    expect(readBackgroundChoice(ACCT, store("none"))).toEqual({ kind: "none" });
    expect(readBackgroundChoice(ACCT, store(""))).toEqual({ kind: "none" });
    expect(readBackgroundChoice(ACCT, store("blur"))).toEqual({ kind: "blur", strong: false });
    expect(readBackgroundChoice(ACCT, store("strong-blur"))).toEqual({ kind: "blur", strong: true });
    expect(readBackgroundChoice(ACCT, store("builtin:beach"))).toEqual({ kind: "preset", id: "beach" });
    expect(readBackgroundChoice(ACCT, store("photo:a1B2_c-3"))).toEqual({ kind: "photo", id: "a1B2_c-3" });
  });

  it("an unreadable value, or a picture that is no longer a preset, is blur", () => {
    for (const bad of ["photo:../etc", "builtin:nowhere", "builtin:dawn", "blurry", "photo:", "{json}", "builtin:"]) {
      expect(readBackgroundChoice(ACCT, store(bad)), bad).toEqual({ kind: "blur", strong: false });
    }
  });

  it("is filed per account: another account's choice is not read", () => {
    expect(readBackgroundChoice("T1RIRVI=", store("strong-blur"))).toEqual({ kind: "none" });
  });

  it("a storage that throws reads as none", () => {
    const broken = {
      getItem: (): string => {
        throw new Error("denied");
      },
      setItem: (): void => undefined,
      removeItem: (): void => undefined,
    };
    expect(readBackgroundChoice(ACCT, broken)).toEqual({ kind: "none" });
  });

  it("without the core loaded, anything but none reads as blur", () => {
    const failing = (): string => {
      throw new Error("not loaded");
    };
    const fallback = (stored: string): string => {
      try {
        return failing();
      } catch {
        return stored.trim() === "" || stored.trim() === "none" ? "none" : "blur";
      }
    };
    expect(readBackgroundChoice(ACCT, store("builtin:beach"), fallback)).toEqual({ kind: "blur", strong: false });
  });

  it("a selected photo whose file is missing or unreadable is blur at call time", () => {
    expect(choiceForCall({ kind: "photo", id: "x" }, false)).toEqual({ kind: "blur", strong: false });
    expect(choiceForCall({ kind: "photo", id: "x" }, true)).toEqual({ kind: "photo", id: "x" });
    expect(choiceForCall({ kind: "preset", id: "beach" }, false)).toEqual({ kind: "preset", id: "beach" });
  });

  it("a set is stored under the account, remembered and told, also when picked again", () => {
    resetBackgroundChoiceForTest();
    const s = new MemoryStorage();
    bindBackgroundChoiceAccount(ACCT, s);
    const heard: string[] = [];
    const off = onBackgroundChoiceChange((c) => heard.push(c.kind));
    setBackgroundChoice({ kind: "preset", id: "lake" }, s);
    setBackgroundChoice({ kind: "preset", id: "lake" }, s);
    expect(s.getItem(backgroundStorageKey(ACCT))).toBe("builtin:lake");
    expect(backgroundChoice()).toEqual({ kind: "preset", id: "lake" });
    expect(heard).toEqual(["preset", "preset"]);
    off();
    resetBackgroundChoiceForTest();
  });

  it("switching accounts reads the other account's choice and tells the subscribers", () => {
    resetBackgroundChoiceForTest();
    const s = new MemoryStorage();
    s.setItem(backgroundStorageKey("T1RIRVI="), "strong-blur");
    bindBackgroundChoiceAccount(ACCT, s);
    setBackgroundChoice({ kind: "blur", strong: false }, s);
    const heard: string[] = [];
    const off = onBackgroundChoiceChange((c) => heard.push(JSON.stringify(c)));
    bindBackgroundChoiceAccount("T1RIRVI=", s);
    expect(backgroundChoice()).toEqual({ kind: "blur", strong: true });
    bindBackgroundChoiceAccount(null, s);
    expect(backgroundChoice()).toEqual({ kind: "none" });
    expect(heard).toEqual([JSON.stringify({ kind: "blur", strong: true }), JSON.stringify({ kind: "none" })]);
    off();
    resetBackgroundChoiceForTest();
  });

  it("nobody signed in: held for the page, written nowhere", () => {
    resetBackgroundChoiceForTest();
    const s = new MemoryStorage();
    setBackgroundChoice({ kind: "blur", strong: true }, s);
    expect(backgroundChoice()).toEqual({ kind: "blur", strong: true });
    expect(s.length).toBe(0);
    resetBackgroundChoiceForTest();
  });

  it("a sealed account's choice is not written", () => {
    resetBackgroundChoiceForTest();
    resetAccountStoreGateForTests();
    const s = new MemoryStorage();
    bindBackgroundChoiceAccount("U0VBTEVE", s);
    sealAccountStoresForWipe(["U0VBTEVE"]);
    setBackgroundChoice({ kind: "blur", strong: false }, s);
    expect(s.getItem(backgroundStorageKey("U0VBTEVE"))).toBeNull();
    resetAccountStoreGateForTests();
    resetBackgroundChoiceForTest();
  });

  it("Forget device removes the account's choice and nobody else's", () => {
    const s = store("blur");
    s.setItem(backgroundStorageKey("T1RIRVI="), "none");
    clearBackgroundChoice(ACCT, s);
    expect(s.getItem(backgroundStorageKey(ACCT))).toBeNull();
    expect(s.getItem(backgroundStorageKey("T1RIRVI="))).toBe("none");
  });
});

describe("the twelve-photo limit", () => {
  const entries = (n: number): { id: string; addedAt: number }[] =>
    Array.from({ length: n }, (_, i) => ({ id: `p${i}`, addedAt: 100 + i }));

  it("nothing goes below twelve", () => {
    expect(photosToEvict(entries(11), null)).toEqual([]);
  });

  it("a thirteenth removes the oldest one", () => {
    expect(photosToEvict(entries(12), null)).toEqual(["p0"]);
  });

  it("a thirteenth removes the oldest one that is not selected", () => {
    expect(photosToEvict(entries(12), "p0")).toEqual(["p1"]);
  });

  it("the limit is twelve", () => {
    expect(MAX_BACKGROUND_PHOTOS).toBe(12);
  });

  it("a photo id passes the shared rule", () => {
    const id = newPhotoId();
    expect(wasmSync().backgroundIsPhotoId(id)).toBe(true);
  });

  it("a big picture is scaled to 1920 on its longer side, a small one kept", () => {
    expect(scaledPhotoSize(4000, 3000)).toEqual({ width: 1920, height: 1440 });
    expect(scaledPhotoSize(1080, 2400)).toEqual({ width: 864, height: 1920 });
    expect(scaledPhotoSize(800, 600)).toEqual({ width: 800, height: 600 });
  });
});

describe("the photo store", () => {
  let idb: FakeIndexedDb;
  beforeEach(() => {
    idb = new FakeIndexedDb();
    (globalThis as Record<string, unknown>)["indexedDB"] = idb;
    resetAccountStoreGateForTests();
  });
  afterEach(() => {
    delete (globalThis as Record<string, unknown>)["indexedDB"];
    resetAccountStoreGateForTests();
  });

  async function cipher(): Promise<WebDeviceCipher> {
    const key = await crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    return new WebDeviceCipher(key);
  }

  it("keeps twelve, never the selected one out, newest first, sealed", async () => {
    const key = await cipher();
    let now = 1000;
    const store = new BackgroundPhotoStore("ACCT", () => Promise.resolve(key), () => (now += 1));
    const ids: string[] = [];
    for (let i = 0; i < 12; i++) ids.push((await store.add(new Uint8Array([i, 1, 2, 3]), null)).id);
    const oldest = ids[0] as string;
    const added = await store.add(new Uint8Array([99]), oldest);
    expect(added.evicted).toEqual([ids[1]]);
    const list = await store.list();
    expect(list).toHaveLength(12);
    expect(list[0]?.id).toBe(added.id);
    expect(list.map((p) => p.id)).toContain(oldest);
    expect(list.map((p) => p.id)).not.toContain(ids[1]);
    expect(await store.get(added.id)).toEqual(new Uint8Array([99]));
    // On disk the picture is sealed: the stored bytes are not the picture.
    const rows = [...(idb.dbs.get("lakko-call-backgrounds")?.stores.get("photos")?.rows.values() ?? [])].map(
      (r) => r.value as { ciphertext: Uint8Array },
    );
    expect(rows).toHaveLength(12);
    expect(rows.every((r) => r.ciphertext.length >= 12 + 16)).toBe(true);
  });

  it("a missing photo reads as nothing", async () => {
    const key = await cipher();
    const store = new BackgroundPhotoStore("ACCT", () => Promise.resolve(key));
    expect(await store.get("nope")).toBeNull();
  });

  it("the wipe removes this account's photos and nobody else's", async () => {
    const key = await cipher();
    const a = new BackgroundPhotoStore("AAA", () => Promise.resolve(key));
    const b = new BackgroundPhotoStore("BBB", () => Promise.resolve(key));
    await a.add(new Uint8Array([1]), null);
    await a.add(new Uint8Array([2]), null);
    const kept = await b.add(new Uint8Array([3]), null);
    await deleteBackgroundPhotos("AAA");
    expect(await a.list()).toEqual([]);
    expect((await b.list()).map((p) => p.id)).toEqual([kept.id]);
  });

  it("a sealed account takes no photo", async () => {
    const key = await cipher();
    const store = new BackgroundPhotoStore("SEALED", () => Promise.resolve(key));
    sealAccountStoresForWipe(["SEALED"]);
    await expect(store.add(new Uint8Array([1]), null)).rejects.toThrow();
    expect(await store.list()).toEqual([]);
  });
});

describe("the presets", () => {
  it("the core names twelve, and the build carries a picture and a thumbnail of each", () => {
    const ids = presetIds();
    expect(ids).toHaveLength(12);
    for (const id of ids) {
      expect(presetPictureUrl(id), id).toBeTypeOf("string");
      expect(presetThumbUrl(id), id).toBeTypeOf("string");
    }
    expect(bundledPresetFiles()).toEqual(ids.flatMap((id) => [id, `${id}-thumb`]).sort());
  });
});

describe("the grid", () => {
  const photos = [
    { id: "new", addedAt: 2 },
    { id: "old", addedAt: 1 },
  ];
  const keys = (selected: Parameters<typeof pickerItems>[0]): string[] =>
    pickerItems(selected, photos).map((i) => i.key);

  it("None, Blur, Strong blur, the presets, own photos newest first, then Add photo", () => {
    expect(keys({ kind: "none" })).toEqual([
      "none",
      "blur",
      "strong-blur",
      ...presetIds().map((id) => `builtin:${id}`),
      "photo:new",
      "photo:old",
      "add-photo",
    ]);
    expect(keys({ kind: "blur", strong: true })).toEqual(keys({ kind: "none" }));
  });

  it("a selected picture comes fourth, the rest keep their order", () => {
    const ids = presetIds();
    const last = ids[ids.length - 1] as string;
    const preset = keys({ kind: "preset", id: last });
    expect(preset.slice(0, 4)).toEqual(["none", "blur", "strong-blur", `builtin:${last}`]);
    expect(preset).toHaveLength(keys({ kind: "none" }).length);
    const photo = keys({ kind: "photo", id: "old" });
    expect(photo[3]).toBe("photo:old");
    expect(photo.indexOf("photo:new")).toBeLessThan(photo.indexOf("add-photo"));
  });

  it("picking a tile while the sheet is open moves only the selection ring", () => {
    const order = openSheetOrder({ kind: "none" });
    const before = order(photos).map((i) => i.key);
    // The person picks the last preset, then an own photo.
    const ids = presetIds();
    for (const picked of [
      { kind: "preset", id: ids[ids.length - 1] as string },
      { kind: "photo", id: "old" },
    ] as const) {
      const items = order(photos);
      expect(items.map((i) => i.key)).toEqual(before);
      expect(items.filter((i) => isSelectedItem(i, picked))).toHaveLength(1);
    }
    // The next time the sheet opens, the stored picture comes fourth.
    expect(openSheetOrder({ kind: "photo", id: "old" })(photos)[3]?.key).toBe("photo:old");
  });

  it("while open, a removed photo leaves its place and an added one comes after the presets", () => {
    const opened = { kind: "preset", id: presetIds()[5] as string } as const;
    const order = openSheetOrder(opened);
    const before = order(photos).map((i) => i.key);
    expect(before[3]).toBe(`builtin:${opened.id}`);
    const removed = order([{ id: "old", addedAt: 1 }]).map((i) => i.key);
    expect(removed).toEqual(before.filter((k) => k !== "photo:new"));
    const added = order([{ id: "newest", addedAt: 3 }, ...photos]).map((i) => i.key);
    const lastPreset = added.lastIndexOf(added.filter((k) => k.startsWith("builtin:")).at(-1) as string);
    expect(added[3]).toBe(`builtin:${opened.id}`);
    expect(added[lastPreset + 1]).toBe("photo:newest");
    expect(added.filter((k) => k !== "photo:newest")).toEqual(before);
  });

  it("exactly one tile is selected", () => {
    const items = pickerItems({ kind: "preset", id: "beach" }, []);
    expect(items.filter((i) => isSelectedItem(i, { kind: "preset", id: "beach" }))).toHaveLength(1);
    expect(items.filter((i) => isSelectedItem(i, { kind: "none" }))).toHaveLength(1);
  });

  it("collapsed shows one row of six; More only when there is more", () => {
    const rowLen = pickerRowLen();
    expect(rowLen).toBe(6);
    const items = pickerItems({ kind: "none" }, []);
    expect(shownItems(items, false, rowLen)).toHaveLength(6);
    expect(shownItems(items, true, rowLen)).toHaveLength(items.length);
    expect(hasMore(items.length, rowLen)).toBe(true);
    expect(hasMore(6, rowLen)).toBe(false);
  });

  it("without the core, the three fixed tiles and Add photo, six to a row", () => {
    const failing = (): string[] => {
      throw new Error("not loaded");
    };
    expect(pickerItems({ kind: "none" }, photos, true, failing).map((i) => i.key)).toEqual([
      "none",
      "blur",
      "strong-blur",
      "add-photo",
    ]);
    expect(pickerRowLen(() => {
      throw new Error("not loaded");
    })).toBe(FALLBACK_ROW_LEN);
  });

  it("arrow keys move in reading order and by a row, mirrored right to left", () => {
    // 15 tiles, six to a row: rows 0-5, 6-11, 12-14.
    expect(nextGridIndex(0, "ArrowRight", 15, 6)).toBe(1);
    expect(nextGridIndex(5, "ArrowRight", 15, 6)).toBe(6);
    expect(nextGridIndex(14, "ArrowRight", 15, 6)).toBe(14);
    expect(nextGridIndex(0, "ArrowLeft", 15, 6)).toBe(0);
    expect(nextGridIndex(2, "ArrowLeft", 15, 6, true)).toBe(3);
    expect(nextGridIndex(2, "ArrowDown", 15, 6)).toBe(8);
    expect(nextGridIndex(10, "ArrowDown", 15, 6)).toBe(14);
    expect(nextGridIndex(13, "ArrowDown", 15, 6)).toBeNull();
    expect(nextGridIndex(8, "ArrowUp", 15, 6)).toBe(2);
    expect(nextGridIndex(2, "ArrowUp", 15, 6)).toBeNull();
    expect(nextGridIndex(2, "End", 15, 6)).toBe(14);
    expect(nextGridIndex(2, "Home", 15, 6)).toBe(0);
    expect(nextGridIndex(2, "Enter", 15, 6)).toBeNull();
    // The collapsed row: down goes nowhere.
    expect(nextGridIndex(2, "ArrowDown", 6, 6)).toBeNull();
  });
});

describe("phones offer no picture backgrounds (maintainer 2026-12-01)", () => {
  it("a phone: the browser says so, or a finger on a screen under 600 px", () => {
    // Chrome on an Android phone.
    expect(isPhone({ uaMobile: true, coarsePointer: true, shortSidePx: 412 })).toBe(true);
    // Safari on an iPhone (no userAgentData).
    expect(isPhone({ uaMobile: null, coarsePointer: true, shortSidePx: 390 })).toBe(true);
    // A phone asking for the desktop site still has a finger and a small screen.
    expect(isPhone({ uaMobile: false, coarsePointer: true, shortSidePx: 390 })).toBe(true);
    // Tablets: a finger on a bigger screen.
    expect(isPhone({ uaMobile: false, coarsePointer: true, shortSidePx: 800 })).toBe(false);
    expect(isPhone({ uaMobile: null, coarsePointer: true, shortSidePx: 744 })).toBe(false);
    // A computer, the desktop app: a mouse or a trackpad.
    expect(isPhone({ uaMobile: false, coarsePointer: false, shortSidePx: 900 })).toBe(false);
    expect(isPhone({ uaMobile: null, coarsePointer: false, shortSidePx: 400 })).toBe(false);
    expect(isPhone({ uaMobile: null, coarsePointer: true, shortSidePx: null })).toBe(false);
    expect(backgroundPicturesAllowed({ uaMobile: null, coarsePointer: true, shortSidePx: 390 })).toBe(false);
  });

  it("on a phone the grid is None, Blur, Strong blur, nothing more", () => {
    const items = pickerItems({ kind: "preset", id: "beach" }, [{ id: "p", addedAt: 1 }], false);
    expect(items.map((i) => i.key)).toEqual(["none", "blur", "strong-blur"]);
    expect(hasMore(items.length, pickerRowLen())).toBe(false);
  });

  it("on a phone a stored picture reads as Blur, and a picture cannot be set", () => {
    resetBackgroundChoiceForTest();
    setPicturesAllowedForTest(() => false);
    const s = new MemoryStorage();
    s.setItem(backgroundStorageKey("QUNDVA=="), "builtin:beach");
    bindBackgroundChoiceAccount("QUNDVA==", s);
    expect(backgroundChoice()).toEqual({ kind: "blur", strong: false });
    // The stored value is left as it is.
    expect(s.getItem(backgroundStorageKey("QUNDVA=="))).toBe("builtin:beach");
    setBackgroundChoice({ kind: "photo", id: "abc" }, s);
    expect(backgroundChoice()).toEqual({ kind: "blur", strong: false });
    setBackgroundChoice({ kind: "blur", strong: true }, s);
    expect(backgroundChoice()).toEqual({ kind: "blur", strong: true });
    resetBackgroundChoiceForTest();
  });
});

describe("which way a browser runs a background", () => {
  const all = { wasmSimd: true, webgl2: true, frameStreams: true, canvasCapture: true };
  it("frame streams first, then the canvas, else none", () => {
    expect(backgroundPath(all)).toBe("frames");
    expect(backgroundPath({ ...all, frameStreams: false })).toBe("canvas");
    expect(backgroundPath({ ...all, frameStreams: false, canvasCapture: false })).toBeNull();
    expect(backgroundPath({ ...all, wasmSimd: false })).toBeNull();
    expect(backgroundPath({ ...all, webgl2: false })).toBeNull();
  });
});
