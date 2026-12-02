# Word for Word — If I Get Hit By A Bus: Master Index

> **Audience:** Any future AI coding agent or engineer inheriting this repository cold.
> **Repository:** `isaacweber613/word-for-word` (public GitHub repo, default branch `main`; forked from `kafkasl/phone-whisper`).
> **Last verified:** 2026-12-02 against `v0.9.33` (`versionCode = 70`, commit `bc625c7`).

## Executive Summary

**Word for Word** (`applicationId = com.isaacweber.wordforword`, Kotlin package `com.kafkasl.phonewhisper`) is a push-to-talk dictation app for Android 6+ (`minSdk = 23`, `compileSdk = 36`, `targetSdk = 36`). Unlike voice keyboards, it leaves the user's normal keyboard intact and uses an Android `AccessibilityService` to:

1. Show a floating microphone button whenever the keyboard is open or a text field has cursor focus (or trigger via a physical keypad shortcut), plus a side cancel `✕` while recording standard takes.
2. Record 16 kHz 16-bit mono PCM audio and stream-compress it to Ogg Opus while speaking (Android 10+).
3. Transcribe speech verbatim (no LLM rewriting) via OpenRouter speech-to-text models—either directly with the user's own OpenRouter API key, or through Word for Word's Cloudflare Worker proxy (`server/`) for Google Play free minutes, paid subscriptions, and link-based access grants.
4. Optionally run **Live transcription** (off by default): either splitting cloud takes at 500 ms pauses via an on-device pure-Kotlin Silero VAD v6 (`SileroVad.kt`, `PauseSplitter.kt`) or—when the user enters their own ElevenLabs API key—streaming directly over WebSocket to ElevenLabs Scribe v3 Live (`ElevenLabsLive.kt`) with in-place partial updates on Android 13+.
5. Type the exact words at the cursor (Android 13+ Accessibility IME `commitText`, falling back to `ACTION_SET_TEXT`, paste, or clipboard copy).
6. Transcribe shared audio/video files (`ShareActivity`) and support optional Yiddish dictation routed to an external Yiddish speech model Worker (`yiddishtry`).

### Distribution & Live Surfaces

| Surface | URL / Artifact | Notes |
| --- | --- | --- |
| **GitHub Repo & Releases** | `https://github.com/isaacweber613/word-for-word` | Ships `WordForWord.apk` (`browser` flavor) and `WordForWordSelfUpdate.apk` (`selfInstall` flavor). |
| **Google Play (Closed Testing)** | `https://play.google.com/apps/testing/com.isaacweber.wordforword` | Requires joining `https://groups.google.com/g/word-for-word-testers` first. Uses `play` flavor (`WordForWordPlay.aab`). |
| **Transcription & Billing API** | `https://word-for-word.ynbsd6242.workers.dev` | Cloudflare Worker (`server/`) backed by Cloudflare D1 (`word-for-word`). Also serves `https://nuchemweber.com/.well-known/assetlinks.json`. |
| **Landing Page & Access Link Fallback** | `https://nuchemweber.com/wordforword` | Static Cloudflare Worker (`site/`) serving `docs/`. Access links use `https://nuchemweber.com/wordforword/a/?c=<code>`. |
| **Privacy Policy** | `https://nuchemweber.com/wordforword/privacy` (and GitHub Pages via `.github/workflows/privacy.yml`) | Rendered from `PRIVACY.md` via `scripts/render-privacy.py` into `docs/privacy.html`. |
| **Yiddish Model Worker (External Repo)** | `https://yiddishtry.ynbsd6242.workers.dev` | Maintained in a separate repo; calls this Worker's `Yiddish` RPC entrypoint via service binding. |

### Tech Stack

- **Android app (`app/`):** Kotlin 2.0.21, Android Gradle Plugin 8.11.1, Java 17, Material Components 1.12.0, OkHttp 4.12.0 (HTTP + WebSocket), PostHog Android SDK 3.76.1, Play Billing 9.1.0 (`play` flavor only), Play Integrity 1.6.0 (`play` flavor only), custom pure-Kotlin Ogg Opus muxer (`OggWriter.kt`) over Android `MediaCodec`, and pure-Kotlin Silero VAD v6 (`SileroVad.kt`, 1.2 MB weights downloaded on demand from `models/silero-vad-v6.bin`). Pure programmatic Views with in-place settings pages (no XML layouts, no Jetpack Compose).
- **Backend (`server/`):** TypeScript 5.9 on Cloudflare Workers + Cloudflare D1 (SQLite), tested with Vitest 5.1 + Miniflare 5.
- **Static site (`site/`, `docs/`):** Plain HTML/CSS/SVG deployed via Wrangler static assets + GitHub Pages workflow for the privacy policy.

## Quick-Start Commands

| Task | Command | Notes |
| --- | --- | --- |
| **Android unit tests (all flavors)** | `./gradlew testBrowserDebugUnitTest testPlayDebugUnitTest compileSelfInstallDebugKotlin` | Same gate as `.github/workflows/check.yml`. |
| **Build GitHub release APKs + emulator speed test + publish** | `./scripts/release.sh <notes-file>` | Runs unit tests, builds `browser` & `selfInstall` release APKs, runs `AfterStopSpeedTest` on emulator (`<50 ms` gate), signs with debug key, creates GitHub release. |
| **Build signed Google Play AAB** | `./scripts/play-bundle.sh` | Requires gitignored `keystore.properties`. Outputs & verifies `WordForWordPlay.aab`. |
| **Build test Play APK against local/preview server** | `./gradlew assemblePlayDebug -PserviceUrl=http://localhost:8787` | Pair with `adb reverse tcp:8787 tcp:8787`. Never set `-PserviceUrl` for releases. |
| **Run server unit & adversarial Miniflare tests** | `cd server && npm ci && npm test` | Runs `index.test.ts` (in-memory + SQLite D1) and `local.test.ts` (bundled Worker in Miniflare). |
| **Deploy transcription Worker** | `cd server && npx wrangler deploy` | Apply any new `server/schema.sql` D1 DDL statements *before* deploying. |
| **Deploy static site Worker** | `cd site && ../server/node_modules/.bin/wrangler deploy` | Serves `docs/` at `nuchemweber.com/wordforword*`. |
| **Re-render privacy policy HTML** | `python scripts/render-privacy.py` | Updates `docs/privacy.html` from `PRIVACY.md`. |

## Handover Guide Navigation

Read only the files needed for your current task:

| File | Purpose |
| --- | --- |
| [`architecture.md`](architecture.md) | System topology, dictation/billing sequence diagrams, D1 & on-device schemas, security/trust boundaries, and external integrations. |
| [`codebase-map.md`](codebase-map.md) | Full annotated directory tree, all Android/Worker entry points, and module-by-module symbol reference (including flavor overrides and legacy upstream files). |
| [`decisions.md`](decisions.md) | Architectural Decision Records (ADRs) from git history and code comments, plus hard invariants ("NEVER break these"). |
| [`access-and-ops.md`](access-and-ops.md) | Service & dashboard map, secrets/env-var inventory (names & storage locations only), local testing runbook, release/deploy pipelines, and failure recovery. |
| [`roadmap.md`](roadmap.md) | Verified state as of 2026-12-02, open PRs/branches, known caveats/tech debt, and prioritized next steps through Play production launch. |
| [`READ-THIS-LAST.md`](READ-THIS-LAST.md) | Candid orientation: the 5 most fragile parts of the codebase, common time-wasting pitfalls, and an exact "first 5 minutes" checklist. |

### Existing Authoritative Repository Docs

| File | What It Covers |
| --- | --- |
| [`AGENTS.md`](../../AGENTS.md) | Concise active rules for coding agents: flavor rules, APK size policy (`>5%` needs approval), Play compliance boundaries, and testing gotchas. |
| [`README.md`](../../README.md) | Public-facing overview, early-access Play instructions, and GitHub APK download guide. |
| [`PRIVACY.md`](../../PRIVACY.md) | Source of truth for user-facing privacy disclosures (rendered to `docs/privacy.html`). |
| [`docs/play-store/`](../play-store/launch-checklist.md) | Play Store launch checklist, Data Safety & Accessibility declarations (`declarations.md`), store listing draft (`listing.md`), and production access application draft (`production-application.md`). |
