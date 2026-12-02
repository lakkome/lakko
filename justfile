# SPDX-License-Identifier: AGPL-3.0-or-later
# SPDX-FileCopyrightText: 2026 Lakko Contributors

# Default target — list available recipes.
default:
    @just --list

# Cargo check across the entire workspace, all targets.
check:
    cargo check --workspace --all-targets --all-features

# Run all tests across the workspace.
test:
    cargo test --workspace --all-features

# Run clippy with our lint config and treat warnings as errors.
lint:
    cargo clippy --workspace --all-targets --all-features -- -D warnings

# Auto-format the entire codebase.
fmt:
    cargo fmt --all

# Verify formatting in CI mode (does not modify files).
fmt-check:
    cargo fmt --all --check

# Run cargo-deny for license / advisory / source policy checks.
audit:
    cargo deny check

# Verify SPDX headers on every file in the repo (REUSE 3.0 compliance).
reuse:
    reuse lint

# Regenerate prost-generated Rust types from `schemas/`.
# Wired via `crates/lakko-proto/build.rs` (uses `protox`, no protoc required).
regen-proto:
    cargo build -p lakko-proto

# Regenerate Swift + Kotlin bindings from lakko-ffi-uniffi.
#
# Phase 1.15a: drives the **crate-local** `uniffi-bindgen` bin
# (in `crates/lakko-ffi-uniffi/src/bin/uniffi-bindgen.rs`) instead
# of a floating `cargo install uniffi-bindgen`. The bin compiles
# against the same workspace `Cargo.lock` as the cdylib, so the
# bindgen and the runtime can never drift across a UniFFI minor
# release.
#
# `os()` resolves to `linux` / `macos` / `windows`; we pick the
# matching dynamic-library extension so the recipe runs on any
# of the three host targets.
lib_ext := if os() == "macos" { "dylib" } else if os() == "windows" { "dll" } else { "so" }

regen-bindings:
    cargo build -p lakko-ffi-uniffi --release
    cargo run -p lakko-ffi-uniffi --bin uniffi-bindgen --release -- \
        generate \
        --library target/release/liblakko_ffi_uniffi.{{lib_ext}} \
        --language swift \
        --out-dir target/bindings/swift
    cargo run -p lakko-ffi-uniffi --bin uniffi-bindgen --release -- \
        generate \
        --library target/release/liblakko_ffi_uniffi.{{lib_ext}} \
        --language kotlin \
        --out-dir target/bindings/kotlin
    # Phase 1.15b — fan the Kotlin tree out into the Gradle
    # module's source set so `:lakko-core:assembleDebug` picks
    # it up. The generator drops files under
    # `target/bindings/kotlin/uniffi/lakko_ffi_uniffi/`; mirror
    # that path under `apps/android/lakko-core/src/main/kotlin/`
    # (gitignored on the Android side — regenerated on every
    # `regen-bindings`).
    @mkdir -p apps/android/lakko-core/src/main/kotlin
    @rm -rf apps/android/lakko-core/src/main/kotlin/uniffi
    @cp -R target/bindings/kotlin/uniffi apps/android/lakko-core/src/main/kotlin/uniffi

# Smoke-build all fuzz targets on stable (verifies harnesses compile).
# Real fuzzing requires nightly + cargo-fuzz; see `just fuzz <crate> <target>`.
fuzz-check:
    cargo check --manifest-path crates/lakko-mls/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-proto/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-contacts/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-channels/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-calls/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-transport/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-tuf/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-transparency/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-call-jwt/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-backup/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-attest/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-moderation/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-sync/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-push/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-attachments/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-auth-token/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-mnemonic/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-ds-proof/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-anon-token/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-anon-cred/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-device-link/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-feed/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-vault/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-export/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-circle/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-ballot/fuzz/Cargo.toml
    cargo check --manifest-path crates/lakko-l10n/fuzz/Cargo.toml
    cargo check --manifest-path services/sfu/fuzz/Cargo.toml

# Build `lakko-ffi-wasm` for `wasm32-unknown-unknown`. CI runs this
# too; keep it locally for fast feedback when changing the
# wasm-bindgen surface or any dep in the wasm graph.
# Requires `rustup target add wasm32-unknown-unknown` once.
wasm-build:
    cargo build -p lakko-ffi-wasm --target wasm32-unknown-unknown

# Run a single fuzz target with cargo-fuzz on nightly.
# Prerequisites (one-time):
#   rustup toolchain install nightly
#   cargo install cargo-fuzz
# Examples:
#   just fuzz crates/lakko-mls/fuzz mls_message
#   just fuzz services/sfu/fuzz       client_frame_decode
fuzz fuzz_dir target:
    cargo +nightly fuzz run --fuzz-dir {{fuzz_dir}} {{target}} -- -max_total_time=300

# Run every fuzz target for a bounded budget — what the
# nightly `fuzz-quick` workflow does in CI, but locally.
# Use this before pushing a parser-touching change.
# Optional filter: `just fuzz-quick lakko-tuf` runs only
# the lakko-tuf crate; `just fuzz-quick "" 30` runs every
# target for 30 s each.
fuzz-quick crate='' duration='60':
    ./tools/local-fuzz-run "{{crate}}" "{{duration}}"

# List all available fuzz targets across the 9 fuzz crates.
fuzz-list:
    @echo "lakko-mls:"
    @ls crates/lakko-mls/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-proto:"
    @ls crates/lakko-proto/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-contacts:"
    @ls crates/lakko-contacts/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-channels:"
    @ls crates/lakko-channels/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-transport:"
    @ls crates/lakko-transport/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-tuf:"
    @ls crates/lakko-tuf/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-transparency:"
    @ls crates/lakko-transparency/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-call-jwt:"
    @ls crates/lakko-call-jwt/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-backup:"
    @ls crates/lakko-backup/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-attest:"
    @ls crates/lakko-attest/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-moderation:"
    @ls crates/lakko-moderation/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-sync:"
    @ls crates/lakko-sync/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-push:"
    @ls crates/lakko-push/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-attachments:"
    @ls crates/lakko-attachments/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-auth-token:"
    @ls crates/lakko-auth-token/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-mnemonic:"
    @ls crates/lakko-mnemonic/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-feed:"
    @ls crates/lakko-feed/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-vault:"
    @ls crates/lakko-vault/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-export:"
    @ls crates/lakko-export/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-circle:"
    @ls crates/lakko-circle/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-ballot:"
    @ls crates/lakko-ballot/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-l10n:"
    @ls crates/lakko-l10n/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'
    @echo "lakko-svc-sfu:"
    @ls services/sfu/fuzz/fuzz_targets/ | sed 's/\.rs$//' | sed 's/^/  /'

# ADR-0061 interface catalog: validate the English source and every
# translation under l10n/catalog (syntax, arguments, plural forms,
# translator comments). Prints per language what is missing and which
# security-critical strings still wait for review.
l10n-check:
    #!/usr/bin/env bash
    set -euo pipefail
    cargo run -q -p lakko-l10n-tool -- check
    out="$(mktemp -d)"
    cargo run -q -p lakko-l10n-tool -- compile --out "$out" >/dev/null
    rm -f "$out/bundle-payload.json"
    for dest in apps/web/src/l10n/catalog apps/ios/Lakko/Resources/L10n apps/android/app/src/main/assets/l10n; do
        diff -r -q "$out" "$dest" >/dev/null || { echo "stale: $dest (run just l10n-compile)"; rm -rf "$out"; exit 1; }
    done
    cargo run -q -p lakko-l10n-tool -- android-locales --out "$out/locales_config.xml" >/dev/null
    diff -q "$out/locales_config.xml" apps/android/app/src/main/res/xml/locales_config.xml >/dev/null \
        || { echo "stale: locales_config.xml (run just l10n-compile)"; rm -rf "$out"; exit 1; }
    cargo run -q -p lakko-l10n-tool -- ios-infoplist --out "$out/InfoPlist" >/dev/null
    diff -r -q "$out/InfoPlist" apps/ios/Lakko/Resources/InfoPlist >/dev/null \
        || { echo "stale: apps/ios/Lakko/Resources/InfoPlist (run just l10n-compile)"; rm -rf "$out"; exit 1; }
    rm -rf "$out"
    echo "compiled catalogs up to date"

# ADR-0061: compile l10n/catalog into what each client embeds (source.json
# + one compiled <lang>.json per translation, Android's locales_config.xml,
# iOS InfoPlist.strings for the permission prompts). The outputs are committed so
# Xcode, Gradle and Vite need no Rust step; run this after every catalog
# edit (l10n-check fails when the committed outputs are stale).
l10n-compile:
    #!/usr/bin/env bash
    set -euo pipefail
    out="$(mktemp -d)"
    cargo run -q -p lakko-l10n-tool -- compile --out "$out"
    for dest in apps/web/src/l10n/catalog apps/ios/Lakko/Resources/L10n apps/android/app/src/main/assets/l10n; do
        rm -rf "$dest" && mkdir -p "$dest"
        cp "$out"/*.json "$dest"/
        rm -f "$dest/bundle-payload.json"
    done
    rm -rf "$out"
    cargo run -q -p lakko-l10n-tool -- android-locales --out apps/android/app/src/main/res/xml/locales_config.xml >/dev/null
    # iOS permission prompts: one <lproj>.lproj/InfoPlist.strings per language,
    # picked up by XcodeGen as a localized variant group.
    rm -rf apps/ios/Lakko/Resources/InfoPlist
    cargo run -q -p lakko-l10n-tool -- ios-infoplist --out apps/ios/Lakko/Resources/InfoPlist >/dev/null
    echo "l10n compiled into the web, iOS and Android resources"

# Audit-pack drift gate — every numbered invariant in
# docs/security/{calls,transport,mls-state-machine}.md
# must have a matching row in invariant-index.md, and
# vice versa.
audit-index-check:
    ./tools/audit-index-check

# ADR-0078 section 11 - no service log line at info or above names an
# identifier (account, key, journal, mailbox, call, room, channel, push id,
# device, token, blob), and every TraceLayer records the route template.
# The source lint over every service plus the capture layer's own tests;
# the capture tests that drive real routes are DB-gated in the services
# (`cargo test -p lakko-svc-discovery log_capture`, `-p lakko-svc-ds`).
log-lint:
    cargo test -p lakko-log-hygiene --all-features

# Public API that nothing in the shipping code calls.
#
# A feature can be fully written, correct and tested, and still
# never run because no caller exists — invisible in review, since
# the function reads fine. Three such defects landed in one day
# (2026-09-22): `setTurnClient` on both natives (calls between
# networks never connected) and `uploadFromCache` on all three
# clients (the backup was never refreshed).
#
# Reports CANDIDATES, not verdicts: protocol conformances,
# reflection and future-facing APIs land here legitimately. Read
# each one. NOT a CI gate — the list needs judgement.
#
#     just dead-seams            # everything
#     just dead-seams --lang ios # one platform
dead-seams *args:
    python3 tools/dead-seams/dead_seams.py {{args}}

# Codespeak spec-drift gate — a covered module `X.<ext>` has a
# sibling behavioral spec `X.sc.md` (see the `spec` skill); this
# fails when a covered source file changes without its spec.
# Only inspects modules that already have a `.sc.md`, so coverage
# grows one module at a time. Pass a git range in CI:
#   just spec-check origin/main...HEAD
spec-check range='':
    ./tools/spec-drift-check.sh {{range}}

# Host-side validation of the SFrame native shim — runs the
# `apps/shared/sframe-bridge/build.sh` round-trip suite on the
# dev box. Builds the lakko-sframe-native staticlib + compiles
# the N-3 bridge + test harness, then exercises eight assertions:
# single-sender round-trip, AAD-binding, multi-sender cache,
# bad-seed rejection, ciphertext-body tamper, counter monotonicity
# with out-of-order delivery, per-call-key isolation, payload-
# size extremes (1 B / 80 B / 1500 B / 64 KiB). Closes the host-
# side half of the N-{4,5}-validate sub-sprint; the full dual-
# simulator / dual-emulator E2E lives in G3-4-mobile.
test-sframe-bridge:
    apps/shared/sframe-bridge/build.sh

# Build + run the host test of the receiver playout-delay setter
# (`apps/shared/sframe-bridge/receiver-delay.h`, ADR-0070 note of
# 2026-10-12): the vtable-slot calls land on the slots the engine's header
# declares, with the argument and return conventions a C++ compiler gives
# them, on an absolute and on a relative vtable, and the probe tells an
# answer that is not Lakko's (everything stops) from a stale record of one
# receiver (that receiver is skipped). Built at -O2 and -O0, and for x86_64
# as well on an arm64 Mac with Rosetta. Needs no Rust archive. What it
# cannot show is the layout of the shipped binaries; that is the image
# identity pin in each platform shim.
test-receiver-delay:
    bash apps/shared/sframe-bridge/test-receiver-delay.sh

# Both host tests of apps/shared/sframe-bridge.
test-sframe-bridge-all: test-sframe-bridge test-receiver-delay

# The web client: both type checks (the app, and the browser tests in
# `playwright/`, which the app's tsconfig does not cover), the unit tests and
# the browser tests (Chromium and WebKit, and Firefox for the one-to-one
# call). Needs `apps/web/wasm` (`npm run build:wasm:dev`) and the Playwright
# browsers (`npx playwright install chromium webkit firefox`); the group-call
# spec builds and starts `lakko-svc-sfu` from this tree itself.
web-check:
    cd apps/web && npm run typecheck && npm run typecheck:e2e && npm test && npm run test:e2e

# Everything CI does — run locally before pushing.
ci: fmt-check lint test audit reuse fuzz-check audit-index-check spec-check log-lint web-check

# Build for all release targets (host platform only here; cross-builds via Nix).
build:
    cargo build --workspace --release

# ---- target/ housekeeping -------------------------------------------------
#
# `target/` accumulates incremental + cross-compile artifacts indefinitely.
# A workspace this size easily reaches 50+ GB after a few weeks of active
# work (debug + wasm + release + Android cross-targets + clippy + rustdoc all
# keep separate caches). The targets below clean specific subdirs so you
# don't have to remember the layout.
#
# After a full clean the next `cargo test --workspace` rebuilds ~10–15 GB
# (only what's actually exercised) instead of the 50+ GB the accumulated
# cache had grown to.
#
# Each target prints the size before + after so you see what was reclaimed.

# Nuke EVERYTHING under target/ (the heavy hammer).
#
# Tries `cargo clean` first (which walks the tree path-by-path and is
# friendlier to a running IDE — only deletes directories cargo itself
# owns). When that fails with "Directory not empty" — typically because
# RustRover / rust-analyzer holds inodes in target/debug/incremental —
# falls back to `rm -rf` on the whole tree, which is one atomic kernel
# unlink; open file handles in the IDE become orphaned (kernel keeps the
# pages until the IDE closes them) but the directory entry is gone.
clean-target:
    @echo "Before: $(du -sh target 2>/dev/null | cut -f1 || echo 'no target/')"
    @cargo clean 2>/dev/null || { \
        echo "cargo clean blocked (likely RustRover holds inodes) — falling back to rm -rf target/"; \
        rm -rf target; \
    }
    @echo "After: $(du -sh target 2>/dev/null | cut -f1 || echo 'no target/')"

# Clean only the wasm32 target tree — the second-largest cache after
# `debug/` and not exercised by `cargo test`. Run when you haven't touched
# the web client for a while.
clean-wasm:
    @echo "Before: $(du -sh target/wasm32-unknown-unknown 2>/dev/null | cut -f1 || echo 'absent')"
    rm -rf target/wasm32-unknown-unknown
    @echo "wasm32-unknown-unknown removed."

# Clean Android cross-compile targets. Only generated by a real Android
# build (Gradle or `cargo build --target aarch64-linux-android`), so this
# is safe to drop on a Mac that only runs the web + service backend.
clean-android:
    @echo "Before:"
    @du -sh target/aarch64-linux-android 2>/dev/null || true
    @du -sh target/x86_64-linux-android 2>/dev/null || true
    rm -rf target/aarch64-linux-android target/x86_64-linux-android
    @echo "Android cross-targets removed."

# Clean only the release/ tree. Useful when you just did `just regen-bindings`
# (which forces a release build of `uniffi-bindgen`) and don't plan to
# regenerate bindings again soon.
clean-release:
    @echo "Before: $(du -sh target/release 2>/dev/null | cut -f1 || echo 'absent')"
    rm -rf target/release
    @echo "release/ removed."

# Full reclaim — empties the cargo workspace target/ (the bulk; grows to
# ~60-70GB / ~350k files after a few feature arcs) AND the out-of-workspace
# fuzz-crate targets (~3GB). Everything removed is reproducible from source;
# the next native / web build needs a one-time binding regen (`just
# build-ios` / `just regen-bindings` / `npm run build:wasm`). Run at ADR /
# big-feature boundaries — NOT mid-feature (it forces a full rebuild).
clean-all:
    @echo "Before: $(du -sh target 2>/dev/null | cut -f1 || echo 'absent') workspace + fuzz targets"
    cargo clean
    rm -rf crates/*/fuzz/target services/sfu/fuzz/target
    @echo "target/ + out-of-workspace fuzz targets removed."

# Clean clippy + doc caches — they each keep separate incremental trees
# from the main debug build. Safe to drop; next `just lint` / `cargo doc`
# rebuilds.
clean-aux:
    @echo "Before:"
    @du -sh target/clippy 2>/dev/null || true
    @du -sh target/doc 2>/dev/null || true
    rm -rf target/clippy target/doc
    @echo "clippy/ + doc/ removed."

# Show the target/ subdir breakdown so you can decide which `clean-*` to
# run. Mirrors what the macOS Storage panel shows.
target-size:
    @echo "Total: $(du -sh target 2>/dev/null | cut -f1 || echo 'no target/')"
    @echo "Top-level breakdown:"
    @du -sh target/* 2>/dev/null | sort -h -r | head -10 || echo "  (target/ is empty)"

# ---- Local dev (on your machine) ------------------------------------------

# Bring up the WHOLE backend stack (MariaDB + auth + ds + storage +
# discovery + push-gw + channels) via Docker Compose. One command, every
# service a client needs for the core flow. See infra/docker/README.md.
stack-up:
    docker compose -f infra/docker/docker-compose.yml up --build -d
    @echo ""
    @echo "Stack up. Services on 127.0.0.1: auth:8081 ds:8082 storage:8083"
    @echo "  discovery:8084 push-gw:8085 channels:8086 (db:3306)."
    @echo "  Logs: just stack-logs   Down: just stack-down"

# Tear the full stack down (keeps the DB + blob volumes).
stack-down:
    docker compose -f infra/docker/docker-compose.yml down

# Tear the full stack down AND wipe the DB + blob volumes.
stack-down-clean:
    docker compose -f infra/docker/docker-compose.yml down -v

# Follow logs from every service in the full stack.
stack-logs:
    docker compose -f infra/docker/docker-compose.yml logs -f

# Bring up an ephemeral MariaDB via docker/podman for local dev. Stop it
# with `just dev-mariadb-stop`. Data is not persisted across stops.
# Requires `docker` OR `podman` on PATH.
dev-mariadb:
    @command -v docker >/dev/null 2>&1 && CONTAINER=docker || CONTAINER=podman; \
    $CONTAINER run -d --rm --name lakko-mariadb-dev \
        -p 3306:3306 \
        -e MARIADB_ROOT_PASSWORD=dev \
        -e MARIADB_DATABASE=lakko \
        -e MARIADB_USER=lakko \
        -e MARIADB_PASSWORD=devpass \
        docker.io/library/mariadb:11
    @echo ""
    @echo "MariaDB starting on 127.0.0.1:3306. Wait ~5s, then:"
    @echo '  export DATABASE_URL="mysql://lakko:devpass@127.0.0.1:3306/lakko"'
    @echo "  just dev-auth"

# Stop the local dev-MariaDB container.
dev-mariadb-stop:
    @command -v docker >/dev/null 2>&1 && CONTAINER=docker || CONTAINER=podman; \
    $CONTAINER stop lakko-mariadb-dev || true

# Run auth service locally via `cargo run` (not the release binary).
# Env vars come from `.env` in the workspace root via dotenvy — copy
# `.env.example` → `.env` before the first run.
dev-auth:
    cargo run -p lakko-svc-auth

# Run the Delivery Service locally. Reads `LAKKO_DS_DATABASE_URL` from
# `.env` (separate database `lakko_ds` — see `.env.example`).
dev-ds:
    cargo run -p lakko-svc-ds

# Run the storage service locally. Filesystem-backed; default blob root
# is `./target/dev-blobs` (override via `LAKKO_BLOB_DIR`).
dev-storage:
    cargo run -p lakko-svc-storage

# Run the discovery service locally. Reads
# `LAKKO_DISCOVERY_DATABASE_URL` from `.env` (separate database
# `lakko_discovery` — see `.env.example`).
dev-discovery:
    cargo run -p lakko-svc-discovery

# Run the push gateway locally. Reads `LAKKO_PUSH_GW_DATABASE_URL`
# from `.env` (separate database `lakko_push_gw`). Phase 1.6 ships
# only `LogOnlyProvider` — no real APNs / FCM / VAPID delivery yet.
dev-push-gw:
    cargo run -p lakko-svc-push-gw

# Run the channels service locally. Reads
# `LAKKO_CHANNELS_DATABASE_URL` from `.env`; if unset the service
# falls back to the in-memory store (state is lost on restart —
# fine for dev / tests, not for the VPS).
dev-channels:
    cargo run -p lakko-svc-channels

# Run the GIF proxy locally (ADR-0047 §4) on 127.0.0.1:8091. Needs
# LAKKO_SESSION_TOKEN_SECRET in .env (the same value dev-auth uses). Without
# LAKKO_GIF_GIPHY_API_KEY every /gifs route answers 503, which the clients
# map to a hidden GIF tab; set a GIPHY key in .env to search for real.
dev-gif-proxy:
    cargo run -p lakko-svc-gif-proxy

# Run the moderation service locally (ADR-0099) on 127.0.0.1:8100. Reads
# LAKKO_MODERATION_DATABASE_URL from .env (unset: reports in memory) and the
# shared LAKKO_ANON_TOKEN_MASTER_SECRET. Without LAKKO_MODERATION_LIST_PATH and
# LAKKO_MODERATION_ROOT_KEY reporting answers 503; make a test list with
# tools/moderation-root (keygen, dev-moderator, sign-list).
dev-moderation:
    cargo run -p lakko-svc-moderation

# Run the Rust SFU locally (ADR-0011). Requires LAKKO_SFU_JWKS_URL
# in .env (point it at a running dev auth service's JWKS, or the
# fixture JWKS from ci/sfu-e2e/). Set LAKKO_SFU_MEDIA_BIND to a
# local UDP socket to exercise media — either a concrete interface
# address (e.g. 192.168.1.20:43210, advertised as-is) or
# 0.0.0.0:43210 together with LAKKO_SFU_MEDIA_ADVERTISE_IP (the IP
# clients dial, e.g. 127.0.0.1 or your LAN IP; without it an
# unspecified bind refuses to start). Leave the bind unset for a
# signaling-only smoke.
dev-sfu:
    cargo run -p lakko-svc-sfu

# Run the web client (apps/web) dev server. Drives `wasm-pack` in
# `--dev` mode against `crates/lakko-ffi-wasm` first, then starts
# Vite on http://127.0.0.1:5173.
# Prerequisites (one-time):
#   rustup target add wasm32-unknown-unknown
#   cargo install wasm-pack
#   cd apps/web && npm install
dev-web:
    cd apps/web && npm run dev

# Build the web client for the desktop app (ADR-0085) into apps/web/dist,
# which the desktop binary embeds at compile time. Run before dev-desktop
# whenever the web client changed. This is the dev and test build: its token
# bucket refills on a take and the device-link answer limit is off, as on the
# test stack. A release build must not set either.
build-desktop-web:
    # The test stack's key-transparency log: the desktop host forwards
    # /api/transparency/ to test.lakko.me; the operator PUBLIC key is the one
    # the service generated on its first boot (infra/test-stack/README.md,
    # "Key-transparency log").
    cd apps/web && VITE_LAKKO_PLATFORM=desktop VITE_LAKKO_SFU_URL="${VITE_LAKKO_SFU_URL:-wss://test.lakko.me/sfu}" VITE_LAKKO_DEVICE_LINK_ANSWER_LIMIT=off VITE_LAKKO_ANON_TOKEN_REFILL=on-demand VITE_LAKKO_TRANSPARENCY_URL="${VITE_LAKKO_TRANSPARENCY_URL:-/api/transparency}" VITE_LAKKO_TRANSPARENCY_OPERATOR_KEY="${VITE_LAKKO_TRANSPARENCY_OPERATOR_KEY:-unspsZmpC6sM1DjKphTbBH1RlhuelkunjLkEv7nWJZQ=}" npm run build
    # The desktop app embeds its own copy: a browser build for the test
    # deploy writes the same `dist/` and must not end up inside the app
    # (seen 2026-11-07).
    rsync -a --delete apps/web/dist/ apps/web/dist-desktop/

# Build, sign and run the desktop app (macOS debug build).
#
# The binary runs from a minimal `Lakko.app` bundle in the debug target
# directory, registered with Launch Services: macOS attributes system
# notifications to an app by its bundle, so a bare binary cannot show them as
# Lakko (ADR-0085 section 5). The bundle is started through Launch Services
# (`open`), not as a child of this shell: macOS asks for the camera and the
# microphone on behalf of the process responsible for the app, and a process
# started from a terminal (or from another app) is that program's
# responsibility. Started from Claude Code, whose bundle may use the
# microphone but not the camera, the camera was refused with no prompt
# (tccd: "requires entitlement com.apple.security.device.camera but it is
# missing for responsible=com.anthropic.claude-code"), 2026-11-07. The log
# goes to ~/Library/Logs/Lakko/lakko-desktop-dev.log and is followed here; Ctrl-C stops
# the app.
#
# The linker only ad-hoc signs a debug binary, with an identifier derived
# from its own hash, so after every rebuild macOS takes it for a new app and
# asks again for the login-keychain password the debug device-key fallback
# needs. Signing with a fixed identifier and a real certificate lets
# "Always Allow" survive rebuilds. The identity is the first
# "Apple Development" certificate in the keychain unless
# LAKKO_DESKTOP_SIGN_IDENTITY names one; with neither, the bundle runs
# ad-hoc signed, as before.
#
# Passkeys (ADR-0085 amendment of 2026-12-01): macOS lets an app use passkeys
# for test.lakko.me only when it is signed with the associated-domains
# entitlement and carries a provisioning profile that allows it. When
# LAKKO_DESKTOP_PROVISIONING_PROFILE names a provisioning profile for
# <team>.me.lakko.desktop.dev with Associated Domains (macOS Development,
# listing this Mac, or Developer ID), the profile is embedded, the app is
# signed with the certificate the profile names (LAKKO_DESKTOP_SIGN_IDENTITY
# overrides) and apps/desktop/macos/Lakko.entitlements, with the team id from
# LAKKO_APPLE_TEAM_ID or the profile, and its
# Info.plist says LakkoPasskeys = true, which is what makes the host offer
# passkeys to the page. The recipe stops if the profile is for another app id
# or lacks Associated Domains. Without the profile the bundle is built exactly
# as before and the page offers no passkeys. No hardened runtime: not needed
# to launch locally as far as known (unverified).
dev-desktop:
    #!/usr/bin/env bash
    set -euo pipefail
    # Anti-censorship pin of the test stack, when this machine deployed it
    # (`just deploy-test-obfs`). Without it the build says the setting is not
    # available and stays direct.
    if [[ -f "$HOME/.lakko/test-stack/trust-anchor" ]]; then
        export LAKKO_DESKTOP_BOOTSTRAP_TRUST_ANCHOR="$(cat "$HOME/.lakko/test-stack/trust-anchor")"
        export LAKKO_DESKTOP_BOOTSTRAP_DOH_DOMAIN=test.lakko.me
        export LAKKO_DESKTOP_BOOTSTRAP_CONFIG_PATH=/bootstrap.json
    fi
    cd apps/desktop/src-tauri
    cargo build
    id=me.lakko.desktop.dev
    app=target/debug/Lakko.app
    mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
    cp target/debug/lakko-desktop "$app/Contents/MacOS/lakko-desktop"
    # Apple's on-device translation and transcription (ADR-0082 note of
    # 2026-11-18): the helper the host starts, next to it in the bundle.
    swiftc -O -swift-version 5 -target arm64-apple-macos26.4 ../macos-engines/main.swift -o target/debug/lakko-engines
    cp target/debug/lakko-engines "$app/Contents/MacOS/lakko-engines"
    if [ ! -f "$app/Contents/Resources/icon.icns" ] || [ icons/icon.png -nt "$app/Contents/Resources/icon.icns" ]; then
        set_dir=$(mktemp -d)/icon.iconset
        mkdir -p "$set_dir"
        for s in 16 32 128 256 512; do
            sips -z $s $s icons/icon.png --out "$set_dir/icon_${s}x${s}.png" >/dev/null
            sips -z $((s * 2)) $((s * 2)) icons/icon.png --out "$set_dir/icon_${s}x${s}@2x.png" >/dev/null
        done
        iconutil -c icns "$set_dir" -o "$app/Contents/Resources/icon.icns"
    fi
    # Passkeys: with a provisioning profile, embed it and sign with the
    # entitlements and the profile's certificate; without one, build as before.
    profile="${LAKKO_DESKTOP_PROVISIONING_PROFILE:-}"
    passkeys_key=""
    entitlements=""
    rm -f "$app/Contents/embedded.provisionprofile"
    identity="${LAKKO_DESKTOP_SIGN_IDENTITY:-}"
    if [ -n "$profile" ]; then
        if [ ! -f "$profile" ]; then
            echo "ERR LAKKO_DESKTOP_PROVISIONING_PROFILE names no file: $profile" >&2
            exit 1
        fi
        # The profile names the certificate it was made for and its team: sign
        # with that certificate (Apple Development for a macOS Development
        # profile, Developer ID Application for a Developer ID one) unless
        # LAKKO_DESKTOP_SIGN_IDENTITY says otherwise.
        decoded=$(mktemp)
        security cms -D -i "$profile" > "$decoded"
        app_id=$(/usr/libexec/PlistBuddy -c 'Print :Entitlements:com.apple.application-identifier' "$decoded" 2>/dev/null || true)
        domains=$(/usr/libexec/PlistBuddy -c 'Print :Entitlements:com.apple.developer.associated-domains' "$decoded" 2>/dev/null || true)
        team="${LAKKO_APPLE_TEAM_ID:-$(/usr/libexec/PlistBuddy -c 'Print :TeamIdentifier:0' "$decoded" 2>/dev/null || true)}"
        if [ -z "$identity" ]; then
            identity=$(plutil -extract DeveloperCertificates.0 raw "$decoded" 2>/dev/null | base64 -d | openssl x509 -inform DER -noout -subject -nameopt multiline 2>/dev/null | sed -n 's/^ *commonName *= *//p' | head -n 1)
        fi
        rm -f "$decoded"
        if [ -z "$identity" ]; then
            echo "ERR could not read the signing certificate from the profile; set LAKKO_DESKTOP_SIGN_IDENTITY" >&2
            exit 1
        fi
        if [ -z "$team" ]; then
            echo "ERR no team id in the profile: set LAKKO_APPLE_TEAM_ID" >&2
            exit 1
        fi
        if [ "$app_id" != "$team.$id" ] || [ -z "$domains" ]; then
            echo "ERR the provisioning profile is for '$app_id' (expected '$team.$id') or does not allow Associated Domains; macOS would refuse to launch the app" >&2
            exit 1
        fi
        cp "$profile" "$app/Contents/embedded.provisionprofile"
        entitlements=target/debug/Lakko.entitlements
        sed -e "s/__TEAM_ID__/$team/g" -e "s/__BUNDLE_ID__/$id/g" ../macos/Lakko.entitlements > "$entitlements"
        passkeys_key="<key>LakkoPasskeys</key><true/>"
        echo "passkeys: profile embedded, signing with associated domains for $team.$id"
    elif [ -z "$identity" ]; then
        identity=$(security find-identity -v -p codesigning | sed -n 's/.*"\(Apple Development: [^"]*\)".*/\1/p' | head -n 1)
    fi
    cat > "$app/Contents/Info.plist" <<PLIST
    <?xml version="1.0" encoding="UTF-8"?>
    <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
    <plist version="1.0"><dict>
    <key>CFBundleIdentifier</key><string>$id</string>
    <key>CFBundleName</key><string>Lakko</string>
    <key>CFBundleDisplayName</key><string>Lakko</string>
    <key>CFBundleExecutable</key><string>lakko-desktop</string>
    <key>CFBundleIconFile</key><string>icon</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>0.1.0</string>
    <key>CFBundleVersion</key><string>1</string>
    <key>LSMinimumSystemVersion</key><string>11.0</string>
    <key>NSHighResolutionCapable</key><true/>
    <key>NSMicrophoneUsageDescription</key><string>Lakko uses the microphone for calls.</string>
    <key>NSCameraUsageDescription</key><string>Lakko uses the camera for video calls.</string>
    <key>NSSpeechRecognitionUsageDescription</key><string>Lakko turns voice messages into text on this Mac. They are never sent anywhere to be transcribed.</string>
    $passkeys_key
    <key>CFBundleURLTypes</key><array><dict>
    <key>CFBundleURLName</key><string>$id</string>
    <key>CFBundleURLSchemes</key><array><string>lakko</string></array>
    </dict></array>
    </dict></plist>
    PLIST
    if [ -n "$identity" ]; then
        codesign --force --sign "$identity" --identifier "$id.engines" "$app/Contents/MacOS/lakko-engines"
        if [ -n "$entitlements" ]; then
            codesign --force --sign "$identity" --identifier "$id" --entitlements "$entitlements" "$app"
        else
            codesign --force --sign "$identity" --identifier "$id" "$app"
        fi
        echo "signed with: $identity"
    else
        codesign --force --sign - --identifier "$id.engines" "$app/Contents/MacOS/lakko-engines"
        codesign --force --sign - --identifier "$id" "$app"
        echo "WARN no Apple Development certificate; running ad-hoc signed (keychain will ask after each rebuild)"
    fi
    /System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister -f "$app"
    # The log lives under ~/Library/Logs: `open` hands the launch to Launch
    # Services, which refused (-10810) to redirect output to a file on the
    # external volume this checkout sits on (seen 2026-11-07); a file in the
    # home folder works.
    mkdir -p "$HOME/Library/Logs/Lakko"
    log="$HOME/Library/Logs/Lakko/lakko-desktop-dev.log"
    : > "$log"
    # `open` starts the app without this shell's environment; pass on what
    # the host reads at run time.
    env_args=(--env "RUST_LOG=${RUST_LOG:-info}")
    for name in $(compgen -e); do
        case "$name" in LAKKO_DESKTOP_*) env_args+=(--env "$name=${!name}") ;; esac
    done
    exe="$PWD/$app/Contents/MacOS/lakko-desktop"
    open -n -W --stdout "$log" --stderr "$log" "${env_args[@]}" "$PWD/$app" &
    open_pid=$!
    tail -n +1 -f "$log" &
    tail_pid=$!
    trap 'pkill -INT -f "$exe" || true' INT TERM
    wait "$open_pid" || wait "$open_pid" || true
    kill "$tail_pid" 2>/dev/null || true

# Production build of apps/web — wasm-pack release + tsc --noEmit +
# `vite build`. Output lands in `apps/web/dist/`.
build-web:
    cd apps/web && npm run build

# Build the moderators' panel (apps/moderation, ADR-0099 section 7) into
# apps/moderation/dist/. It has no copy of the design system or the wasm
# core: it imports apps/web's stylesheet and apps/web/wasm, so the wasm is
# built first. In production nginx serves the dist from its own static root
# (/var/www/lakko-moderation-panel, `just deploy-moderation-panel`) and
# proxies only /panel/api to the moderation service (ADR-0099 F4). For LOCAL
# DEVELOPMENT only the service also serves it at `/` when
# LAKKO_MODERATION_PANEL_DIR points at apps/moderation/dist (absolute path),
# beside the API at /panel/api on LAKKO_MODERATION_PANEL_BIND
# (default 127.0.0.1:8099); or `cd apps/moderation && npm run dev` serves it
# on 127.0.0.1:5180 and forwards /panel/api to 127.0.0.1:8099.
build-moderation-panel:
    cd apps/web && npm run build:wasm
    cd apps/moderation && npm install --no-audit --no-fund && npm run build

# Install the built moderators' panel into nginx's static root on the host
# that serves `moderation.lakko.me` (infra/nginx/sites-available/
# moderation-panel.conf). The moderation service never serves it in
# production (ADR-0099 F4). Same staging contract as `deploy-web`: rsync to
# /tmp, then a root rsync into /var/www/lakko-moderation-panel/ (the VPS
# sudoers entry must allow that target) and an nginx reload.
deploy-moderation-panel: build-moderation-panel
    test -f apps/moderation/dist/index.html
    rsync -a --delete apps/moderation/dist/ {{vps_user}}@{{vps_host}}:/tmp/lakko-moderation-panel-stage/
    ssh {{vps_user}}@{{vps_host}} 'set -euo pipefail; \
        sudo /usr/bin/rsync -a --delete /tmp/lakko-moderation-panel-stage/ /var/www/lakko-moderation-panel/; \
        sudo /usr/bin/systemctl reload nginx'

# Phase 1.15b — cross-compile `lakko-ffi-uniffi` (cdylib) for
# Android NDK targets via `cargo-ndk`, drop the `.so` files into
# `apps/android/lakko-core/src/main/jniLibs/{abi}/` where the
# Gradle module's `assembleDebug` picks them up. JNA / UniFFI
# load them at runtime via `System.loadLibrary("lakko_ffi_uniffi")`.
#
# Two targets cover the entire Apple-Silicon dev loop:
#   * arm64-v8a       — modern phones + Apple-Silicon emulator
#                       (qemu-system-aarch64 with KVM-like accel)
#   * x86_64          — Intel emulator on Intel Macs
#
# 32-bit Android (armv7-linux-androideabi / i686-linux-android)
# is intentionally NOT in the matrix — current Play Store
# minimum is API 21 and the long-tail of armv7-only devices is
# below 5% by 2026. Bring back as a separate target list if a
# real distribution gate flags it.
#
# Pre-reqs:
#   * `rustup target add aarch64-linux-android x86_64-linux-android`
#   * `cargo install cargo-ndk`
#   * `$ANDROID_NDK_HOME` pointing at an NDK r26+ install
#
# `--release` keeps optimisations on by default — debug builds
# of OpenMLS + RustCrypto on Android are slow enough to matter.
# Flip to `--profile dev` only for active debugging.
build-android:
    @test -n "${ANDROID_NDK_HOME:-}" || (echo "ERROR: ANDROID_NDK_HOME unset — see apps/android/README.md" && exit 1)
    # Self-heal the Android std targets for the pinned toolchain (cargo-ndk
    # maps arm64-v8a -> aarch64-linux-android, x86_64 -> x86_64-linux-android).
    # The exact-version pin in rust-toolchain.toml means these must be installed
    # FOR that version; `rustup target add` here does so (idempotent).
    @rustup target list --installed | grep -qx "aarch64-linux-android" || rustup target add aarch64-linux-android
    @rustup target list --installed | grep -qx "x86_64-linux-android" || rustup target add x86_64-linux-android
    cargo ndk \
        --target arm64-v8a \
        --target x86_64 \
        --output-dir apps/android/lakko-core/src/main/jniLibs \
        build --release -p lakko-ffi-uniffi

# G3-sframe-native N-5 — cross-compile lakko-sframe-native for
# the Android NDK ABIs the lakko-sframe AAR ships, then build
# the JNI bridge .so by compiling apps/shared/sframe-bridge +
# apps/android/lakko-sframe/src/main/cpp against the cross-
# compiled Rust archive and the M125 vendored libwebrtc
# headers.
#
# Output layout:
#   apps/android/lakko-sframe/src/main/jniLibs/arm64-v8a/libsframe_jni.so
#   apps/android/lakko-sframe/src/main/jniLibs/x86_64/libsframe_jni.so
#
# Each .so statically links the cargo-built lakko_sframe_native
# archive for that ABI, plus the C++ N-3 bridge sources, into
# one self-contained shared object the AAR ships.
#
# Pre-reqs (same as build-android):
#   * $ANDROID_NDK_HOME pointing at NDK r26+
#   * cargo-ndk (`cargo install cargo-ndk`)
#   * rustup targets aarch64-linux-android + x86_64-linux-android
cross-build-sframe-native-android:
    @test -n "${ANDROID_NDK_HOME:-}" || (echo "ERROR: ANDROID_NDK_HOME unset — see apps/android/README.md" && exit 1)
    @rustup target list --installed | grep -q "aarch64-linux-android" || rustup target add aarch64-linux-android
    @rustup target list --installed | grep -q "x86_64-linux-android" || rustup target add x86_64-linux-android
    # 1. Cross-compile the lakko-sframe-native staticlib for
    #    both ABIs via cargo-ndk. The output goes under
    #    target/{aarch64-linux-android,x86_64-linux-android}/
    #    release/liblakko_sframe_native.a (cargo-ndk just sets
    #    CC + AR + linker env vars for the NDK toolchain and
    #    delegates to plain cargo).
    cargo ndk \
        --target arm64-v8a \
        --target x86_64 \
        build --release -p lakko-sframe-native
    # 2. Build the JNI bridge .so for each ABI by hand. AGP's
    #    `externalNativeBuild { cmake }` path would also work
    #    but has a brittle ordering with cargo-ndk's output;
    #    plain $(NDK_TOOLCHAIN)/bin/clang++ is simpler + the
    #    surface is small (two .cc files, one .a archive).
    tools/build-sframe-jni.sh

# G3-sframe-native N-5 — full Android build of both jniLibs
# layers (lakko-ffi-uniffi via build-android + the SFrame
# bridge via cross-build-sframe-native-android). Run this
# before any Gradle build of the app that depends on
# :lakko-sframe.
build-android-all: build-android cross-build-sframe-native-android

# Phase 1.14a — cross-compile `lakko-ffi-uniffi` (staticlib) for
# the three iOS targets that cover both physical devices + the
# simulator on every Mac architecture, then bundle the per-target
# `.a` archives into a single `LakkoCore.xcframework` consumable
# by the SwiftUI app `apps/ios/` (lands in 1.14b).
#
# **Targets:**
#   * `aarch64-apple-ios`           — modern physical iPhones + iPads
#                                     (every device since A7, 2013).
#                                     Built standalone — Apple
#                                     doesn't ship 32-bit iOS any
#                                     more; armv7 / armv7s are gone.
#   * `aarch64-apple-ios-sim`       — Apple-Silicon Mac simulator.
#   * `x86_64-apple-ios-sim`        — Intel Mac simulator (still
#                                     common on Intel-era 2015-2020
#                                     hardware; cheap to keep in
#                                     the matrix until the Intel-Mac
#                                     install base is < 5%).
#
# **Pre-reqs:**
#   * macOS host (no other OS can run `xcodebuild`).
#   * `xcode-select --install` (Xcode Command Line Tools).
#     The full Xcode app is not required to BUILD the XCFramework
#     — only to ship the eventual SwiftUI app via `xcodebuild`'s
#     archive / export flows in 1.14b/c.
#   * `rustup target add aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios-sim`
#
# **Output:**
#   `target/ios/LakkoCore.xcframework/` — the directory the Xcode
#   project (1.14b) imports via `Add Files…` or as a Swift Package
#   product. Gitignored under the existing `target/` rule.
#
# **modulemap shape:** UniFFI's swift bindgen emits both the
# `.swift` source and the C-ABI `*FFI.h` header. The XCFramework
# format expects a sibling `module.modulemap` to expose the C
# symbols to Swift; we generate it inline here (5-line template
# pinned at the head of the recipe). Doing it inline is simpler
# than maintaining a `tools/ios/modulemap.template` for a single
# consumer.
#
# **Why `staticlib` not `cdylib`:** iOS embeds frameworks
# differently from Android — the codesign + entitlement story
# for dynamic libraries on iOS adds friction that pays off only
# at scale (faster app updates without re-shipping the binary).
# For a single-app `.xcframework` consumed by one Xcode target,
# static linking is the canonical shape + the App Store reviewer
# friction is zero.
# G3-sframe-native N-4 — cross-compile the lakko-sframe-native
# Rust staticlib for every iOS slice the Xcode build needs to
# link, then lay the archives out under target/ios-link/ keyed
# by Xcode's $(PLATFORM_NAME) substitution. Run this before
# `just build-ios` whenever the lakko-sframe-native crate (or
# any of its transitive Rust deps) changes.
#
# Three slices:
#   - aarch64-apple-ios       — physical device builds
#   - aarch64-apple-ios-sim   — Apple Silicon Mac simulators
#   - x86_64-apple-ios        — Intel Mac simulators
#
# The two simulator slices are `lipo`-fused into one fat
# archive (libfoo.a in iphonesimulator/) — Xcode's linker picks
# the matching arch out of the fat archive automatically.
cross-build-sframe-native-ios:
    @command -v lipo >/dev/null 2>&1 || (echo "ERROR: lipo not found — install Xcode Command Line Tools via 'xcode-select --install'" && exit 1)
    @rustup target list --installed | grep -qx "aarch64-apple-ios" || rustup target add aarch64-apple-ios
    @rustup target list --installed | grep -qx "aarch64-apple-ios-sim" || rustup target add aarch64-apple-ios-sim
    @rustup target list --installed | grep -qx "x86_64-apple-ios" || rustup target add x86_64-apple-ios
    cargo build -p lakko-sframe-native --release --target aarch64-apple-ios
    cargo build -p lakko-sframe-native --release --target aarch64-apple-ios-sim
    cargo build -p lakko-sframe-native --release --target x86_64-apple-ios
    mkdir -p target/ios-link/iphoneos target/ios-link/iphonesimulator
    cp target/aarch64-apple-ios/release/liblakko_sframe_native.a \
       target/ios-link/iphoneos/liblakko_sframe_native.a
    lipo -create \
        target/aarch64-apple-ios-sim/release/liblakko_sframe_native.a \
        target/x86_64-apple-ios/release/liblakko_sframe_native.a \
        -output target/ios-link/iphonesimulator/liblakko_sframe_native.a
    @echo "OK: target/ios-link/{iphoneos,iphonesimulator}/liblakko_sframe_native.a"

# NOTE: depends on `regen-bindings` — it reads
# `target/bindings/swift/lakko_ffi_uniffiFFI.h`, which only that recipe
# produces. Without the dependency this fails on a clean `target/` with a
# bare `cp: No such file or directory`, which names neither the missing
# step nor the reason.
[macos]
build-ios: regen-bindings
    @command -v xcodebuild >/dev/null 2>&1 || (echo "ERROR: xcodebuild not found — install Xcode Command Line Tools via 'xcode-select --install'" && exit 1)
    # Self-heal the iOS std targets for the pinned toolchain (rust-toolchain.toml
    # pins an exact version, so `rustup target add` here installs them FOR that
    # version — the floating `stable` previously had them, the pin does not).
    # `grep -qx` matches the exact line: `aarch64-apple-ios` must NOT match the
    # `-sim` variant.
    @rustup target list --installed | grep -qx "aarch64-apple-ios" || rustup target add aarch64-apple-ios
    @rustup target list --installed | grep -qx "aarch64-apple-ios-sim" || rustup target add aarch64-apple-ios-sim
    @rustup target list --installed | grep -qx "x86_64-apple-ios" || rustup target add x86_64-apple-ios
    cargo build --release --target aarch64-apple-ios -p lakko-ffi-uniffi
    cargo build --release --target aarch64-apple-ios-sim -p lakko-ffi-uniffi
    cargo build --release --target x86_64-apple-ios -p lakko-ffi-uniffi
    # Combine the two simulator slices into one fat archive
    # — `xcodebuild -create-xcframework` accepts exactly one
    # binary per `-library` argument, and Mac simulators come
    # in both arm64 + x86_64 flavours. (Note: the rustup
    # triple for the Intel simulator is `x86_64-apple-ios`,
    # NOT `x86_64-apple-ios-sim` — the `-sim` suffix only
    # exists for the aarch64 variant.)
    mkdir -p target/ios
    lipo -create \
        target/aarch64-apple-ios-sim/release/liblakko_ffi_uniffi.a \
        target/x86_64-apple-ios/release/liblakko_ffi_uniffi.a \
        -output target/ios/liblakko_ffi_uniffi-simulator.a
    # Lay out the headers + modulemap directory the
    # `-headers` argument expects: a single dir with the C
    # header + the `module.modulemap` referencing it. The
    # `LakkoCoreFFI` framework name must match what the
    # Swift binding's `import LakkoCoreFFI` line expects (the
    # uniffi generator emits the import for us in
    # `lakko_ffi_uniffi.swift`).
    mkdir -p target/ios/headers
    @cp target/bindings/swift/lakko_ffi_uniffiFFI.h target/ios/headers/
    @printf 'module lakko_ffi_uniffiFFI {\n    header "lakko_ffi_uniffiFFI.h"\n    export *\n}\n' \
        > target/ios/headers/module.modulemap
    # `xcodebuild -create-xcframework` is the canonical
    # path — alternatives (`carton`, hand-rolled `Info.plist`)
    # all proxy through this command eventually.
    rm -rf target/ios/LakkoCore.xcframework
    xcodebuild -create-xcframework \
        -library target/aarch64-apple-ios/release/liblakko_ffi_uniffi.a \
        -headers target/ios/headers \
        -library target/ios/liblakko_ffi_uniffi-simulator.a \
        -headers target/ios/headers \
        -output target/ios/LakkoCore.xcframework
    # Phase 1.14b — fan the UniFFI-emitted Swift binding into
    # the SPM target's source dir so `apps/ios/Package.swift`
    # picks it up as part of the `LakkoCore` target's source
    # set. Mirror of `regen-bindings` copying the Kotlin tree
    # into `apps/android/lakko-core/src/main/kotlin/uniffi/`.
    # The file is gitignored on the iOS side (build artefact;
    # source of truth lives in the `#[uniffi::export]`
    # annotations on `crates/lakko-ffi-uniffi/`).
    @mkdir -p apps/ios/Sources/LakkoCore
    @cp target/bindings/swift/lakko_ffi_uniffi.swift apps/ios/Sources/LakkoCore/

# ADR-0041 Phase 2 — cross-compile the SLIM decrypt-only
# `lakko-ffi-extension` crate into a `LakkoCoreExtension.xcframework`
# the iOS NotificationServiceExtension links INSTEAD of the 333 MB
# `LakkoCore.xcframework`. Same shape as `build-ios` but for the slim
# crate (only `lakko-mls` + `lakko-attachments`, no transport / calls /
# SFU / channels), so the NSE stays under its ~30 MB RAM budget.
#
# The generated Swift binding lives in its OWN UniFFI module
# (`lakko_ffi_extensionFFI`), distinct from the full surface's
# `lakko_ffi_uniffiFFI`, so a device can carry both frameworks side by
# side (the app links LakkoCore, the NSE links LakkoCoreExtension)
# without a symbol / type clash.
[macos]
build-ios-extension:
    @command -v xcodebuild >/dev/null 2>&1 || (echo "ERROR: xcodebuild not found — install Xcode Command Line Tools via 'xcode-select --install'" && exit 1)
    @rustup target list --installed | grep -qx "aarch64-apple-ios" || rustup target add aarch64-apple-ios
    @rustup target list --installed | grep -qx "aarch64-apple-ios-sim" || rustup target add aarch64-apple-ios-sim
    @rustup target list --installed | grep -qx "x86_64-apple-ios" || rustup target add x86_64-apple-ios
    # Generate the slim Swift binding (host build first so the bindgen
    # can introspect the freshly-built cdylib).
    cargo build -p lakko-ffi-extension --release
    cargo run -p lakko-ffi-extension --bin uniffi-bindgen --release -- \
        generate \
        --library target/release/liblakko_ffi_extension.{{lib_ext}} \
        --language swift \
        --out-dir target/bindings-extension/swift
    # Cross-compile the staticlib for every iOS slice the NSE links.
    cargo build --release --target aarch64-apple-ios -p lakko-ffi-extension
    cargo build --release --target aarch64-apple-ios-sim -p lakko-ffi-extension
    cargo build --release --target x86_64-apple-ios -p lakko-ffi-extension
    # Fuse the two simulator slices (arm64 + x86_64) into one fat archive.
    mkdir -p target/ios-extension
    lipo -create \
        target/aarch64-apple-ios-sim/release/liblakko_ffi_extension.a \
        target/x86_64-apple-ios/release/liblakko_ffi_extension.a \
        -output target/ios-extension/liblakko_ffi_extension-simulator.a
    # Lay out the headers + modulemap the `-headers` argument expects.
    # The `lakko_ffi_extensionFFI` module name must match the
    # `import lakko_ffi_extensionFFI` the generated Swift binding emits.
    #
    # ADR-0041 Phase 3 — the header + modulemap live in a MODULE-NAMED
    # SUBDIRECTORY (`headers/lakko_ffi_extensionFFI/`) rather than flat in
    # `headers/`. When the NSE (slim) framework and the app (full
    # `LakkoCore`) framework are both consumed in ONE app build, Xcode's
    # `ProcessXCFramework` flattens each static-lib xcframework's `Headers/`
    # into the shared `$(BUILT_PRODUCTS_DIR)/include/`. Two bare top-level
    # `module.modulemap` files then collide ("Multiple commands produce
    # include/module.modulemap"). Nesting the slim modulemap under its
    # module name makes it land at `include/lakko_ffi_extensionFFI/
    # module.modulemap`, distinct from the full framework's
    # `include/module.modulemap` — no collision. The clean re-create avoids
    # a stale flat `module.modulemap` from a pre-Phase-3 build lingering
    # alongside the subdir and re-introducing the collision.
    rm -rf target/ios-extension/headers
    mkdir -p target/ios-extension/headers/lakko_ffi_extensionFFI
    @cp target/bindings-extension/swift/lakko_ffi_extensionFFI.h target/ios-extension/headers/lakko_ffi_extensionFFI/
    @printf 'module lakko_ffi_extensionFFI {\n    header "lakko_ffi_extensionFFI.h"\n    export *\n}\n' \
        > target/ios-extension/headers/lakko_ffi_extensionFFI/module.modulemap
    rm -rf target/ios-extension/LakkoCoreExtension.xcframework
    xcodebuild -create-xcframework \
        -library target/aarch64-apple-ios/release/liblakko_ffi_extension.a \
        -headers target/ios-extension/headers \
        -library target/ios-extension/liblakko_ffi_extension-simulator.a \
        -headers target/ios-extension/headers \
        -output target/ios-extension/LakkoCoreExtension.xcframework
    # Fan the slim Swift binding into its own SPM target source dir
    # (gitignored build artefact, same posture as the full surface).
    @mkdir -p apps/ios/Sources/LakkoCoreExtension
    @cp target/bindings-extension/swift/lakko_ffi_extension.swift apps/ios/Sources/LakkoCoreExtension/
    @echo "OK: target/ios-extension/LakkoCoreExtension.xcframework"

# Phase 1.14c — regenerate `apps/ios/Lakko.xcodeproj/` from the
# xcodegen spec at `apps/ios/project.yml`.
#
# The `.xcodeproj` is gitignored as a build artefact (Xcode's
# project format is a plist-like binary blob with per-developer
# absolute-path drift — reviewing diffs on it is a permanent
# papercut). `project.yml` is the reviewable source of truth;
# this recipe regenerates the binary blob from it.
#
# Pre-reqs:
#   * `brew install xcodegen` (or `mint install yonaskolb/XcodeGen`).
#   * `just build-ios` must have run at least once so the
#     `target/ios/LakkoCore.xcframework/` exists at the path
#     `apps/ios/Package.swift`'s `LakkoCoreFFI.binaryTarget`
#     resolves to — xcodegen will error otherwise on the SPM
#     dependency resolution step.
#
# Pre-flight `command -v xcodegen` check fails fast with a
# pointer to the install command if the dependency is missing.
[macos]
generate-ios-project:
    @command -v xcodegen >/dev/null 2>&1 || (echo "ERROR: xcodegen not found — install via 'brew install xcodegen'" && exit 1)
    cd apps/ios && xcodegen generate --spec project.yml

# Phase 1.16f3 — wasm-bindgen-test smoke suite under Node. Tests
# in `crates/lakko-ffi-wasm/src/wasm_tests.rs` exercise WASM-shape
# regressions the host `cargo test` cannot reach: getrandom under
# wasm32, JsError surface, the snapshot/restore round-trip via
# the actual WASM bridge. No browser driver required — V8 + the
# wasm-pack-test Node runner are enough.
#
# For browser-only paths (IndexedDB structured-clone, the SW
# offline cold-start) swap `--node` for `--headless --chrome` /
# `--firefox` / `--safari` once a driver is on PATH.
test-wasm:
    wasm-pack test --node crates/lakko-ffi-wasm

# Phase 1.16f1 — full production build + per-file gzip / brotli
# size table for `apps/web/dist/`. Useful before / after a
# dependency bump or feature switch to catch bundle drift.
bundle-report:
    cd apps/web && npm run report

# Same report against an existing `dist/` (skip the rebuild).
# Cheap iteration when you're tweaking the report script itself.
bundle-report-only:
    cd apps/web && npm run report:no-build

# ---- Deployment (systemd + system-nginx + system-MariaDB on Hetzner) -----
# See infra/README.md for the full migration / deploy workflow.

# Deploy target — override via env vars:
#   LAKKO_VPS_USER (default: lakkome)
#   LAKKO_VPS_HOST (default: lakko.me)
vps_user := env_var_or_default("LAKKO_VPS_USER", "lakkome")
vps_host := env_var_or_default("LAKKO_VPS_HOST", "lakko.me")

# G3-turn-deploy — separate VPS for coturn. Defaults match the
# `turn.lakko.me` DNS name pinned in `infra/coturn/turnserver.conf`
# + `infra/prometheus/prometheus.yml`. Override via env vars if
# the operator's fleet layout differs.
turn_user := env_var_or_default("LAKKO_TURN_USER", "root")
turn_host := env_var_or_default("LAKKO_TURN_HOST", "turn.lakko.me")

# Deploy: ssh into the VPS and run infra/scripts/deploy.sh.
# That script does `git pull` + `cargo build --release` + install into
# /usr/local/bin + `systemctl restart lakko.target`.
deploy:
    ssh {{vps_user}}@{{vps_host}} '~/lakko/infra/scripts/deploy.sh'

# Test stack (test.lakko.me): build the working tree locally (Docker for the
# Linux binaries, npm for the web client), upload, restart lakko-test.target,
# health-check. The server never builds or pulls git. See infra/test-stack/README.md.
# Env: LAKKO_TEST_DOMAIN, LAKKO_TEST_SSH, LAKKO_TEST_SSH_KEY, SKIP_WEB=1, SKIP_BACKEND=1.
deploy-test:
    infra/test-stack/deploy.sh

# Phase 1.17c — apps/web deploy fallback for the dev box.
#
# **Primary path is the GitHub Actions workflow** (manual
# dispatch under Actions → "Deploy apps/web"). The CI runner
# builds in a controlled env, ssh-rsyncs to /var/www/lakko-web/,
# reloads nginx. This recipe is the **fallback** for when CI is
# down, you're on a flight, or you want to ship an unmerged
# branch fast.
#
# Both paths converge on the same VPS-side contract:
#
#   rsync local-dist/ → /tmp/lakko-web-stage/    (over ssh)
#   sudo rsync /tmp/staging/ → /var/www/lakko-web/   (atomic)
#   sudo systemctl reload nginx
#
# Pre-reqs:
#   * Local: Node 20 + wasm-pack ^0.13 in $PATH (same as CI).
#   * VPS: sudoers entry for the rsync + reload pair (see
#     infra/README.md::Web deploy bootstrap).
#   * VPS: /var/www/lakko-web/ exists.
#   * Your ssh agent has the key matching lakkome's
#     authorized_keys (the same ssh setup as `just deploy`).
deploy-web:
    cd apps/web && npm ci && npm run build
    # Sanity: post-build SRI/CSP pass + build-sw.mjs must have
    # touched the artefacts. Refuse to push a half-baked tree.
    grep -q 'integrity="sha384-' apps/web/dist/index.html
    ! grep -q '__BUILD_VERSION__\|__PRECACHE_MANIFEST__' apps/web/dist/sw.js
    rsync -a --delete apps/web/dist/ {{vps_user}}@{{vps_host}}:/tmp/lakko-web-stage/
    ssh {{vps_user}}@{{vps_host}} 'set -euo pipefail; \
        sudo /usr/bin/rsync -a --delete /tmp/lakko-web-stage/ /var/www/lakko-web/; \
        sudo /usr/bin/systemctl reload nginx'
    # Smoke probe — cache-busting query string forces a hit on
    # the freshly-deployed origin.
    curl -fsS --max-time 10 "https://{{vps_host}}/health?cb=$(date +%s)"

# ADR-0038 S3 — generate the OFFLINE release-signing keypair. Writes the
# 32-byte private seed to release-signing-key.seed (mode 0600 — keep it
# OFFLINE, never commit) and PRINTS the base64url public key to paste into
# each client build config (VITE_LAKKO_RELEASE_KEY / Info.plist
# LakkoReleaseKey / BuildConfig.LAKKO_RELEASE_KEY, wired in S4/S5). Run once,
# ideally on an air-gapped machine. Refuses to overwrite an existing seed.
gen-release-key:
    cargo run -q -p lakko-release-manifest-tool -- keygen

# The in-app icon set (design system section 8). draw-icons regenerates the
# SVGs in docs/brand/icons/svg from tools/brand/icon-drawing; export-icons
# writes the client copies (Android drawables ic_lk_*, the iOS "Icons" asset
# folder + LkIcon.generated.swift, web icon-paths.generated.ts).
draw-icons:
    python3 -B tools/brand/icon-drawing/build.py

export-icons:
    python3 -B tools/brand/export-icons.py

# ADR-0038 S3 — mint a signed release manifest and write the raw 89-byte
# blob to release-manifest.bin. Copy it to the server (the tool prints the
# scp reminder; served at https://lakko.me/.well-known/lakko-release with no
# service restart / nginx reload). See infra/README.md :: "Release manifest".
# Example: just mint-release-manifest 42 30
mint-release-manifest latest min_supported:
    cargo run -q -p lakko-release-manifest-tool -- \
        mint --latest {{latest}} --min-supported {{min_supported}} \
        --key release-signing-key.seed --out release-manifest.bin

# ADR-0099 section 3 - generate the OFFLINE moderation root key. Writes the
# 32-byte private seed to moderation-root.seed (mode 0600, keep it OFFLINE,
# never commit) and prints the base64url public key to pin on the
# moderation service and in each client build config.
gen-moderation-root:
    cargo run -q -p lakko-moderation-root-tool -- keygen

# ADR-0099 section 3 - sign the moderator list at a version from a JSON file
# of moderators (see tools/moderation-root/src/main.rs for the format).
# Example: just sign-moderator-list 2 moderators.json moderation.lakko.me https://moderation.lakko.me
sign-moderator-list version entries rp_id origin:
    cargo run -q -p lakko-moderation-root-tool -- \
        sign-list --version {{version}} --entries {{entries}} --rp-id {{rp_id}} \
        --origin {{origin}} --key moderation-root.seed --out moderators.bin

# ADR-0097 - sign the supporters list from a plain text file (one name per
# line) with the release key, writing lakko-supporters.bin. Copy it to the
# server (the tool prints the scp line; served at
# https://lakko.me/.well-known/lakko-supporters). `version` must be higher
# than the list clients hold. Example: just sign-supporters 3 supporters.txt
sign-supporters version names:
    cargo run -q -p lakko-release-manifest-tool -- \
        supporters --version {{version}} --names {{names}} \
        --seed release-signing-key.seed --out lakko-supporters.bin

# docs/ux/donations.md section 3 - generate the OFFLINE donations signing
# key. Writes the 32-byte private seed to donations-signing-key.seed (mode
# 0600, keep it OFFLINE, never commit) and PRINTS the base64url public key
# for the web build (VITE_LAKKO_DONATIONS_KEY) and discovery's optional
# startup check (LAKKO_DISCOVERY_DONATIONS_KEY). Refuses to overwrite a seed.
gen-donations-key:
    cargo run -q -p lakko-donations-tool -- keygen --out donations-signing-key.seed

# docs/ux/donations.md section 3 - sign the plain donation methods file
# (id, kind, link, qr_file, phone, coin, network, address, countries) into
# the signed file discovery loads as the `lakko-donations` credential.
# Install it as root 0600 at /etc/lakko/credstore/lakko-donations.json and
# restart discovery (infra/README.md, "Donation methods").
# Example: just sign-donations donations.json
sign-donations input out="donations.signed.json":
    cargo run -q -p lakko-donations-tool -- \
        sign --in {{input}} --key donations-signing-key.seed --out {{out}}

# ADR-0026 - put the anti-censorship tunnel on the test stack: obfs-proxy
# alone, no other service restarted, and a freshly signed bootstrap config.
deploy-test-obfs:
    infra/test-stack/deploy-obfs-proxy.sh

# ADR-0100 - download Mozilla's translation models into a cache directory on
# this machine, checking every compressed and decompressed hash. Resumable.
# Operator tool; clients never fetch from Mozilla. See tools/translation-models.
translation-models-fetch cache:
    python3 -I tools/translation-models/translation_models.py fetch --cache {{cache}}

# ADR-0100 - write one file per language group into `out` (named by SHA-256),
# write the manifest the web build ships, then check both.
translation-models-build cache out:
    python3 -I tools/translation-models/translation_models.py build --cache {{cache}} --out {{out}} \
        --manifest apps/web/src/translation/lakko-engine/models.json
    python3 -I tools/translation-models/translation_models.py verify \
        --manifest apps/web/src/translation/lakko-engine/models.json --dir {{out}}

# ADR-0100 - copy the group files in `dir` to the test stack's
# /var/www/lakko-translation-models/ (served at /translation-models/<sha256>).
# Adds files, never overwrites or deletes one. Env as for deploy-test.
mirror-translation-models-test dir:
    #!/usr/bin/env bash
    set -euo pipefail
    target="${LAKKO_TEST_SSH:-root@${LAKKO_TEST_DOMAIN:-test.lakko.me}}"
    opts=(-o BatchMode=yes)
    if [[ -n ${LAKKO_TEST_SSH_KEY:-} ]]; then opts+=(-i "$LAKKO_TEST_SSH_KEY"); fi
    files=()
    for f in "{{dir}}"/*; do
        [[ $(basename "$f") =~ ^[0-9a-f]{64}$ ]] && files+=("$f")
    done
    (( ${#files[@]} > 0 )) || { echo "no group files in {{dir}}" >&2; exit 1; }
    ssh "${opts[@]}" "$target" 'install -d -m 755 /var/www/lakko-translation-models'
    # No --chmod: macOS ships openrsync, which does not take it.
    rsync -av --ignore-existing -e "ssh ${opts[*]}" \
        "${files[@]}" "$target":/var/www/lakko-translation-models/
    ssh "${opts[@]}" "$target" 'chown root:root /var/www/lakko-translation-models/* && chmod 644 /var/www/lakko-translation-models/*'

# ADR-0026 - generate the bootstrap-signing keypair. Writes
# bootstrap-signing-key.seed (mode 0600; keep OFFLINE, never commit) and prints
# the base64 public key every client pins as its trust anchor.
gen-bootstrap-key:
    cargo run -q -p lakko-bootstrap-config-tool -- keygen

# ADR-0026 - sign the bootstrap config clients fetch to arm anti-censorship,
# from a JSON array of transport specs. Writes bootstrap.json.
# Example: just sign-bootstrap-config transports.json 30
sign-bootstrap-config transports ttl_days:
    cargo run -q -p lakko-bootstrap-config-tool -- \
        sign --transports {{transports}} --ttl-days {{ttl_days}} \
        --key bootstrap-signing-key.seed --out bootstrap.json

# ADR-0061 S6 — generate the dedicated translation-publisher keypair. Writes
# translation-signing-key.seed (mode 0600; keep OFFLINE, never commit) and
# prints the base64url public key to pin in the native builds (Info.plist
# LakkoTranslationKey / BuildConfig.LAKKO_TRANSLATION_KEY). Not the release key.
gen-translation-key:
    cargo run -q -p lakko-l10n-tool -- keygen

# ADR-0061 S6 — sign the current l10n/catalog as a translation bundle (every
# language in one payload; security-critical strings are left out, a client
# ignores them anyway) and write translation-bundle.bin. `version` must be
# greater than the catalog version compiled into every build that should take
# it; `min_release` is the oldest CURRENT_RELEASE whose keys match. Publish
# with scp, see infra/README.md :: "Translation bundle".
# Example: just sign-translations 2 1
sign-translations version min_release:
    #!/usr/bin/env bash
    set -euo pipefail
    out="$(mktemp -d)"
    cargo run -q -p lakko-l10n-tool -- compile --out "$out" >/dev/null
    cargo run -q -p lakko-l10n-tool -- sign --payload "$out/bundle-payload.json" \
        --version {{version}} --min-release {{min_release}} \
        --key translation-signing-key.seed --out translation-bundle.bin
    rm -rf "$out"

# Restart all Lakko services via the systemd target.
restart:
    ssh {{vps_user}}@{{vps_host}} 'sudo systemctl restart lakko.target'

# Restart a single service. Example: just restart-svc auth
restart-svc service:
    ssh {{vps_user}}@{{vps_host}} 'sudo systemctl restart lakko-svc-{{service}}'

# Tail a single service's logs. Example: just logs auth
logs service:
    ssh {{vps_user}}@{{vps_host}} 'journalctl -u lakko-svc-{{service}} -f'

# Status of the whole stack.
status:
    ssh {{vps_user}}@{{vps_host}} 'sudo systemctl status lakko.target --no-pager'

# One-time SFU setup on the MAIN VPS (ADR-0011 — Rust SFU,
# co-located). Issues the sfu.lakko.me cert, installs the nginx
# vhost, and opens the public UDP media port in the firewall. The
# BINARY itself rides the regular `just deploy` (deploy.sh now
# builds + installs lakko-svc-sfu, and lakko.target Wants it).
# Run this once after pointing DNS for sfu.lakko.me at the VPS and
# adding the LAKKO_SFU_* vars to /etc/lakko/lakko.env.
deploy-sfu:
    ssh {{vps_user}}@{{vps_host}} 'sudo bash ~/lakko/infra/scripts/deploy-sfu.sh'

# Restart only the SFU (drops live calls — there is no graceful
# drain yet). The systemd unit is `lakko-sfu`, not `lakko-svc-sfu`,
# so this can't go through `restart-svc`.
restart-sfu:
    ssh {{vps_user}}@{{vps_host}} 'sudo systemctl restart lakko-sfu'

# Tail SFU logs (journald — no separate file).
logs-sfu:
    ssh {{vps_user}}@{{vps_host}} 'journalctl -u lakko-sfu -f'

# ---- Backups (infra/README.md "Backup / restore") -----------------------
# On the lakko.me server (the production layout), reached by
# infra/scripts/host-ops.sh (LAKKO_HOST_SSH, LAKKO_HOST_SSH_KEY).
# One-time: restic, /etc/lakko/backup.env, the repository password, the
# nightly timer. The Storage Box sftp access must be set up first.
backup-setup:
    infra/scripts/host-ops.sh backup-setup

# Run a backup now and show its log.
backup-now:
    infra/scripts/host-ops.sh backup-now

# When the last backup succeeded, the timer, the snapshots, the repository
# size, and how full the server disk is.
backup-status:
    infra/scripts/host-ops.sh backup-status

# Monthly: restore the newest snapshot to a scratch dir and verify it.
backup-restore-check:
    infra/scripts/host-ops.sh backup-restore-check

# Local end-to-end test of the backup and restore scripts, in Docker.
backup-test:
    ./infra/scripts/backup-test.sh

# G3-turn-deploy — bootstrap or refresh the coturn VPS.
# Idempotent — safe to re-run after editing turnserver.conf or
# the systemd override; the script reloads coturn at the end.
#
# Prereqs:
#   1. DNS A + AAAA records for turn.lakko.me → VPS IP.
#   2. Root SSH access to the VPS (`LAKKO_TURN_USER=root` by
#      default — Hetzner Ubuntu images ship root-only).
#   3. The maintainer's monitoring CA cert (`monitoring-ca.crt`)
#      pre-staged at `/etc/lakko/mtls/` on the VPS (see
#      `infra/README-calls.md` "First-time deploy" step 5).
#
# First-run also generates a fresh TURN_SHARED_SECRET — the
# script prints it; paste the same value into
# /etc/lakko/lakko.env on the auth VPS as
# LAKKO_TURN_SHARED_SECRET=... so services/auth can mint
# matching credentials.
deploy-coturn:
    @echo "[deploy-coturn] rsyncing repo to {{turn_host}} (root may prompt for sudo)"
    rsync -a --delete --exclude='target/' --exclude='.git/' \
        ./infra/ {{turn_user}}@{{turn_host}}:/root/lakko-infra/
    ssh {{turn_user}}@{{turn_host}} 'MONITORING_IP={{monitoring_ip}} bash /root/lakko-infra/scripts/deploy-coturn.sh'

# Keep logs that can name a client address for 7 days (journald, nginx error
# log) on the lakko.me server (the whole machine). Idempotent.
log-retention:
    infra/scripts/host-ops.sh log-retention

# Restart coturn (drops in-flight relay sessions — operators
# prefer `reload-coturn` below in 99 % of cases). Use this only
# when a config change requires a full re-init (e.g. swapping
# the listening IPs).
restart-coturn:
    ssh {{turn_user}}@{{turn_host}} 'sudo systemctl restart coturn'

# Reload coturn — SIGUSR2-equivalent. Re-reads turnserver.conf
# + the TLS cert files WITHOUT dropping live relay sessions.
# This is what the Let's Encrypt deploy-hook
# (`infra/letsencrypt/lakko-coturn-renew-hook.sh`) does on every
# renewal, and what the operator should use after editing
# `turnserver.conf` for everything except listening-port changes.
reload-coturn:
    ssh {{turn_user}}@{{turn_host}} 'sudo systemctl reload coturn'

# ---- Monitoring (ADR-0096 P3) ---------------------------------------
# The monitoring VPS (Prometheus, Alertmanager, Grafana, blackbox) and the
# metrics side of the main VPS. Override via env vars:
#   LAKKO_MONITORING_USER (default: root)
#   LAKKO_MONITORING_HOST (default: test.lakko.me, the only server today;
#                         monitoring runs there next to the test stack)
#   LAKKO_MONITORING_SSH_KEY  private key for ssh/scp (default
#                         LAKKO_TEST_SSH_KEY)
#   LAKKO_MONITORING_STACKS   stacks to scrape (default "test")
#   LAKKO_MONITORING_COLOCATED 1 when the monitoring host is a Lakko host
#                         (default 1)
#   LAKKO_MONITORING_IP   the monitoring VPS's public address, admitted to
#                         port 9643 on the main VPS (required by setup-metrics)
monitoring_user := env_var_or_default("LAKKO_MONITORING_USER", "root")
monitoring_host := env_var_or_default("LAKKO_MONITORING_HOST", "test.lakko.me")
monitoring_ip := env_var_or_default("LAKKO_MONITORING_IP", "")
monitoring_ssh_key := env_var_or_default("LAKKO_MONITORING_SSH_KEY", env_var_or_default("LAKKO_TEST_SSH_KEY", ""))
monitoring_stacks := env_var_or_default("LAKKO_MONITORING_STACKS", "test")
monitoring_colocated := env_var_or_default("LAKKO_MONITORING_COLOCATED", "1")
monitoring_ssh := "ssh -o BatchMode=yes" + if monitoring_ssh_key == "" { "" } else { " -i " + monitoring_ssh_key }
monitoring_scp := "scp -o BatchMode=yes" + if monitoring_ssh_key == "" { "" } else { " -i " + monitoring_ssh_key }

# Bootstrap or refresh the monitoring VPS from the working tree: copies
# infra/ there and runs infra/monitoring/setup-monitoring.sh (idempotent).
deploy-monitoring:
    rsync -a --delete --exclude='docker/' --exclude='test-stack/' -e "{{monitoring_ssh}}" \
        ./infra/ {{monitoring_user}}@{{monitoring_host}}:/root/lakko-infra-monitoring/
    {{monitoring_ssh}} {{monitoring_user}}@{{monitoring_host}} 'LAKKO_MONITORING_STACKS="{{monitoring_stacks}}" LAKKO_MONITORING_COLOCATED={{monitoring_colocated}} bash /root/lakko-infra-monitoring/monitoring/setup-monitoring.sh'

# Copy the monitoring CA certificate (made on the monitoring VPS by its
# first setup) to /etc/lakko/mtls/ on the main VPS and the coturn VPS.
# The CA key never leaves the monitoring VPS.
push-monitoring-ca:
    #!/usr/bin/env bash
    set -euo pipefail
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    scp {{monitoring_user}}@{{monitoring_host}}:/etc/lakko-monitoring/mtls/monitoring-ca.crt "$tmp/"
    scp "$tmp/monitoring-ca.crt" {{vps_user}}@{{vps_host}}:/tmp/monitoring-ca.crt
    ssh {{vps_user}}@{{vps_host}} 'sudo install -d -m 700 /etc/lakko/mtls && sudo install -m 644 /tmp/monitoring-ca.crt /etc/lakko/mtls/monitoring-ca.crt && rm /tmp/monitoring-ca.crt'
    ssh {{turn_user}}@{{turn_host}} 'install -d -m 700 /etc/lakko/mtls'
    scp "$tmp/monitoring-ca.crt" {{turn_user}}@{{turn_host}}:/etc/lakko/mtls/monitoring-ca.crt

# The same CA certificate to the test stack (ADR-0096 P4). Env:
# LAKKO_TEST_DOMAIN, LAKKO_TEST_SSH, LAKKO_TEST_SSH_KEY, as for deploy-test.
push-monitoring-ca-test:
    #!/usr/bin/env bash
    set -euo pipefail
    target="${LAKKO_TEST_SSH:-root@${LAKKO_TEST_DOMAIN:-test.lakko.me}}"
    opts=(-o BatchMode=yes)
    if [[ -n ${LAKKO_TEST_SSH_KEY:-} ]]; then opts+=(-i "$LAKKO_TEST_SSH_KEY"); fi
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    {{monitoring_scp}} {{monitoring_user}}@{{monitoring_host}}:/etc/lakko-monitoring/mtls/monitoring-ca.crt "$tmp/"
    ssh "${opts[@]}" "$target" 'install -d -m 700 /etc/lakko/mtls'
    scp "${opts[@]}" "$tmp/monitoring-ca.crt" "$target":/etc/lakko/mtls/monitoring-ca.crt

# The metrics side of the main VPS: exporters, the metrics server block on
# :9643, journald retention, the schema-size and backup timers
# (infra/scripts/setup-metrics.sh, idempotent). Runs the script from the
# VPS's checkout of main, like deploy-sfu.
setup-metrics:
    @test -n "{{monitoring_ip}}" || (echo "set LAKKO_MONITORING_IP to the monitoring VPS address" >&2; exit 1)
    ssh {{vps_user}}@{{vps_host}} 'sudo MONITORING_IP={{monitoring_ip}} bash ~/lakko/infra/scripts/setup-metrics.sh'

# Check the monitoring configuration without a server (Docker): the
# Prometheus config and rules, the rule unit tests, the Alertmanager template
# rendered with the example secrets, the blackbox modules, and that every
# dashboard is valid JSON. Image versions are those the checks were first
# run with; the monitoring VPS runs Ubuntu's packages.
monitoring-check:
    #!/usr/bin/env bash
    set -euo pipefail
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    mkdir -p "$tmp/mtls"
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
        -keyout "$tmp/mtls/monitoring.key" -out "$tmp/mtls/monitoring.crt" -subj /CN=check -days 1 2>/dev/null
    chmod -R a+rX "$tmp"
    docker run --rm --entrypoint promtool \
        -v "$PWD/infra/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
        -v "$PWD/infra/prometheus/rules:/etc/prometheus/rules:ro" \
        -v "$PWD/infra/prometheus/targets:/etc/prometheus/targets:ro" \
        -v "$tmp/mtls:/etc/prometheus/mtls:ro" \
        prom/prometheus:v2.53.2 check config /etc/prometheus/prometheus.yml
    docker run --rm --entrypoint promtool -w /p/tests -v "$PWD/infra/prometheus:/p:ro" \
        prom/prometheus:v2.53.2 test rules jobs_test.yml canary_test.yml
    (set -a; . infra/monitoring/secrets.env.example; set +a; \
        envsubst < infra/monitoring/alertmanager.yml.tmpl > "$tmp/alertmanager.yml"; \
        sed '/# BEGIN email/,/# END email/d' infra/monitoring/alertmanager.yml.tmpl | envsubst > "$tmp/alertmanager-telegram-only.yml")
    docker run --rm --entrypoint amtool -v "$tmp/alertmanager.yml:/am.yml:ro" \
        prom/alertmanager:v0.26.0 check-config /am.yml
    docker run --rm --entrypoint amtool -v "$tmp/alertmanager-telegram-only.yml:/am.yml:ro" \
        prom/alertmanager:v0.26.0 check-config /am.yml
    docker run --rm --entrypoint blackbox_exporter -v "$PWD/infra/monitoring/blackbox.yml:/b.yml:ro" \
        prom/blackbox-exporter:v0.24.0 --config.file=/b.yml --config.check
    for f in infra/grafana/dashboards/*.json; do python3 -m json.tool "$f" >/dev/null; done
    echo "monitoring configuration OK"

# The metrics side of the test stack (ADR-0096 P4): the same script as
# setup-metrics with STACK=test. The test host has no checkout, so infra/ is
# copied there first, from the working tree. Then restart lakko-test.target
# (or run deploy-test) so the services open their listeners. Env as for
# deploy-test, plus LAKKO_MONITORING_IP.
setup-metrics-test:
    #!/usr/bin/env bash
    set -euo pipefail
    test -n "{{monitoring_ip}}" || { echo "set LAKKO_MONITORING_IP to the monitoring VPS address" >&2; exit 1; }
    target="${LAKKO_TEST_SSH:-root@${LAKKO_TEST_DOMAIN:-test.lakko.me}}"
    opts=(-o BatchMode=yes)
    if [[ -n ${LAKKO_TEST_SSH_KEY:-} ]]; then opts+=(-i "$LAKKO_TEST_SSH_KEY"); fi
    rsync -a --delete --exclude='docker/' -e "ssh ${opts[*]}" ./infra/ "$target":/root/lakko-infra/
    ssh "${opts[@]}" "$target" "STACK=test METRICS_DOMAIN=${LAKKO_TEST_DOMAIN:-test.lakko.me} MONITORING_IP={{monitoring_ip}} bash /root/lakko-infra/scripts/setup-metrics.sh"

# The synthetic canary binary (ADR-0096 P5) to the monitoring host. Built on
# this machine in the test stack's linux/amd64 builder image (Ubuntu 22.04,
# so it runs on 22.04 and 24.04), from the working tree; installed as
# /usr/local/bin/lakko-canary; every canary instance that has state is
# restarted.
deploy-canary:
    #!/usr/bin/env bash
    set -euo pipefail
    out="$PWD/target/canary-amd64"
    mkdir -p "$out"
    docker build --platform linux/amd64 -q -t lakko-linux-builder -f infra/test-stack/Dockerfile.builder infra/test-stack >/dev/null
    target_volume="lakko-amd64-target-$(printf '%s' "$PWD" | shasum | cut -c1-12)"
    docker run --rm --platform linux/amd64 \
        -v "$PWD":/src -v lakko-amd64-registry:/opt/cargo/registry -v lakko-amd64-git:/opt/cargo/git \
        -v "$target_volume":/target -v "$out":/out -e CARGO_TARGET_DIR=/target -w /src \
        lakko-linux-builder \
        bash -c 'set -euo pipefail; cargo build --release --locked -p lakko-canary-tool; cp /target/release/lakko-canary /out/'
    {{monitoring_scp}} "$out/lakko-canary" {{monitoring_user}}@{{monitoring_host}}:/tmp/lakko-canary
    {{monitoring_ssh}} {{monitoring_user}}@{{monitoring_host}} 'install -m 755 /tmp/lakko-canary /usr/local/bin/lakko-canary && rm /tmp/lakko-canary && for s in prod test; do if [ -f /var/lib/lakko-canary/$s/state.json ]; then systemctl restart lakko-canary@$s; fi; done'

# Create the two canary accounts of a stack and their one-to-one, once, on
# the monitoring VPS (ADR-0096 P5), then start the canary. Refuses when the
# stack already has state. Run deploy-monitoring and deploy-canary first.
#   just canary-init prod
#   just canary-init test
# The call step starts a day after init: a younger account gets 8 call-join
# tokens a day.
canary-init stack:
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{stack}}" in
        prod) api=https://lakko.me; sfu=wss://sfu.lakko.me ;;
        test) d="${LAKKO_TEST_DOMAIN:-test.lakko.me}"; api="https://$d"; sfu="wss://$d/sfu" ;;
        *) echo "stack must be prod or test" >&2; exit 64 ;;
    esac
    {{monitoring_ssh}} {{monitoring_user}}@{{monitoring_host}} "sudo -u lakko-canary /usr/local/bin/lakko-canary init --api $api --sfu $sfu --state /var/lib/lakko-canary/{{stack}}/state.json && systemctl enable --now lakko-canary@{{stack}}"

# Grafana on http://127.0.0.1:3000 through an SSH port forward (it listens
# on the monitoring VPS's loopback only). Ctrl-C ends it.
grafana:
    {{monitoring_ssh}} -N -L 3000:127.0.0.1:3000 {{monitoring_user}}@{{monitoring_host}}

# Tail coturn logs. Same posture as `just logs <service>` for the
# main fleet — `journalctl -u coturn -f` because the systemd
# override unit logs through the journal (no separate file).
logs-coturn:
    ssh {{turn_user}}@{{turn_host}} 'journalctl -u coturn -f'

# Local smoke probe — runs from the dev machine against the
# public TURN endpoint. Does NOT require ssh; verifies the
# TURN-over-TLS handshake + reachability of the metrics port.
# Optional first arg overrides the host (default turn_host).
turn-smoke host=turn_host:
    bash infra/scripts/turn-smoke.sh {{host}}

# Phase 1.22 — post-deploy end-to-end smoke probe. Runs from the
# dev machine against the public HTTPS surface; no ssh, no shell
# on the VPS. Covers:
#
#   * nginx layer (/health on both vhosts)
#   * each backend service via api.lakko.me/{auth,ds,storage,discovery,push-gw}
#   * same-origin /api/* proxies on lakko.me
#   * /version JSON on each service (confirms the right binary is
#     bound to the right port — a deploy regression check)
#
# Override the bases with positional args when probing a staging
# tunnel instead of the canonical lakko.me pair:
#   just smoke https://staging.lakko.me https://api-staging.lakko.me
smoke web="https://lakko.me" api="https://api.lakko.me":
    ./infra/scripts/staging-smoke.sh {{web}} {{api}}
