// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The browser engine adapters against stand-ins of the browser APIs. What a
 * real browser does is NOT reachable here (no browser engine runs in the test
 * project); what is: the mapping of the browser's answers to an engine state,
 * that a pack download starts only through `translate`, and that a detector
 * which would need a download is never created.
 */

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import { beforeAll, describe, expect, it, vi } from "vitest";

import initWasm, * as wasm from "../../wasm/lakko_ffi_wasm";
import {
  browserDetection,
  RECOGNITION_END_GRACE_MS,
  browserTranscription,
  browserTranslation,
  coreDetection,
  layeredDetection,
  transcriptOf,
  translatorTag,
} from "./browser-engines";
import { onCaptureStart, watchCaptures } from "./capture-watch";
import { engineStateOf, permilleOf, type Detection, type DetectionEngine } from "./engines";

beforeAll(async () => {
  const path = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await initWasm({ module_or_path: readFileSync(path) });
});

describe("engine state mapping", () => {
  it("maps the four browser answers and refuses anything else", () => {
    expect(engineStateOf("available")).toBe("ready");
    expect(engineStateOf("downloadable")).toBe("needs-pack");
    expect(engineStateOf("downloading")).toBe("needs-pack");
    expect(engineStateOf("unavailable")).toBe("unavailable");
    expect(engineStateOf("readily")).toBe("unavailable");
    expect(engineStateOf(undefined)).toBe("unavailable");
  });

  it("clamps confidence into thousandths", () => {
    expect(permilleOf(0.95)).toBe(950);
    expect(permilleOf(2)).toBe(1000);
    expect(permilleOf(Number.NaN)).toBe(0);
  });
});

describe("browserTranslation", () => {
  it("is absent without the API", () => {
    expect(browserTranslation(null).present).toBe(false);
  });

  it("asks availability without creating, and creates only to translate", async () => {
    const created: string[] = [];
    const api = {
      availability: () => Promise.resolve("downloadable"),
      create: (o: { sourceLanguage: string; targetLanguage: string; monitor?: (m: { addEventListener: (t: string, l: (e: { loaded: number }) => void) => void }) => void }) => {
        created.push(`${o.sourceLanguage}>${o.targetLanguage}`);
        o.monitor?.({ addEventListener: (_t, l) => l({ loaded: 0.5 }) });
        return Promise.resolve({ translate: (text: string) => Promise.resolve(`[${text}]`) });
      },
    };
    const e = browserTranslation(api as never);
    expect(await e.state("es", "en")).toBe("needs-pack");
    expect(created).toEqual([]);
    const progress: number[] = [];
    expect(await e.translate("es", "en", "hola", { onProgress: (f) => progress.push(f) })).toBe("[hola]");
    expect(created).toEqual(["es>en"]);
    expect(progress).toEqual([0.5]);
    // The translator is reused for the pair.
    await e.translate("es", "en", "adios");
    expect(created).toEqual(["es>en"]);
  });

  it("reports unavailable when the browser throws", async () => {
    const api = { availability: () => Promise.reject(new Error("x")), create: () => Promise.reject(new Error("x")) };
    expect(await browserTranslation(api as never).state("es", "en")).toBe("unavailable");
  });

  it("reports unavailable when the browser never answers, and stops asking", async () => {
    // Seen in a Chromium embedding: availability() never settles.
    let asked = 0;
    const api = {
      availability: () => {
        asked++;
        return new Promise(() => undefined);
      },
      create: () => Promise.reject(new Error("x")),
    };
    const e = browserTranslation(api as never, 20);
    expect(await e.state("es", "en")).toBe("unavailable");
    expect(await e.state("cs", "en")).toBe("unavailable");
    expect(asked).toBe(1);
  });

  it("keeps asking after a refusal, which is an answer", async () => {
    let asked = 0;
    const api = {
      availability: () => {
        asked++;
        return Promise.reject(new Error("x"));
      },
      create: () => Promise.reject(new Error("x")),
    };
    const e = browserTranslation(api as never, 20);
    await e.state("es", "en");
    await e.state("es", "en");
    expect(asked).toBe(2);
  });
});

describe("browserDetection", () => {
  it("answers nothing when the browser never answers, and stops asking", async () => {
    let asked = 0;
    const api = {
      availability: () => {
        asked++;
        return new Promise(() => undefined);
      },
      create: () => Promise.reject(new Error("x")),
    };
    const d = browserDetection(api as never, null, 20);
    expect(await d.detect("hola")).toBeNull();
    expect(await d.detect("adios")).toBeNull();
    expect(asked).toBe(1);
  });

  it("never creates a detector that would need a download", async () => {
    let created = 0;
    const api = {
      availability: () => Promise.resolve("downloadable"),
      create: () => {
        created++;
        return Promise.resolve({ detect: () => Promise.resolve([]) });
      },
    };
    expect(await browserDetection(api as never).detect("hola")).toBeNull();
    expect(created).toBe(0);
  });

  it("returns the best guess of a present detector, and nothing for und", async () => {
    const results: Array<Array<{ detectedLanguage: string; confidence: number }>> = [
      [{ detectedLanguage: "es", confidence: 0.91 }],
      [{ detectedLanguage: "und", confidence: 0.99 }],
    ];
    const api = {
      availability: () => Promise.resolve("available"),
      create: () => Promise.resolve({ detect: () => Promise.resolve(results.shift() ?? []) }),
    };
    const d = browserDetection(api as never);
    expect(await d.detect("hola")).toEqual({ tag: "es", permille: 910 });
    expect(await d.detect("???")).toBeNull();
  });
});

describe("the core detector and its place behind the browser's", () => {
  const core = (): DetectionEngine => coreDetection(() => Promise.resolve(wasm));

  it("detects Dutch with no browser detector at all", async () => {
    const d = layeredDetection(browserDetection(null), core());
    const found = await d.detect("Ik ga morgen met de trein naar Amsterdam om mijn moeder te bezoeken.");
    expect(found?.tag).toBe("nl");
  });

  it("answers an unsure guess for short text and nothing for text without letters", async () => {
    const c = core();
    const short = await c.detect("goedemorgen");
    expect(short).not.toBeNull();
    expect(short?.permille).toBeLessThan(wasm.translationDetectionConfidentPermille());
    expect(await c.detect("123 !!! :)")).toBeNull();
  });

  it("uses the core when the browser model would need a download", async () => {
    const api = {
      availability: () => Promise.resolve("downloadable"),
      create: () => Promise.reject(new Error("must not be created")),
    };
    const d = layeredDetection(browserDetection(api as never), core());
    expect((await d.detect("Ik ga morgen met de trein naar Amsterdam om mijn moeder te bezoeken."))?.tag).toBe(
      "nl",
    );
  });

  it("prefers a ready browser detector's answer, and falls back on und", async () => {
    const answers: Array<Array<{ detectedLanguage: string; confidence: number }>> = [
      [{ detectedLanguage: "de", confidence: 0.8 }],
      [{ detectedLanguage: "und", confidence: 0.9 }],
    ];
    const api = {
      availability: () => Promise.resolve("available"),
      create: () => Promise.resolve({ detect: () => Promise.resolve(answers.shift() ?? []) }),
    };
    const fromCore: Detection = { tag: "nl", permille: 900 };
    let coreCalls = 0;
    const fakeCore: DetectionEngine = {
      present: true,
      detect: () => {
        coreCalls++;
        return Promise.resolve(fromCore);
      },
    };
    const d = layeredDetection(browserDetection(api as never), fakeCore);
    expect(await d.detect("x")).toEqual({ tag: "de", permille: 800 });
    expect(coreCalls).toBe(0);
    expect(await d.detect("y")).toEqual(fromCore);
    expect(coreCalls).toBe(1);
  });

  it("carries the close candidates of a near tie (seen on a Pixel: Catalan, Turkmen)", async () => {
    const c = core();
    const hola = await c.detect("hola, qué tal?");
    expect(hola?.tag).toBe("ca");
    expect(hola?.alternatives).toContain("es");
    const goed = await c.detect("goedendag");
    expect(goed?.tag).toBe("tk");
    expect(goed?.alternatives).toContain("nl");
    // A confident answer has none.
    const de = await c.detect("Ich gehe morgen auf den Markt, um Gemüse zu kaufen. Willst du mitkommen?");
    expect(de?.alternatives ?? []).toEqual([]);
  });

  it("puts the browser's ranked list through the same rule", async () => {
    const api = {
      availability: () => Promise.resolve("available"),
      create: () =>
        Promise.resolve({
          detect: () =>
            Promise.resolve([
              { detectedLanguage: "ca", confidence: 0.4 },
              { detectedLanguage: "es", confidence: 0.35 },
              { detectedLanguage: "und", confidence: 0.2 },
              { detectedLanguage: "it", confidence: 0.1 },
            ]),
        }),
    };
    const c = coreDetection(() => Promise.resolve(wasm));
    const d = layeredDetection(browserDetection(api as never, c.rank), c);
    expect(await d.detect("hola, qué tal?")).toEqual({ tag: "ca", permille: 400, alternatives: ["es"] });
    // Without a ranker the top hypothesis alone.
    expect(await browserDetection(api as never).detect("x")).toEqual({ tag: "ca", permille: 400 });
  });

  it("frees the wasm answer and survives a wasm that did not load", async () => {
    let freed = 0;
    const fake = {
      detectTextLanguage: () => ({
        tag: "nl",
        confidencePermille: 400,
        free: () => {
          freed++;
        },
      }),
    };
    expect(await coreDetection(() => Promise.resolve(fake)).detect("goedemorgen")).toEqual({ tag: "nl", permille: 400 });
    expect(freed).toBe(1);
    expect(await coreDetection(() => Promise.reject(new Error("no wasm"))).detect("goedemorgen")).toBeNull();
  });
});

describe("the tags Chrome's Translator takes", () => {
  it("asks Norwegian Bokmal as no and passes every other tag through", () => {
    expect(translatorTag("nb")).toBe("no");
    expect(translatorTag("NB-no")).toBe("no");
    expect(translatorTag("no")).toBe("no");
    expect(translatorTag("tl")).toBe("tl");
    expect(translatorTag("nl")).toBe("nl");
    expect(translatorTag("zh-Hant")).toBe("zh-Hant");
  });

  it("maps the core's nb at the Translator boundary", async () => {
    const asked: string[] = [];
    const created: string[] = [];
    const api = {
      availability: (o: { sourceLanguage: string; targetLanguage: string }) => {
        asked.push(`${o.sourceLanguage}>${o.targetLanguage}`);
        return Promise.resolve("available");
      },
      create: (o: { sourceLanguage: string; targetLanguage: string }) => {
        created.push(`${o.sourceLanguage}>${o.targetLanguage}`);
        return Promise.resolve({ translate: (text: string) => Promise.resolve(text) });
      },
    };
    const e = browserTranslation(api as never);
    expect(await e.state("nb", "en")).toBe("ready");
    await e.translate("nb", "en", "hei");
    expect(asked).toEqual(["no>en"]);
    expect(created).toEqual(["no>en"]);
  });
});

describe("transcriptOf", () => {
  it("joins the final words and the interim tail", () => {
    const results = {
      length: 2,
      0: { isFinal: true, 0: { transcript: "hola " } },
      1: { isFinal: false, 0: { transcript: "amig" } },
    };
    expect(transcriptOf(results as never)).toEqual({ text: "hola amig", final: "hola" });
  });
});

describe("the microphone guard (capture-watch.ts)", () => {
  /** A Web Audio stand-in: decoding succeeds, the source never ends on its own. */
  function graph() {
    const track = {
      stopped: false,
      stop(): void {
        this.stopped = true;
      },
    };
    const source = {
      buffer: null as unknown,
      onended: null as (() => void) | null,
      connect(): void {},
      start(): void {},
      stop(): void {},
    };
    return {
      track,
      factory: () => ({
        state: "running",
        resume: () => Promise.resolve(),
        close: () => Promise.resolve(),
        decodeAudioData: () => Promise.resolve({} as AudioBuffer),
        createBufferSource: () => source as unknown as AudioBufferSourceNode,
        createMediaStreamDestination: () =>
          ({ stream: { getAudioTracks: () => [track] } }) as unknown as MediaStreamAudioDestinationNode,
      }),
    };
  }

  /** A recognizer that keeps the local flag and reports `error` after start, if given. */
  function recognizerApi(errorOnStart: string | null): never {
    class Fake {
      private local = false;
      get processLocally(): boolean {
        return this.local;
      }
      set processLocally(v: boolean) {
        this.local = v;
      }
      lang = "";
      continuous = false;
      interimResults = false;
      maxAlternatives = 0;
      onresult: unknown = null;
      onerror: ((e: { error?: string }) => void) | null = null;
      onend: (() => void) | null = null;
      start(): void {
        if (errorOnStart !== null) {
          setTimeout(() => {
            this.onerror?.({ error: errorOnStart });
            this.onend?.();
          }, 0);
        }
      }
      stop(): void {
        this.onend?.();
      }
      abort(): void {
        setTimeout(() => this.onend?.(), 0);
      }
      static available(): Promise<unknown> {
        return Promise.resolve("available");
      }
      static install(): Promise<unknown> {
        return Promise.resolve(true);
      }
    }
    return Fake as never;
  }

  it("ends a transcription when a capture starts during it", async () => {
    const g = graph();
    let fire: () => void = () => undefined;
    const engine = browserTranscription(recognizerApi(null), g.factory as never, (l) => {
      fire = l;
      return () => undefined;
    });
    const running = engine.transcribe(new Blob([new Uint8Array([1])]), "en");
    for (let i = 0; i < 5; i++) await new Promise((r) => setTimeout(r, 0));
    fire();
    await expect(running).rejects.toMatchObject({ name: "MicrophoneGuard" });
    expect(g.track.stopped).toBe(true);
  });

  it("treats a recognizer asking for the microphone as having listened to it", async () => {
    const g = graph();
    const engine = browserTranscription(recognizerApi("not-allowed"), g.factory as never, () => () => undefined);
    await expect(engine.transcribe(new Blob([new Uint8Array([1])]), "en")).rejects.toMatchObject({
      name: "MicrophoneGuard",
    });
  });

  it("gives up and closes the audio context when the recognizer never says it ended", async () => {
    vi.useFakeTimers();
    try {
      const g = graph();
      let closes = 0;
      const factory = (): ReturnType<typeof g.factory> => ({
        ...g.factory(),
        decodeAudioData: () => Promise.resolve({ duration: 2 } as AudioBuffer),
        close: () => {
          closes += 1;
          return Promise.resolve();
        },
      });
      class Silent {
        private local = false;
        get processLocally(): boolean {
          return this.local;
        }
        set processLocally(v: boolean) {
          this.local = v;
        }
        lang = "";
        continuous = false;
        interimResults = false;
        maxAlternatives = 0;
        onresult: unknown = null;
        onerror: unknown = null;
        onend: unknown = null;
        start(): void {}
        stop(): void {}
        abort(): void {}
        static available(): Promise<unknown> {
          return Promise.resolve("available");
        }
        static install(): Promise<unknown> {
          return Promise.resolve(true);
        }
      }
      const engine = browserTranscription(Silent as never, factory as never, () => () => undefined);
      const running = engine.transcribe(new Blob([new Uint8Array([1])]), "en");
      const outcome = running.then(
        () => "resolved",
        (e: unknown) => (e instanceof Error ? e.message : String(e)),
      );
      await vi.advanceTimersByTimeAsync(2_000 + RECOGNITION_END_GRACE_MS - 1);
      expect(closes).toBe(0);
      await vi.advanceTimersByTimeAsync(1_000);
      expect(await outcome).toBe("recognition-timeout");
      expect(closes).toBe(1);
      expect(g.track.stopped).toBe(true);
    } finally {
      vi.useRealTimers();
    }
  });

  it("does not fire for an ordinary failure", async () => {
    const g = graph();
    const engine = browserTranscription(recognizerApi("network"), g.factory as never, () => () => undefined);
    await expect(engine.transcribe(new Blob([new Uint8Array([1])]), "en")).rejects.toMatchObject({
      message: "recognition-network",
    });
  });
});

describe("watchCaptures", () => {
  it("reports a getUserMedia call and still makes it", async () => {
    const calls: unknown[] = [];
    const devices = {
      getUserMedia: (c?: unknown) => {
        calls.push(c);
        return Promise.resolve({} as MediaStream);
      },
    };
    const g = globalThis as unknown as Record<string, unknown>;
    const saved = g["navigator"];
    Object.defineProperty(globalThis, "navigator", { value: { mediaDevices: devices }, configurable: true });
    try {
      watchCaptures();
      let seen = 0;
      const stop = onCaptureStart(() => seen++);
      await devices.getUserMedia({ audio: true });
      stop();
      await devices.getUserMedia({ audio: true });
      expect(seen).toBe(1);
      expect(calls.length).toBe(2);
    } finally {
      Object.defineProperty(globalThis, "navigator", { value: saved, configurable: true });
    }
  });
});
