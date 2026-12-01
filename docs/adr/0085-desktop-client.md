<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# ADR-0085: The desktop client is a Tauri host that keeps the keys and talks to the network; the web client's code runs inside it

- **Status:** Proposed (2026-10-16). S1 spike built on macOS the same day (section 10); S2 built on macOS the same day for the web client and the host (section 11), the Secure Enclave path not yet exercised. The overall direction is the maintainer's
  (2026-10-16): Tauri 2 on macOS, Windows and Linux, the host does the system
  work and keeps the device key, the messaging logic and MLS stay in the web
  client's wasm inside the window (option A of section "Alternatives"). The
  five decisions of section 9 are the maintainer's too (2026-10-16). S3 is
  built on macOS (section 12, 2026-10-29), with system notifications not yet
  seen on screen; the Windows and Linux host compiles and has never been run
  (section 13, 2026-10-30); S4 is built and the tunnel runs on the test stack (section 14, 2026-10-30), with
  no call placed through it; S5 is built in part on macOS (2026-10-31): files and
  `lakko://` links, not yet walked by hand; the TUF repository, install and
  packaging are not started. Translation and transcription on macOS through
  a host helper, `lakko-engines`, built 2026-11-18 (section 16), not walked
  on screen. Passkeys through the operating system (macOS
  AuthenticationServices, Windows `webauthn.dll`; Linux none) decided by the
  maintainer 2026-12-01 and built the same day (section 17); on macOS a
  passkey was created with Touch ID and used to sign in against the test
  stack the same day (macOS 27.2, a dev build with a macOS Development
  profile); keys (PRF), action ceremonies and Windows not walked.
- **Date:** 2026-10-16
- **Amends:** [ADR-0002](0002-rust-core.md) (the desktop row of the
  per-platform UI table, and its open question "is Tauri 2.x mature enough").
- **Related:** [ADR-0026](0026-anti-censorship-wiring.md) (the desktop is one of
  the native clients that can arm the tunnel), [ADR-0038](0038-update-available-notice.md)
  (update notice), [ADR-0040](0040-durable-pending-commit-outbox.md) and
  [ADR-0077](0077-account-binding-and-store-gate.md) (unchanged, because their
  code keeps running where it runs today), [ADR-0070](0070-call-media-through-a-loss-burst.md)
  and [ADR-0071](0071-codec-header-in-the-clear.md) (call media in a webview).
- **UX spec:** [`docs/ux/desktop.md`](../ux/desktop.md).

## Context

ADR-0002 put Windows, macOS and Linux on "Tauri 2.x + Solid.js, native Rust
integration in the host process" and left open whether Tauri would hold up. No
desktop code exists: there is no `src-tauri`, no desktop build, nothing in
`apps/` but `android`, `ios`, `shared` and `web`.

A read of `apps/web` on 2026-10-16 (counted with `grep`, test files left out)
shows what "native Rust integration in the host process" would mean in
practice:

- The web client's messaging logic is TypeScript. wasm (`lakko-ffi-wasm`) is a
  library it calls: 97 files load it through `src/wasm.ts`, and they use about
  285 distinct exports (a lower bound). There is no layer between the screens
  and wasm: routes (`Chat.tsx`, `Channels.tsx`, `Invite.tsx`) and contexts
  (`AuthContext`, `ChatContext`, `DeviceGroupSyncContext`) call it directly.
- The MLS objects live in JavaScript. `Identity` and `Group` are held in Solid
  signals and passed to about fifteen modules; many of the calls are
  synchronous. The per-group lock (`mls/group-lock.ts`), the durable commit
  outbox (ADR-0040, `chat/commit-outbox.ts`, one IndexedDB transaction with the
  snapshot) and the ADR-0077 binding epoch and store gate are written in
  TypeScript around those objects.
- Call media is sealed per frame in a worker inside the page
  (`calls/sframe-worker-core.ts`), because WebRTC runs in the page. A frame
  cannot cross into another process per frame, so the call keys must be inside
  the webview whatever the host does.
- Every request to a Lakko server uses a relative path (`/api/auth`,
  `/api/ds`, ...), resolved against the page's origin; on the web nginx routes
  them. The SFU signaling is the only WebSocket.
- At rest, every local store is AES-GCM under one non-extractable WebCrypto
  `CryptoKey` per account, kept in IndexedDB `lakko-auth` (`auth/key-store.ts`)
  and passed around by about 85 non-test files (57 AES-GCM `encrypt` /
  `decrypt` call sites, all with a 12-byte IV and no additional data). The key
  is not random: `auth/device-key.ts` derives it with HKDF-SHA-512 from the
  OPAQUE export key, or from the account identity seed on a device restored
  without a password. On the web the browser decides how that key is
  protected on disk.

So the iOS and Android clients are not "UI over a Rust core" either: their
logic is Swift and Kotlin. Moving the logic into the host would be writing a
fourth client in Rust (alternative C); proxying every wasm call over IPC would
turn hundreds of synchronous call sites asynchronous and move none of the
disciplines (alternative B). What the desktop needs from the host is what a
browser cannot give: a device key held by the operating system, a network path
that can be tunnelled (ADR-0026), a process and notifications that outlive the
window, links from other apps, and updates.

## Decision

**The desktop client is a Tauri 2 app whose Rust host keeps the device key,
carries every request to Lakko's servers, and owns the window, tray,
notifications, links, autostart and updates; the web client's code, wasm and
MLS included, runs unchanged inside the window, switched to desktop mode by a
build flag.** The host never holds a message key, never decrypts a message and
never keeps MLS state.

### 1. Layout

- `apps/desktop/` holds the Tauri project: `src-tauri/` (the host crate, a
  Cargo workspace of its own like the fuzz crates, so `cargo check
  --workspace` never needs a platform webview's system libraries) and the
  configuration. It builds `apps/web` with
  `VITE_LAKKO_PLATFORM=desktop` and bundles the output. There is one copy of
  the screens.
- In desktop mode the web client does not register a service worker, does not
  subscribe to Web Push and does not show the narrow (drawer) layout. Every
  other difference goes through one module, `apps/web/src/platform/`, which
  answers "am I the desktop app" and exposes the host's commands. No screen
  imports Tauri directly.
- The host depends on the domain crates it needs (`lakko-transport` for the
  tunnel, `lakko-tuf` for updates), not on
  `lakko-ffi-uniffi`.

### 2. The device key lives in the operating system's key store

- **The host derives the key and the page never sees it (decision 9.1).** The
  page hands the host the derivation input it already has (the OPAQUE export
  key, or the identity seed) and the host runs the same HKDF-SHA-512 as
  `auth/device-key.ts` (salt `lakko-device-root-v1`, info
  `lakko/device-root/v1|<account>` or
  `lakko/device-root/from-identity-seed/v1|<account>`), so a desktop and a
  browser signed in to one account derive the same key; the host pins this
  against WebCrypto in a test. The host keeps derived and loaded keys in
  memory behind random handles for the life of the process and does the
  AES-256-GCM itself; the ciphertext is byte-identical to WebCrypto's
  (`ciphertext ‖ tag`, the caller keeps the IV where it keeps it today).
- **The host's routes are on the app scheme, not Tauri IPC commands:**
  `/__host/device-key/{derive,put,get,delete,encrypt,decrypt}`
  (`apps/desktop/src-tauri/src/device_key.rs`), reached with `fetch` from the
  page. This needs no Tauri JavaScript package in `apps/web` and no IPC
  permission set; anything that can run script in the page can call them,
  which is the same reach an IPC command would have.
- **The seam in the web client is `DeviceCipher`**
  (`apps/web/src/auth/device-cipher.ts`): `encrypt(iv, plaintext)` and
  `decrypt(iv, ciphertext)`, async. On the web it wraps the same
  non-extractable `CryptoKey` in the same IndexedDB record (the service
  worker reads that record and keeps working); on the desktop it holds a host
  handle. `auth/key-store.ts` and the two derive functions return it, and
  every device-key caller moves from `crypto.subtle` to it.
- **Where the key rests, per OS:**
  - macOS: the key is encrypted to a Secure Enclave P-256 key (ECIES,
    `kSecKeyAlgorithmECIESEncryptionCofactorVariableIVX963SHA256AESGCM`) and
    the result stored as a generic-password item per account
    (`src/key_store.rs`). **Measured 2026-10-16:** an unsigned binary can
    create an ephemeral Secure Enclave key and wrap and unwrap with it, but
    making the key permanent fails with `-34018` (errSecMissingEntitlement)
    in both the data-protection and the file keychain, so the Secure Enclave
    path needs the app signed with a keychain entitlement (decision 9.5,
    packaging in S5). Until then: a **release** build that cannot keep a
    Secure Enclave key refuses (`hardware-key-unavailable`), so a signed build
    with a broken entitlement cannot fall to software protection unnoticed;
    a **debug** build keeps the key itself in the login keychain and logs a
    warning, so development runs unsigned. The Secure Enclave success path is
    therefore not yet exercised.
  - Windows: wrapped by a TPM key through CNG (the Microsoft Platform Crypto
    Provider). Not built; the host refuses (`unsupported-os`).
  - Linux, and Windows without a usable TPM: the OS's software store (Secret
    Service; the DPAPI-protected user store), under the exception of decision
    9.2. Not built; the host refuses (`unsupported-os`).
- A store that is missing, locked or refusing answers `503` and the page shows
  the UX state of `desktop.md` 1.1: sign-in stops. Nothing falls back to a
  file or to IndexedDB (invariant #7, fail-closed).
- "Forget this device" deletes the key from the OS store and every handle the
  host holds, together with the webview's data folder.

### 3. Every request to a Lakko server goes through the host

- The host registers the app's own URI scheme and serves the bundled web build
  from it. A relative request the page makes to `/api/<service>/...` arrives at
  the same handler, which forwards it to the configured server over the host's
  HTTP client (the method, headers and body unchanged, the response streamed
  back). So no `fetch` call site in `apps/web` changes, there is no CORS (the
  page and its API share an origin), and long polls (`?wait=25`) are an ordinary
  slow response.
- When anti-censorship is armed, the same handler sends the request through
  `lakko-transport`'s `TunneledHttpClient` over the verified bootstrap config,
  exactly as the UniFFI `tunneled_http_request` does on iOS and Android
  (ADR-0026). Armed and the tunnel unavailable: the request fails, never goes
  direct (invariant #4).
- The SFU signaling WebSocket cannot ride a URI scheme. In desktop mode
  `calls/sfu-signaling-client.ts` opens it through the host when the setting
  is on (`tunneled_websocket`, reached over the app scheme, section 14);
  otherwise the page opens it itself.
- Call media (WebRTC UDP) goes from the webview directly, as on the native
  clients, which do not tunnel media either.
- **Links name the public origin, never the app scheme.** Every link the web
  client mints or recognises (`/i/`, `/c/`, `/g/`, a feed rule, a
  co-publisher link) used to take the page's own `location.origin`, which in
  the window is `lakkoapp://localhost` and opens nowhere (found in the S3
  walk, 2026-10-16). The host now sets the origin it forwards `/api/*` to as a
  read-only page global before any page script runs, and the web client takes
  every such origin from `publicOrigin()` in `platform/`; on the desktop
  without that global it throws rather than mint a link.
- Requests to anything that is not a Lakko server are refused by the handler.
  Links in messages open in the system browser, never inside the window.

### 4. The process outlives the window

- Closing the window hides it; the host and the webview keep running
  (`desktop.md` section 3). Quit ends both.
- A web client's receive loop parks only where a push wake reaches it
  (`chat/receive-activity.ts`), which is never in the desktop app. The mailbox
  loop parked on `hidden` alone until 2026-11-01, so a closed window took no
  contact request and no Welcome; seen with no other device running, fixed.
- Messages and calls while the window is hidden arrive through the web
  client's existing receive loop (`BackgroundReceiveContext`, the DS long
  poll), which keeps running in the hidden webview, and the web client asks
  the host to show the notification. **Unverified:** whether each OS's webview
  keeps JavaScript timers and network running in a hidden window. This is the
  first thing to measure (section 8, S1). If a webview is throttled, the host
  instead keeps one DS long poll per joined group open itself, using only the
  public journal id and the proof headers the page registers with it, and on a
  new row wakes the page to fetch and decrypt; the host still decrypts nothing
  and a hidden-and-throttled page shows the generic "New message".
- Unread badge, tray icon and menu, start at login, and the "keep running"
  setting are host features driven by the page through `platform/`.

### 5. Notifications and links

- The page asks the host to show a notification (title, body, conversation
  reference, call actions); the host shows it with the OS notification API and
  sends clicks and Accept / Decline back to the page. The text is what the page
  decrypted; the host only displays it.
- The app registers the `lakko://` scheme on all three OSes (decision 9.3).
  A link handed over by the OS at launch or while running is passed to the
  page, which shows the screen it shows on the web for the matching
  `https://lakko.me/i/`, `/c/` or `/g/` link. The web invite pages offer "Open
  in the app", which follows the `lakko://` form. On macOS in Chrome and Firefox
  the page also tries it by itself, once per link (maintainer, 2026-10-31),
  because people follow the `https` link and should land in the app as they do
  in a meeting link. Safari does not: measured 2026-10-31, with no handler for
  the scheme it shows "Safari cannot open the page because the address is
  invalid". Chrome and Firefox kept the page working through a scripted link
  click with no handler.
- **A link is clicked, never copied (maintainer, 2026-11-01; replaces the rule
  of 2026-10-31 that the secret never rides a command line).** Where the OS can
  hand the `https` link to the app, it does: a Universal Link on macOS, a
  packaged app's URI handler on Windows. The host accepts this deployment's
  `https` link as it accepts `lakko://`, and tao delivers a Universal Link through
  the same event; what it takes is S5's signed, packaged build. Where the OS
  cannot (Linux, and every unpackaged build), the whole `lakko://` link travels.
  On Windows and Linux that is a command line: a second start lives for
  milliseconds, but the process the link started keeps it in its arguments for as
  long as it runs, readable by the user's other processes and, on Linux with the
  default `/proc`, by other local users. Accepted: the link reached the person
  through some other messenger and sits in the browser's history, and it admits
  nobody by itself. Re-executing the first process without the argument was
  rejected: it cannot be run here, and a race on the single-instance lock would
  leave a click with no app. The "Open a link" item and its paste dialog are
  removed. Links in messages are live
  ([`message-links.md`](../ux/message-links.md)), and the host gained `POST
  open-url` for the system's default browser.

### 6. Calls

- The web call code runs as is: WebRTC from the webview, SFrame sealed in the
  page's worker through `RTCRtpScriptTransform` or `createEncodedStreams`
  (ADR-0071), and a webview with neither is refused by the existing
  `link-join-gate.ts` before anything is created.
- Which engine has which API is **unverified**: Windows uses WebView2
  (Chromium), macOS WKWebView, Linux WebKitGTK. S1 measures it. A platform
  whose webview cannot seal media has no calls on that platform until a
  separate ADR moves call media into the host (native libwebrtc, as on iOS and
  Android); this ADR does not.
- The ringtone, the call notification and the "end the call and quit?" question
  of `desktop.md` are host plus page work.

### 7. Updates

The app downloads, verifies and installs its own updates; it restarts only
when the person taps "Restart to update", never during a call.

- **Verification is `lakko-tuf` from the first version (decision 9.4):** the
  host fetches the TUF metadata and the target through its own HTTP client,
  verifies the chain against a root pinned in the binary (`verify_root_chain`,
  `verify_chain`, `verify_target_bytes`), and only a verified artifact reaches
  the installer. The update repository's keys are offline and separate from
  the ADR-0038 release-manifest key. Tauri's updater plugin is not used.
- **Installing is ours to write, per OS:** macOS replaces the `.app` bundle
  and keeps the Developer ID signature check; Windows runs the verified
  installer after the app exits (a running executable cannot replace itself);
  Linux replaces the AppImage file. A `.deb` installed through the package
  manager is updated by the package manager, not by the app, so the `.deb`
  build turns self-update off.
- The TUF repository layout and the signing tool are part of S5.

### 8. Plan

| Sprint | What | Done when |
|---|---|---|
| S1 | Spike, macOS first: a Tauri shell loading `apps/web` in desktop mode, the URI handler proxying `/api/*`, sign-in against the test stack. Measure on each OS's webview: hidden-window timers and long polls, `RTCRtpScriptTransform` / `createEncodedStreams`, WebCrypto non-extractable import | The measurements are written into this ADR; sections 4 and 6 are settled |
| S2 | `DeviceCipher` in the web client (every device-key caller moved, web behaviour unchanged); the host-side key and AES-GCM (section 2) on macOS, then Windows and Linux | Web tests unchanged; on the desktop sign-in, restart and Forget device work and a missing store stops sign-in |
| S3 | Window, close-is-not-quit, tray, badge, notifications, start at login, keyboard, menus | The flows of `desktop.md` 2-5 walked on macOS |
| S4 | Anti-censorship through the host, SFU signaling through the host | A message and a call with the tunnel armed against the test stack |
| S5 | `lakko://` links and how the secret reaches the app, files (drop, paste, save), the TUF repository and signing tool, per-OS install, packaging (signed and notarized `.dmg`; Windows and Linux builds) | Installable builds; an update applied from a TUF repository on each OS; Windows and Linux walked on real or virtual machines |

### 9. Decisions (maintainer, 2026-10-16)

1. **The device key never enters the webview.** The host does the AES-GCM
   (section 2). Chosen over handing the bytes to the page once per launch,
   which would have changed no caller; the cost accepted is the move of every
   device-key caller to the async `DeviceCipher` and an IPC round trip per
   local store read and write (not measured; S2 measures it).
2. **Hardware where the machine has it; otherwise the OS's software store,
   recorded as an exception to invariant #7.** macOS (Secure Enclave) and
   Windows with a TPM are hardware-backed. Every Linux in v1 (the Secret
   Service; a TPM path through `tpm2-tss` is a possible follow-up) and Windows
   without a usable TPM are not. The exception, for the invariant's text:
   *on a desktop computer without hardware key storage the device key is
   protected by the operating system's software key store; a machine with no
   key store at all is refused.* No UI says which case a computer is in.
3. **Links: the `lakko://` scheme on all three OSes, and `https://lakko.me`
   claimed where the OS allows** (section 5, amended 2026-11-01). Claiming it
   needs S5: the macOS `com.apple.developer.associated-domains` entitlement with
   the desktop app id in `apple-app-site-association`, and on Windows a packaged
   app with a `uap3:AppUriHandler` and `windows-app-web-link` on the site.
4. **Updates: `lakko-tuf` from the first version** (section 7). Chosen over
   Tauri's updater for threshold signing, key rotation and protection against
   rollback and freeze; the cost accepted is writing the fetch and the
   per-OS install ourselves.
5. **Code signing: an Apple Developer ID exists; no Windows Authenticode
   certificate.** macOS builds are signed and notarized, which section 2 needs
   for the Secure Enclave key. Windows builds are unsigned until a certificate
   exists, so SmartScreen warns that the publisher is unknown. Linux packages
   are not code-signed; the AppImage update is covered by TUF.

### 10. S1 measurements (2026-10-16, macOS only)

Measured with the spike in `apps/desktop/src-tauri` (Tauri 2.12.4, macOS
26.6.2, Apple silicon, a debug build run with `cargo run`, not bundled). The
probe page is `src-tauri/probe/probe.html`, started with
`LAKKO_DESKTOP_PROBE=1`; every report is logged by the host with its own
clock.

- **The app scheme** `lakkoapp://localhost` is a secure context in
  WKWebView. Non-extractable WebCrypto import plus an AES-GCM round trip,
  IndexedDB, module workers, WebSocket, WebAssembly and `navigator.locks` all
  work.
- **The `/api/*` forward works:** `GET /api/auth/health` through the handler
  answered 200 from `https://test.lakko.me`. The bundled `apps/web` build
  (`VITE_LAKKO_PLATFORM=desktop`) loads in full, wasm included, and shows the
  sign-in screen; the screen makes no request before the person acts.
  **Not walked:** a sign-in, which needs the person's own credentials on the
  test stack.
- **A hidden window keeps running (section 4), for the 120 s measured.** With
  the window hidden by the host, the page's one-second timer kept firing but
  throttled (59 ticks in 120 s, gaps of 1.5 to 2.5 s), and a loop of
  five-second slow requests through the handler ran without a break (23 in
  120 s). `document.visibilityState` reported `hidden`. Longer hidden periods
  (App Nap after minutes) are not measured.
- **Measured again 2026-11-10 on macOS 27.2, window minimised, no call**
  (the probe's `LAKKO_DESKTOP_PROBE_HIDE=minimize`, `_THROTTLING=default`,
  `_LOCK=1`): a 50 ms page timer fired once a second; worker timers fired
  5.3 (100 ms), 7.3 (50 ms) and 8.3 (33 ms) times a second; neither the
  inactive scheduling policy `none` nor a held Web Lock changed any rate. With
  WebKit's default policy the page stopped altogether about four minutes after
  it was minimised (no report, a request waiting 177 s) until the window came
  back; with `none` it ran for the seven minutes measured. So the main window
  keeps the policy `none` for the whole run, and the collapsed call window's
  clock runs in a worker. A `<video>` fed through a loopback peer connection
  (VP8, from a canvas redrawn on every worker tick) kept decoding while the
  window was minimised, as many frames as the source sent (about 7.2 a
  second), and a canvas drawing it on each tick read a new frame about 6 times
  a second. Windows and Linux are not measured; a call (with the microphone in
  use, SFrame on the frames) is not measured.
- **Call media (section 6):** WKWebView has `RTCRtpScriptTransform`, and one
  attaches to an audio sender; `createEncodedStreams` is absent; an offer
  carries audio and video with Opus and VP8. `getUserMedia` exists but was not
  called, because an unbundled binary has no microphone usage description and
  macOS stops a process that reads the microphone without one. No call was
  placed.
- **One web-client difference found:** Cache Storage refuses a request URL in
  the app scheme, so the page could not store the localized notification
  words for the service worker. The desktop has no service worker, and the
  desktop build now skips it (`l10n/notification-strings.ts`).
- **Development note:** the macOS app cannot start inside Claude Code's Bash
  sandbox; it stalls in `dyld` before `main`. Run it outside the sandbox.

Not measured: Windows (WebView2) and Linux (WebKitGTK), a real call, a
hidden window for longer than two minutes.

### 11. S2 on macOS (2026-10-16)

- **Web client:** every device-key caller moved to `DeviceCipher` (about 85
  files, all 57 AES-GCM call sites; no key that turned out not to be the
  device key). On the web the IndexedDB record is unchanged. On the desktop
  the store gate (ADR-0077) is still asked in the page before the host call.
  `KeyStoreUnavailableError` from the host shows the refusal screen of
  `desktop.md` 1.1 (`auth/KeyStoreUnavailableScreen.tsx`, two catalog keys,
  the ten non-English ones machine-translated) and is no longer read as "no
  key" in the nine AuthContext paths that used to catch a `getDeviceKey`
  failure; several of those would otherwise have wiped or discarded state on
  a keychain outage. Try again repeats the page-load restore; after a
  sign-in or recovery step it only clears the screen, because keeping that
  step's arguments would keep a password, phrase or export key in memory
  without bound. `tsc --noEmit` clean, the full vitest suite 6092 passed.
- **Host:** `src/device_key.rs` (derive, put, get, delete, encrypt, decrypt;
  one handle per stored account key per process) and `src/key_store.rs`
  (section 2). Host tests: the HKDF output pinned against WebCrypto for both
  sources, the route round trip and tamper refusal, the handle cache; an
  ignored test does a real keychain save / load / delete (passed on this
  machine).
- **Walked on this Mac against the test stack:** sign-in through the shell
  stored the key through the host; a restart restored the session from the
  keychain and opened on the chat list. The maintainer reports "very many"
  keychain prompts on that restart; the build running then had no handle
  cache (every page read went to the keychain, and an unsigned binary is
  asked again for each read until "Always Allow"). With the cache a launch
  reads the keychain once per account; an unsigned build still prompts once
  after every rebuild, because the item's access list names the binary's
  signature. Walked again with the cache in place: the host log shows one
  keychain read at launch (about 7 s after the page loaded, the length of a
  keychain prompt) and none after it while the session ran.
- **Not built:** the Secure Enclave success path (needs the signed build of
  S5), Windows and Linux stores (the host refuses with `unsupported-os`), and
  the release-build refusal was not run. Open from the migration, not
  audited: best-effort readers outside AuthContext (`contacts/minted-links.ts`,
  `contacts/sent-request-intros.ts`, `reach/reach-store.ts`,
  `channels/ChannelsHydration.tsx`, `chat/rehydrate.ts`,
  `backup/device-phrase.ts`) still turn any `getDeviceKey` failure into
  "no key"; and the reset landing now stops on a refusal partway through a
  key reset, which relies on the ADR-0073 owed record to finish later.

### 12. S3 on macOS (2026-10-29)

- **Built earlier with S2 (`app_shell.rs`):** one window titled "Lakko" with
  its geometry restored on a connected display, close hides it unless "Keep
  running" is off, quit during a call asks "End the call and quit?", the Dock
  badge with the All chats unread count, "Open Lakko when I sign in" as a
  per-user LaunchAgent started with `--hidden`, the macOS menu bar, and the
  shortcuts of `desktop.md` section 5 in the page (`platform/shortcuts.ts`).
- **System notifications (`notify.rs`):** the page asks the host with
  `POST /__host/app/notify {tag, title, body, target}`; the host shows an
  `NSUserNotification` through `mac-notification-sys` on a thread of its own
  and, on a click, shows the window and sends the page
  `{kind: "open-target", target}`, which navigates there. `target` must be an
  app path, checked by both sides (`notify::is_app_path`, `isAppPath`). At
  most 16 notifications wait for a click at once; later ones are shown
  without waiting. The page raises one for a message when a conversation's
  unread count rises (not muted, not the conversation open in the focused
  window; the first snapshot after start announces nothing), for a 1x1 call
  ringing behind the window (a muted call raises nothing; with the window in
  front the Dock icon bounces once, `POST /__host/app/attention`), and for
  "A device was added" (target Settings > Devices). Rules in
  `platform/desktop-notifications.ts`, host-tested and unit-tested.
- **A notification needs a bundle:** macOS attributes one to the app's bundle
  identifier, so `just dev-desktop` now builds `target/debug/Lakko.app`
  (Info.plist, icon, signature), registers it with Launch Services and
  starts it with `open` (since 2026-11-07; before, the executable inside was
  run as a child of the shell, and macOS then asked for the camera and the
  microphone on behalf of that shell's program: started from Claude Code the
  camera was refused with no prompt, while the microphone worked because
  that program may use it). Without a registered bundle the host logs that
  notifications are unavailable and the route answers
  `503 notifications-unsupported`.
- **Not built:** "Open system settings" when notifications are off. Nothing
  of the notifications has been seen on screen. The rest of this list was
  built on 2026-10-30, section 13.

### 13. The rest of S3, Windows and Linux (2026-10-30)

Nothing here has been run on Windows or Linux, or seen on screen on macOS.
Compiled and clippy-checked in a Linux container for `x86_64-unknown-linux-gnu`
and `x86_64-pc-windows-gnu` (the shipped Windows target is MSVC); host unit
tests run on macOS and Linux.

- **Withdrawing (`notify.rs`):** the host remembers what it delivered by tag.
  macOS: `mac-notification-sys` hands out no identifier, so the notification is
  found again by its title and text in `NSUserNotificationCenter` and removed
  (`objc2-foundation`, safe bindings, no `unsafe` in the host). Two delivered
  notifications with one title and text are removed together. Windows: a toast
  tag plus `ToastNotificationManager.History`. Linux: `CloseNotification`. A
  notification with a tag already delivered replaces it, on all three.
- **Accept and Decline:** `call: {accept, decline, callId, video}` on
  `POST notify`. A press reaches the page as `{kind: "call-action", ...}` and
  enters `calls/CallActionListener.tsx` as a third source of the same intent,
  so `decideCallAction` applies: only the call ringing with that id is
  answered. Accept shows the window, Decline leaves it where it is. The ring's
  end withdraws the notification. On macOS the buttons depend on the private
  `_showsButtons` key the library sets; whether a banner shows them is not
  verified. On Windows an Action Center click after the toast timed out does
  nothing (no COM activator).
- **The refusal screen (`platform/capture-gate.ts`):** `desktop.md` section 4.2
  named a prejoin screen, which a voice call no longer has, so it is a dialog
  raised by `captureGate` in `dial`, `accept` and `startGroupCall`. It probes
  each wanted device with `getUserMedia`; only `not-allowed` stops. The browser
  build skips it. "Open settings" uses a fixed table of OS links, nothing the
  page sends reaches the command. Whether WKWebView sees a permission changed
  in System Settings without a restart is not known.
- **Windows and Linux:** a tray icon with "Open Lakko" and "Quit Lakko", the
  labels sent by the page (`tray.rs`). A Linux with no StatusNotifier watcher
  has no tray, and closing the window minimises it. "Lakko is still running"
  once per computer. Start at login: the Run key, an XDG autostart entry (the
  AppImage's own path when run from one). The unread count: an overlay dot on
  Windows (the taskbar has no number; `desktop.md` section 2 said a number);
  `set_badge_count` on Linux.
- **The key store on Windows and Linux (`key_store.rs`):** it refused every
  account before, so neither OS could sign in. Through the `keyring` crate:
  Credential Manager, the Secret Service. Software stores, the exception of
  decision 9.2. **The TPM path decision 9.2 names for Windows is not built**,
  so a Windows computer with a TPM is software-backed too, which is below what
  that decision says. For `lakko-security`.
- **Packaging is S5:** `tauri.conf.json` has `bundle.active: false`, and a
  Windows toast needs a Start menu shortcut carrying the app id, so toasts need
  the installer.

### 14. S4: anti-censorship and SFU signaling through the host (2026-10-30)

`src/tunnel.rs`, `platform/host-socket.ts`, `AntiCensorshipCard` in
`settings/DesktopSettings.tsx`.

- **The setting on means never direct.** iOS and Android stay on the direct
  path while the config is being fetched and when it could not be. The desktop
  refuses instead (`503 tunnel-unavailable`): a person who turned this on did
  so because a direct connection is what they cannot afford, and section 3
  already said a failed tunnel does not go direct. It holds from the first
  request: until the setting has been read from disk nothing leaves. The one
  exception is a build with no pinned trust anchor, which cannot honour the
  setting and says "Not available in this build".
- **Build-time pin:** `LAKKO_DESKTOP_BOOTSTRAP_TRUST_ANCHOR` (standard base64),
  `_DOH_DOMAIN`, `_CONFIG_PATH`. A debug build may read the config from
  `LAKKO_DESKTOP_BOOTSTRAP_FILE`, still verified against the anchor; a release
  build has no such path.
- **A long-lived process outlives a config.** iOS and Android fetch it at boot.
  The host fetches it again halfway through its life, and every 60 s after a
  failure; a held config stays in use until it expires, then requests are
  refused.
- **The socket:** a channel out of a Tauri command would have been the only
  IPC of its kind here, so the socket follows the rest of the host: the app
  scheme, `POST /__host/tunnel/ws/open`, `send`, `close`, and a `recv` that
  waits up to 25 s for frames. The page names no address: the host dials the
  SFU it was configured with (`LAKKO_DESKTOP_SFU_URL`), so this is no relay.
  Frames are sent one at a time, since two requests in flight may arrive in
  either order.
- **Call media stays direct**, as on the native clients (section 3).
- `/discovery/locate` is not asked with the setting on (ADR-0080).
- **Settings > Security**, not Settings > Data: the Data section no longer
  exists.

**Defects found in the shared core, fixed in `lakko-transport`, which reach
iOS and Android too:**

- REALITY and Shadowsocks-2022 never read the signed `remote`. They dialled
  the endpoint they were handed, which every client passes as the API host and
  port: the blocked address, where no obfuscated listener runs. `BootstrapDialer`
  now pins each to its signed `remote`.
- A dropped `recv` closed a Shadowsocks connection for good and could lose
  bytes on WebTransport. Both the relay and `ByteStreamConnection` `select!`
  `recv` against outbound data, so any tunnelled socket over Shadowsocks died
  at its first send. `recv` now survives being dropped on both.
- A body above 16 KiB could not cross Shadowsocks: one frame per request, and
  an AEAD chunk per frame. Requests and socket writes are now cut into chunks.
- A chunked response reached the caller undecoded.

`tools/bootstrap-config` (`just gen-bootstrap-key`, `just sign-bootstrap-config`)
is new: nothing could sign a config before.

**Limits, same as the native clients:** a response above 8 MiB fails (the
tunnel client's cap), so a large attachment cannot be fetched through the
tunnel, and each request dials a tunnel of its own.

**Deployed on the test stack** (`just deploy-test-obfs`,
`infra/test-stack/deploy-obfs-proxy.sh`; the first time this service ran on any
server): REALITY on 8444 and Shadowsocks-2022 on 8388, relaying to a
loopback-only plain listener in the test vhost, the config signed on the
developer's machine and served at `/bootstrap.json`. The script restarts nothing
else and leaves the web client alone.

**Verified:** host tests through a real Shadowsocks listener and the real
`obfs-proxy` relay, for a request and for the socket; `lakko-transport` tests.
From a Mac over the public internet, `live_every_transport_reaches_the_test_stack`
fetched the config over DoH, verified it against the anchor, and through REALITY
and through Shadowsocks alone got `200` from auth and `401` from the SFU for a
made-up admission token, which is the SFU itself answering a socket that came
through the tunnel. The app ran against a local `obfs-proxy` with about 1450
requests through it, no failure, journal writes among them, then against the
stack with the real pin: it armed over DoH and the server took 121 tunnels in
two minutes (119 REALITY, 2 Shadowsocks), one per request.

**Group call through the tunnel (2026-10-31, macOS debug build, the setting on,
against the test stack):** the desktop app and a second account in a group
call. During the call the app's process held TCP connections to the server on
the REALITY port 8444 and on no other port, while the SFU forwarded audio and
video between both peers over UDP with no loss reported in the sampled seconds.
Sound and picture as a person perceives them are not recorded here.

**Found in the same run:** every voice and video message failed with
`blob-hash-mismatch`. WebKit hands a `Blob` request body to a custom scheme as a
stream, and wry reads it empty: on the macOS probe page a `Blob` arrived as 0
bytes through XHR and through `fetch`, at 64 KiB and 3 MiB, and the same size as
bytes arrived whole. The upload now sends bytes. The probe page keeps this
measurement. Separately, a media bubble's cleanup read a parent getter that throws
during teardown, which stopped the route change: the chats would not switch until
the app restarted. The cleanups now release the last key they saw.

The first take after each launch was lost: the macOS webview answers `prompt`
to the Permissions API on every launch while the system grant stands, so the
recorder read a stream that arrived in 53 ms as a prompt and released it. A grant
under a pointer still down now records. Confirmed on the app.

The same run spent the `discovery-lookup` quota (300 a day) with nobody searching.
The introduction and Everyone publication evaluates one OPRF term per word prefix,
up to 64 and a token each, and web and Android kept the outputs only at the end.
Discovery's address limit (burst 10) refused the eleventh, the outputs were lost,
and the five-minute tick paid for the same terms again without ever finishing.
All three clients now keep each output as it arrives and wait once on a `429`; on
iOS and Android the Everyone step keeps them too. A finished publication spends
nothing on later runs. Through the tunnel every client shares `127.0.0.1`, so one
person's publication draws on the budget of all (the limit named above).

**Not done:** nothing here ran on Windows or Linux. WebTransport has no
listener configured; MASQUE stays unfit for this (ADR-0026).

**Found running it:** through the tunnel every client reaches the server from
`127.0.0.1`, so per-address limits count all tunnel users as one address. A real
deployment needs those limits to treat the relay differently; not built. The
discovery lookup answered `429` to this one client on the stack, whose env file
does not carry the raised discovery limits, so that answer is not shown to come
from the tunnel.

**Found on the first run with an account's real journals (2026-10-31):** a
REALITY stream lost data on any socket read above 4096 bytes, which is all
rustls takes per `read_tls`, so a response of more than about 4 KiB failed
(`no header terminator`) or arrived cut off, and one group's poll failed every
time. The fix feeds rustls the whole read, on both sides and in both handshake
drivers, and `tunneled_request` refuses a body shorter than its `Content-Length`,
because a tunnel that dies mid-response ends the read like a close does.
`reality_tunnel_carries_a_large_request_and_response` failed before the fix
with that same error. Shadowsocks has no such path.

### 15. Call pictures through a canvas on macOS (2026-11-07)

On the first desktop call with a working camera (macOS 27.2) the own preview
never appeared, although the element played (`readyState=4`, width 1280,
`paused=false`). Reproduced without Lakko or Tauri in a plain WKWebView test
app: every `<video>` played and could be drawn into a canvas, but its
`RenderVideo` layer in the window's layer tree had no hosted content, for a
file video as much as for a WebRTC track, and the same with the GPU process
for media turned off. Screen captures show no WebKit video on that Mac, in
Safari either, while QuickTime's video is captured; whether Safari shows
video there to the eye was not established. A canvas fed from the element
with `drawImage` on each frame shows the picture in the same window.

So the desktop build on a WebKit engine (`calls/video-canvas.ts`
`videoNeedsCanvas`: the desktop platform and an AppleWebKit user agent that
is not Chromium) draws each call picture (own camera, remote main and light
pictures) into a canvas laid over the `<video>`, which keeps the element's
class and keeps playing. Every other `<video>` a person sees (the shared
screen, profile videos and the profile editor, video notes and their
recording preview, GIFs in chats and the picker, video attachments and their
viewer, the pairing camera) gets a canvas BEHIND it in the same box
(`media/video-overlay.ts` `paintVideoBehind`): a video the engine does not put
on screen paints nothing, so its frames show through while its native
controls, its poster and the player's own buttons stay above and work. The
browser and the Windows build are unchanged. Unverified: anything on screen
in the Lakko window itself; the test app with Lakko's stylesheet showed the
call tile, the self view, a video note, a GIF, an avatar and a video with
native controls through their canvases.

### 16. Translation and transcription through a helper on macOS (2026-11-18)

The webview has no on-device translation, detection or speech recognition
(ADR-0082 section 1, web row), so the desktop app offered neither. The host
gains a component for it, macOS only (ADR-0082 note of 2026-11-18 is the
decision and the details):

- **`lakko-engines`**, a Swift program (`apps/desktop/macos-engines/
  main.swift`) that `just dev-desktop` builds with `swiftc` for macOS 26.4
  and arm64, copies into `Lakko.app/Contents/MacOS` next to the host and
  signs before the bundle. It runs Apple's `TranslationSession`,
  `SpeechAnalyzer` + `SpeechTranscriber` and `NLLanguageRecognizer`, and
  speaks one JSON object per line on its standard input and output. A child
  process rather than FFI, because the host crate forbids `unsafe`.
- **`engines.rs`** in the host: runs `lakko-engines --probe` while Tauri
  starts and gives the page a read-only `__LAKKO_SYSTEM_ENGINES__` global
  through an initialization script; starts the helper on the first request
  and keeps it; serves `/__host/engines/*` on the app scheme (capabilities,
  detect, translation state, translate, speech state, speech install,
  transcribe with 16 kHz mono PCM as the body, and opening
  System Settings > Language & Region for a translation pack). Only the
  fields of the operation reach the helper; text and audio stay in memory;
  the log names the operation and its outcome only.
- **`packs-blocked`** was true whenever anti-censorship was switched on (the
  tunnel's route not direct), and the speech-pack install route then refused.
  **Removed 2026-11-19 (maintainer, ADR-0082 note of that date):** packs are
  offered with anti-censorship on; the route is gone and the engines handler
  no longer takes the tunnel.
- The bundle's `Info.plist` gains `NSSpeechRecognitionUsageDescription`.
  On this Mac (macOS 27.2) transcription through `SpeechAnalyzer` ran
  without a permission prompt; the key is there for the system that asks.
- Windows and Linux: no helper; the probe reports nothing and the page says
  the features are not available on this device.

Built and host-tested (2026-11-18): the helper answered over its pipe from a
`cargo test` against the binary `just dev-desktop` built (detection,
translation state, a refused malformed recording, an unknown operation), and
by hand in a terminal (translation and speech states, an English recording
transcribed word for word); the running app logged both engines present. Not
seen on screen: the walk through the app's settings and a message menu
needed full-screen control, which was not approved during the session.

### 17. Passkeys through the operating system (2026-12-01)

**Status of this section:** decided by the maintainer on 2026-12-01 and
built the same day: the crate `apps/desktop/passkeys`, the host route
`src-tauri/src/passkeys.rs`, the `just dev-desktop` signing path, the AASA
in `infra/test-stack/deploy.sh` and the web client
(`apps/web/src/platform/host-passkeys.ts`, `auth/webauthn-client.ts`).
**Walked on 2026-12-01 on macOS** (this Mac, macOS 27.2, with Touch ID; the
dev build of `just dev-desktop` with the maintainer's macOS Development
profile and the Associated Domains entitlement, against `test.lakko.me`,
whose AASA had been deployed with both app ids and fetched the same day; no
`swcutil` developer mode): the app launched with the embedded profile and
the entitlement and without the hardened runtime; the "Protect your
account" step showed `Touch ID` and `Passkey`; `Touch ID`, after the
password screen, opened the system sheet, the passkey was created and the
server accepted it; after signing out, signing in with that passkey by
Touch ID worked (host log: create ok, get ok). **Not walked:** whether the
passkey stored keys (PRF), the action ceremonies (deleting a passkey or the
account), anything on Windows (the module has never run there); Linux is
unchanged. Every statement about Apple's or Microsoft's
behaviour below is taken from their documentation or forum answers read during
the reconnaissance, not measured here, unless it says otherwise.

**Why.** On 2026-11-30 the desktop app was given no passkeys at all
(`docs/ux/desktop.md` 9.1 as it read that day): the page runs from the app's
own scheme (`lakkoapp://localhost` on macOS, `http://lakkoapp.localhost` on
Windows and Linux), so the webview's WebAuthn refuses the relying-party id
of the deployment (for example `test.lakko.me`), and `services/auth` checks
the origin in `clientDataJSON` against `LAKKO_WEBAUTHN_RP_ORIGIN` plus
`LAKKO_WEBAUTHN_EXTRA_ORIGINS` (`services/auth/src/webauthn.rs`,
`load_webauthn`). The operating systems' own passkey APIs do not go through
the page's origin, so the host can run the ceremony for the deployment's
relying party, as the iOS and Android apps do. That rule of 2026-11-30 is
replaced by this section on macOS and Windows; on Linux it stays.

**Decisions (maintainer, 2026-12-01):**

1. The desktop app creates and uses passkeys for the deployment's relying
   party (rp id = the host of the configured API base) through the operating
   system: macOS AuthenticationServices, Windows `webauthn.dll`. Linux: none,
   unchanged (no passkey controls there).
2. The `unsafe` FFI lives in one new small crate, `lakko-desktop-passkeys`
   at `apps/desktop/passkeys/`, a path dependency of the host. The host
   crate keeps `unsafe_code = "forbid"`. The new crate is
   `#![deny(unsafe_code)]` with `#[allow(unsafe_code)]` only on the platform
   modules or items that call the OS, each `unsafe` block with a
   `// SAFETY:` comment: the pattern of `lakko-noise-wasm`, and CLAUDE.md's
   code-style exception list names it. Running the macOS ceremony in a Swift
   helper like `lakko-engines` (section 16) was set aside: the system sheet
   needs a presentation window of the calling process, and the app id Apple
   checks against `apple-app-site-association` is the calling process's, so
   a helper would need its own app bundle, its own App ID and profile and its
   own window.
3. The system sheet is attached to the main Lakko window (macOS: the
   `NSWindow` of the main webview window; Windows: its `HWND`), as a browser
   attaches it to its own window.

**Layout.**

- **`lakko-desktop-passkeys`** (pure Rust API, raw bytes, no base64;
  `lib.rs`, `common.rs`, `macos.rs`, `windows.rs`, `other.rs`):
  `availability()` reports `supported` (ceremonies can run on this OS
  version: macOS 13 and later; Windows when `webauthn.dll` reports API
  version 1 or later; it says nothing about the app's signing, so a Mac
  build without the entitlement reports `true` and fails every ceremony),
  the platform method (`TouchId` on macOS when an `LAContext` can evaluate
  the biometrics policy and reports `biometryType` Touch ID;
  `WindowsHello` on Windows through
  `WebAuthNIsUserVerifyingPlatformAuthenticatorAvailable`; none otherwise)
  and `prf` (macOS 15 and later; Windows API version 6 and later).
  `create` and `get` take the window and a request (rp id and name, user
  id, name and display name, challenge, the COSE algorithms of
  `pubKeyCredParams` in the server's order, excluded or allowed credential
  ids, attachment, user verification, resident key, timeout, the two PRF
  salts), validate it, and return the client data JSON, the credential id,
  the attestation object (create), the authenticator data, signature and
  user handle (get), transports, whether PRF was enabled (create) and the
  PRF outputs. Errors are `Cancelled`, `Excluded`, `NotSupported` and
  `Failed` with a short code that carries no user data.
  - macOS: `ASAuthorizationController` with
    `ASAuthorizationPlatformPublicKeyCredentialProvider` (third-party
    password managers such as Bitwarden are expected in the same sheet from
    macOS 14; not verified here), a delegate defined with `objc2`, run on
    the main thread and anchored to the main window's `NSWindow`, the result
    handed back over a channel; the system writes `clientDataJSON`. One
    ceremony at a time (a second answers `Failed("busy")`). The caller waits
    the request's timeout plus 60 s (chosen), then cancels the controller
    and answers `Cancelled`. `ASAuthorizationError` 1001 is `Cancelled`,
    1006 `Excluded`, 1010 `NotSupported`, any other `Failed("as-<code>")`
    (an app without the entitlement is expected to see 1004).
    `excludedCredentials` is set through `msg_send!` (the
    `objc2-authentication-services` 0.3 binding lacks it) and only when the
    request answers to the selector (macOS 14.4 and later); on an older Mac a
    registration does not exclude the account's existing passkeys. PRF is
    set only on macOS 15 and later.
  - Windows: `WebAuthNAuthenticatorMakeCredential` / `GetAssertion` from
    the `windows` crate the host already uses (0.62), run off the UI thread
    with the main window's `HWND`. The version of each options struct passed
    follows the API version `webauthn.dll` reports, by the version table in
    Microsoft's `webauthn.h`; newer fields are left zero and fields newer
    than an answer's version are not read. PRF (`bEnablePrf` at
    registration, the hmac-secret salts as PRF inputs at assertion) needs
    API version 6. HRESULTs map by the DOM-error table of `webauthn.h`
    (cancel, timeout or not found = `Cancelled`; `NTE_EXISTS` = `Excluded`;
    not supported = `NotSupported`). The crate writes `clientDataJSON`
    itself (below).
  - Linux and any other OS: the crate compiles to "nothing supported" and
    every ceremony answers `NotSupported`.
- **Host route** `src-tauri/src/passkeys.rs`, `POST /__host/passkeys/create`
  and `POST /__host/passkeys/get` on the app scheme, dispatched in
  `proxy.rs`, main window only (any other window gets `403`), blocking work
  off the async runtime as `device_key` does. The body is the options JSON
  exactly as `services/auth` returns it (`/webauthn/register/start`,
  `/webauthn/auth/start`, `/auth/action/start`) plus the two PRF salts
  (body at most 256 KiB, chosen); the answer is the credential JSON the web
  client already sends to the server (empty `extensions`) plus a separate
  `prf` block `{enabled, first, second}` that the page keeps and never
  forwards. Errors are `{"error": ...}`: `cancelled` and `excluded` `409`;
  `unsupported` `501`, or `404` when passkeys are off in this build;
  `refused-rp` `403`; `failed` `400` (bad request), `409` (a ceremony is
  already running; the host runs one at a time) or `502` (the system
  failed). **The host refuses a request whose rp id is not the host of its
  configured API origin** (`refused-rp`), so the page cannot ask for
  another site's passkeys. Logs carry the operation and its outcome word
  only: no rp id, user, credential id or bytes.
- **Page global** `window.__LAKKO_SYSTEM_PASSKEYS__ = { platform:
  "touch-id" | "windows-hello" | null, prf: bool }`, set by an
  initialization script as `__LAKKO_SYSTEM_ENGINES__` is (section 16), and
  only when all of these hold, decided once at start: the configured API
  origin is `https` on the default port (its host is the rp id);
  `availability()` says `supported`; and on macOS the bundle's Info.plist
  has `LakkoPasskeys` = true, which `just dev-desktop` writes only when it
  embedded a provisioning profile and signed with the Associated Domains
  entitlement. Never on Linux. Without the global the page behaves as on
  2026-11-30.
- **Web client** (`apps/web/src/platform/host-passkeys.ts` reads the
  global and calls the route; `apps/web/src/auth/webauthn-client.ts`): in
  the desktop app with the global, `registerPasskey`, `loginWithPasskey` and
  `assertAction` call the host route in place of `navigator.credentials`;
  their server half is unchanged. `isWebauthnAvailable()` is true in the
  desktop app exactly when the global exists, and every passkey control,
  including the "Protect your account" rows, follows it. Conditional
  mediation (passkey autofill on the sign-in field) has no host equivalent
  and answers unsupported in the desktop app. The "Protect your account"
  rows come from the global (`auth/protect/passkey-rows.ts`): `touch-id`
  gives `Touch ID`, `Passkey`; `windows-hello` gives `Windows Hello`,
  `Passkey`; no platform gives `Passkey` alone. The two desktop lines for
  where passkeys are unavailable (`settings.passkeys.desktop`,
  `desktop.passkey.needed`) now say "the Lakko app on this computer".

**Apple (macOS).** Passkeys from an app are tied to a domain through the
Associated Domains capability, which Apple's developer support says is
available to apps distributed with Developer ID as well as App Store apps
(Apple Developer Forums, thread 810598). The app must therefore:

- be signed with the entitlement `com.apple.developer.associated-domains`
  listing `webcredentials:test.lakko.me`,
  `webcredentials:test.lakko.me?mode=developer` and `webcredentials:lakko.me`,
  with `com.apple.application-identifier` = `<team>.me.lakko.desktop.dev`
  and `com.apple.developer.team-identifier` (file
  `apps/desktop/macos/Lakko.entitlements`);
- embed a provisioning profile for that App ID as
  `Contents/embedded.provisionprofile`. That a Mac app using this restricted
  entitlement will not launch without one is standard Apple behaviour,
  **not verified on this Mac**;
- be listed in the domain's `apple-app-site-association`: the test stack's
  `infra/test-stack/deploy.sh` writes `webcredentials.apps` with
  `<team>.me.lakko.dev` (iOS) **and** `<team>.me.lakko.desktop.dev`. A
  production AASA does not exist in the repository (production is not
  deployed).

`just dev-desktop`, when `LAKKO_DESKTOP_PROVISIONING_PROFILE` names a
profile (a macOS Development profile that lists this Mac, or a Developer
ID profile): checks that the profile is for `<team>.me.lakko.desktop.dev`
and allows Associated Domains (and stops otherwise, since macOS would refuse
to launch the app); embeds it; takes the team id from the profile's
`TeamIdentifier` (`LAKKO_APPLE_TEAM_ID` overrides) and fills the
entitlements template `apps/desktop/macos/Lakko.entitlements` with it;
signs with the certificate the profile names (its first
`DeveloperCertificates` entry: "Apple Development" for a Development
profile, "Developer ID Application" for a Developer ID one;
`LAKKO_DESKTOP_SIGN_IDENTITY` overrides); and writes `LakkoPasskeys` =
true. Without the profile it builds exactly as before (an "Apple
Development" identity or ad hoc) and the app shows no passkey controls.
Both profile kinds are handled by the recipe; only a Development profile
has been used (the walk above). The hardened runtime stays off; the app
launched that way with a Development profile; with a Developer ID profile it
is **unverified**. The same profile is expected to give the
keychain entitlement the Secure Enclave key of section 2 needs (`-34018`
unsigned); not verified. For development, Apple's engineers
describe `webcredentials:<domain>?mode=developer` together with
`sudo swcutil developer-mode -e 1` on the Mac, so the system reads the AASA
from the domain instead of Apple's cache; the walk of 2026-12-01 did not
need it.

**Windows.** No portal step and no domain association: `webauthn.dll` takes a
`clientDataJSON` the caller writes, and no Microsoft document read during the
reconnaissance describes a check of the calling program against the domain
(not verified on a current Windows). The crate writes exactly
`{"type":"webauthn.create"|"webauthn.get","challenge":"<base64url, no
padding>","origin":"https://<rp id>","crossOrigin":false}`, which equals the
`LAKKO_WEBAUTHN_RP_ORIGIN` the test stack sets (`https://test.lakko.me`), so
`services/auth` accepts it with no change; the origin check there is not
relaxed. A consequence of the Windows API, not of Lakko: any program running
as the person can ask Windows Hello for an assertion for the domain, and the
person's confirmation in the Windows Hello sheet is the only gate; the
`refused-rp` rule binds Lakko's own page, not other programs. Windows builds
are still unsigned (decision 9.5).

**What `services/auth` checks.** Unchanged. On macOS the system writes the
origin `https://<rp id>` into `clientDataJSON` (Apple's behaviour as the iOS
client relies on it today, `WebauthnRegistration.swift` and
`WebauthnAssertion.swift` pass the system's bytes through; not run from the
desktop app), so both the sign-in core and the action-binding core accept it.
Found while designing this and unrelated to the desktop: the action-binding
core (`services/auth/src/webauthn_action.rs`) was built with the primary
origin only, so Android's action ceremonies (`android:apk-key-hash:` origin)
would fail there; fixed in commit `5802ce367` (`load_action_core` now adds
`LAKKO_WEBAUTHN_EXTRA_ORIGINS`), unit-tested, not yet deployed to the test
stack, not walked on a device.

**PRF (passkeys that restore keys, ADR-0072).** Asked for only where the OS
has it: macOS 15 and later (`ASAuthorizationPublicKeyCredentialPRFAssertionInput`
is macOS 15.0+ in Apple's reference; the app itself runs from macOS 11.0,
`LSMinimumSystemVersion` in the justfile), and on Windows when
`WebAuthNGetApiVersionNumber` reports API version 6 or later
(`bEnablePrf`, `pHmacSecretSaltValues`). Elsewhere `prf` is false and a passkey is made
without keys, the outcome a browser without PRF already has. **Unverified:**
whether web, iOS, macOS and Windows give the same PRF output for one passkey
and one salt (the browser and Windows apply the WebAuthn PRF-to-hmac-secret
step; whether every path agrees has not been measured); whether Windows Hello
platform passkeys answer PRF at all; a forum report that local and hybrid PRF
outputs differed on Apple systems before macOS 15.4 / iOS 18.4.

**Linux.** No system passkey API is used; `availability()` reports nothing,
the global is not set, and the page keeps the rule of 2026-11-30
(`docs/ux/desktop.md` 9.1).

**Not verified (as of 2026-12-01):** any ceremony on Windows (the Windows
module has not run on Windows at all); on macOS, PRF (whether a passkey made
here stores keys), the action ceremonies, a Mac without Touch ID, and the
app launching with a Developer ID profile and no hardened runtime; that a
Mac app with the Associated Domains entitlement needs an embedded profile to
launch at all (not tried without one); the macOS 13 floor the crate takes for `supported`; the error code a build
without the entitlement gets (1004 is expected); the API version a given
Windows reports and the struct versions the crate derives from it; PRF on
either OS. Seen on macOS 27.2 on 2026-12-01: Touch ID detected, a passkey
created and used, the AASA with the desktop app id accepted.

**What the maintainer must do (Apple; nothing for Windows).** Register an App
ID for `me.lakko.desktop.dev` with the Associated Domains capability (and,
when the Secure Enclave key is built, keychain access); create a
provisioning profile for it: a macOS Development profile listing the Mac
for development (done 2026-12-01, the profile the walk used) and a
Developer ID profile for distribution; point
`LAKKO_DESKTOP_PROVISIONING_PROFILE` at it with the certificate it names in
the keychain; deploy the test stack so the AASA lists the desktop id (done
2026-12-01); on the Mac, only if the `?mode=developer` route is needed,
`sudo swcutil developer-mode -e 1`. A
release bundle id for the desktop app does not exist yet; it will need the
same.

**Invariants.** #2 and #5 unchanged (the server sees the same ceremony
messages it sees from a browser). #4: there is no fallback; where the host
cannot run a ceremony the page shows the unavailable state, never a weaker
path. #7 unchanged (a passkey is an account credential kept by the OS or a
password manager, not the device key of section 2). For `lakko-security`
before merge: the `unsafe` in `lakko-desktop-passkeys`, the host route (who
may call it, the `refused-rp` rule, what reaches the logs) and the
`clientDataJSON` the Windows path writes.

## Alternatives

- **B. A proxy for every wasm call.** The host holds the MLS objects and every
  wasm export becomes an async IPC command. Rejected: about 285 exports and
  hundreds of synchronous call sites become asynchronous, the ADR-0040 /
  ADR-0077 disciplines stay in TypeScript but now around remote handles, call
  media still seals in the webview, and the security gain over the decision is
  small (the webview still holds decrypted messages and the call keys).
- **C. The client logic in Rust in the host.** A new Rust application layer
  (chats, device sync, contacts, channels) with the web screens as a view.
  Rejected for now as the largest option: a fourth implementation of every
  client discipline. It stays the way to get one copy of those disciplines for
  all clients, and would deserve its own ADR.
- **The website in a window, no host work.** Rejected: a browser's key
  storage, no tunnel, no process outliving the window, no notifications
  without Web Push (which a webview does not have).
- **macOS from the iOS SwiftUI code, Tauri for Windows and Linux.** Not chosen
  by the maintainer: a fourth UI code base and macOS slices for
  `LakkoCore.xcframework` and the SFrame library.
- **Electron.** Rejected in ADR-0002 (a bundled Chromium and Node in the
  process).

## Consequences

- **Positive:** one copy of the screens and the messaging logic for web and
  desktop; the device key off the disk image; the anti-censorship tunnel on
  the desktop; a desktop that receives while its window is closed; nothing in
  `lakko-mls` changes (invariant #3 and G-39 untouched).
- **Negative:** each OS's webview engine becomes a supported browser the
  project has to test, and on Linux calls may not work at all (unverified);
  Tauri and its plugins are new dependencies (supply chain); the desktop
  inherits every web-client limitation (MLS state in a webview, decrypted
  messages in the webview process).
- **Neutral:** the web client gains a `platform/` module and a desktop build
  mode; the server side is unchanged (requests arrive from the host's HTTP
  client instead of a browser).

**Invariants touched:** #4 (an armed tunnel never falls back to direct, a
missing key store never falls back to a file), #7 (section 9.2), #2 and #5
unchanged (the host is a transport, not a server). For `lakko-security` before
merge: the URI handler (what it forwards, to where), the host-side key and its
commands (who may ask to decrypt), the TUF root pinning, and the `lakko://`
secret handling.

## References

- [ADR-0002](0002-rust-core.md), [ADR-0026](0026-anti-censorship-wiring.md),
  [ADR-0038](0038-update-available-notice.md), [ADR-0040](0040-durable-pending-commit-outbox.md),
  [ADR-0071](0071-codec-header-in-the-clear.md), [ADR-0077](0077-account-binding-and-store-gate.md)
- [`docs/ux/desktop.md`](../ux/desktop.md)
- [Tauri 2](https://tauri.app/)
- Section 17: Apple Developer Forums threads
  [810598](https://developer.apple.com/forums/thread/810598) (passkeys and
  Associated Domains for Developer ID apps),
  [737810](https://developer.apple.com/forums/thread/737810) (application
  identifier and AASA for a macOS passkey app),
  [743890](https://developer.apple.com/forums/thread/743890) (`?mode=developer`
  and `swcutil developer-mode`); Microsoft Learn, `WEBAUTHN_CLIENT_DATA` and
  `WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS`
