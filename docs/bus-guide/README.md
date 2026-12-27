# Word for Word — If I Get Hit By A Bus: Master Index

> **Audience:** Any future AI coding agent or engineer inheriting this repository cold.
> **Repository:** `isaacweber613/word-for-word` (public GitHub repo, default branch `main`; forked from `kafkasl/phone-whisper`).
> **Last verified:** 2026-12-27 against `v0.9.64` (`versionCode = 101`, commit `18220a6a`).

## Executive Summary

**Word for Word** (`applicationId = com.isaacweber.wordforword`, Kotlin package `com.kafkasl.phonewhisper`) is a push-to-talk dictation app for Android 6+ (`minSdk = 23`, `compileSdk = 36`, `targetSdk = 36`). Unlike voice keyboards, it leaves the user's normal keyboard intact and uses an Android `AccessibilityService` to:

1. Show a floating microphone button whenever the keyboard is open or a text field has cursor focus (or trigger via a physical keypad shortcut), plus a side cancel `✕` while recording standard takes.
2. Record 16 kHz 16-bit mono PCM audio (written to disk from the first second in `Recording` so interrupted takes recover into History), trim >1 s pauses with on-device Silero VAD, stream-compress to Ogg Opus, and stream the upload *while speaking* (`CloudTranscription.Take`, raw `audio/ogg` to servers advertising `X-Accepts-Audio: ogg`, Android 10+).
3. Transcribe speech verbatim (no LLM rewriting) via OpenRouter speech-to-text models—either directly with the user's own OpenRouter API key, or through Word for Word's Cloudflare Worker proxy (`server/`) for Google Play free minutes, paid subscriptions, and link-based access grants (with `X-Recording-Id` + `X-Recording-Waiting` + audio-hash idempotent holds so retries count once, however late).
4. Optionally run **Live transcription** (off by default): either splitting cloud takes at 500 ms pauses via an on-device pure-Kotlin Silero VAD v6 (`SileroVad.kt`, `PauseSplitter.kt`) or—when the user enters their own ElevenLabs API key—streaming directly over WebSocket to ElevenLabs Scribe v3 Live (`ElevenLabsLive.kt`) with in-place partial updates on Android 13+.
5. Type the exact words at the cursor (Android 13+ Accessibility IME `commitText`, falling back to `ACTION_SET_TEXT`, paste, or clipboard copy).
6. Transcribe single or multiple shared audio/video files in the background—decoding in batches, encoding Ogg Opus asynchronously, asking each share's language independently and giving separately shared recordings their own History entry, clipboard copy, and notification, uploading all cloud files in parallel with notification-only progress (`ShareActivity`, `ShareNotice`), Recents replay protection (`autoRemoveFromRecents` + `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` guard), verified clipboard copy (`TranscriptClipboard`, including stuck-lock detection), optional shared-audio retention, and one-ZIP History export (`HistoryExport`)—plus optional Yiddish dictation routed to an external Yiddish speech model Worker (`yiddishtry`), optional speaker labels with on-device voice naming for shared Yiddish files (`Speakers`), and optional Credential Manager Google Sign-In to save Yiddish texts to the external website history (`WebAccount`).

### Distribution & Live Surfaces

| Surface | URL / Artifact | Notes |
| --- | --- | --- |
| **GitHub Repo & Releases** | `https://github.com/isaacweber613/word-for-word` | Ships `WordForWord.apk` (`browser` flavor) and `WordForWordSelfUpdate.apk` (`selfInstall` flavor). |
| **Google Play (Closed Testing / Production Pending)** | `https://play.google.com/apps/testing/com.isaacweber.wordforword` | Requires joining `https://groups.google.com/g/word-for-word-testers` first. Uses `play` flavor (`WordForWordPlay.aab`). Production access application submitted 2026-12-07. |
| **Transcription & Billing API** | `https://word-for-word.ynbsd6242.workers.dev` | Cloudflare Worker (`server/`) backed by Cloudflare D1 (`word-for-word`). Also serves `https://nuchemweber.com/.well-known/assetlinks.json`. |
| **Landing Page & Access Link Fallback** | `https://nuchemweber.com/wordforword` | Static Cloudflare Worker (`site/`) serving `docs/`. Access links use `https://nuchemweber.com/wordforword/a/?c=<code>`. |
| **Privacy Policy** | `https://nuchemweber.com/wordforword/privacy` (and GitHub Pages via `.github/workflows/privacy.yml`) | Rendered from `PRIVACY.md` via `scripts/render-privacy.py` into `docs/privacy.html`. |
| **Yiddish Model Worker (External Repo)** | `https://yiddishtry.ynbsd6242.workers.dev` | Maintained in a separate repo; calls this Worker's `Yiddish` RPC entrypoint via service binding. |

### Tech Stack

- **Android app (`app/`):** Kotlin 2.2.10, Android Gradle Plugin 8.11.1, Java 17, Material Components 1.12.0, OkHttp 5.4.0 (HTTP + WebSocket), PostHog Android SDK 3.76.1, Android Credential Manager 1.6.0 + Google ID 1.2.0 (`localeFilters = ["en"]` so library translations do not bloat the APK), Play Billing 9.1.0 (`play` flavor only), Play Integrity 1.6.0 (`play` flavor only), custom pure-Kotlin Ogg Opus muxer (`OggWriter.kt`) over Android `MediaCodec`, and pure-Kotlin Silero VAD v6 (`SileroVad.kt`, 1.2 MB weights downloaded on demand from `models/silero-vad-v6.bin`). Pure programmatic Views with in-place settings pages (no XML layouts, no Jetpack Compose).
- **Backend (`server/`):** TypeScript 5.9 on Cloudflare Workers + Cloudflare D1 (SQLite), tested with Vitest 5.1 + Miniflare 5.
- **Static site (`site/`, `docs/`):** Plain HTML/CSS/SVG deployed via Wrangler static assets + GitHub Pages workflow for the privacy policy.

## Quick-Start Commands

| Task | Command | Notes |
| --- | --- | --- |
| **Android unit tests (all flavors)** | `./gradlew testBrowserDebugUnitTest testPlayDebugUnitTest compileSelfInstallDebugKotlin` | Same three tasks as `.github/workflows/check.yml` (which runs each flavor on its own runner). |
| **Build GitHub release APKs + emulator speed test + publish** | `./scripts/release.sh <notes-file>` | Runs unit tests, builds `browser` & `selfInstall` release APKs, runs `AfterStopSpeedTest` on emulator (`<50 ms` gate), signs with debug key, creates GitHub release. |
| **Build signed Google Play AAB** | `./scripts/play-bundle.sh` | Requires gitignored `keystore.properties`. Outputs & verifies `WordForWordPlay.aab`. |
| **Build test Play APK against local/preview server** | `./gradlew assemblePlayDebug -PserviceUrl=http://localhost:8787` | Pair with `adb reverse tcp:8787 tcp:8787`. Never set `-PserviceUrl` for releases. |
| **Run server unit & adversarial Miniflare tests** | `cd server && npm ci && npm test` | Runs `index.test.ts` (in-memory + SQLite D1) and `local.test.ts` (bundled Worker in Miniflare). |
| **Deploy transcription Worker** | `cd server && npx wrangler deploy` | Apply any new `server/schema.sql` D1 DDL statements *before* deploying. |
| **Deploy static site Worker** | `cd site && ../server/node_modules/.bin/wrangler deploy` | Serves `docs/` at `nuchemweber.com/wordforword*`. |
| **Re-render privacy policy HTML** | `python scripts/render-privacy.py` | Updates `docs/privacy.html` from `PRIVACY.md`. |

### Dictation timing

Run `wfw-time` on the configured Windows PC, or `python -I scripts/wfw_timing.py` with Python 3.11+.
Use `-n 3` for the last three reports or `--json` for the underlying timing fields.
The command makes one read-only PostHog query. Check the timestamp since individual events can arrive minutes apart.
Use `wfw-time --at 12:00:04` for a specific start time today or pass an ISO date and time with an offset.
A reinstall changes the anonymous installation ID and requires pairing again.
From 0.9.43, the Worker timestamps both the existing HEAD and the upload. The report uses the full HEAD
request-to-headers interval to bound clock skew, then estimates time from final send to Worker entry and
from Worker exit to reply headers. These ranges include transport and Cloudflare edge delays. They assume
stable clocks and cannot distinguish packet loss from edge buffering. Worker elapsed includes OpenRouter
and any overlapping upload time. Do not add those durations again.

For an unusually long OpenRouter round trip, use the signed-in Chrome extension in the Codex Node REPL.
After setting up the documented Chrome binding, run this from the repository root, substituting the recording start time.
Omit the second argument for the latest recording.

```js
const timingReader = await import("./scripts/wfw_router.mjs")
nodeRepl.write(await timingReader.inspect(chrome, "12:00:04"))
```

This reads the OpenRouter Logs detail panel, checks the request time, model, duration and provider response,
and saves only timing figures and the provider name under `~/.config/word-for-word/router/`.
Run `wfw-time --at 12:00:04` again to see the breakdown. The ordinary terminal command reads existing results,
and the signed-in helper supplies new ones. The app doesn't log OpenRouter generation IDs, so this is a time-based
match. Ambiguous requests, retries and missing metrics are left unattributed.

For a new setup, use a US PostHog personal key limited to the project and `query:read`.
Supply it through `WFW_POSTHOG_KEY` or save the Windows `ConvertFrom-SecureString` output as
`~/.config/word-for-word/posthog.dpapi` in ASCII. Keep credentials and installation IDs out of Git.
Pair once with a known upload using `python -I scripts/wfw_timing.py --link PROJECT_ID ISO_TIMESTAMP TOTAL_MS`.
Use the time of the upload_timing event with a UTC offset and its total_ms. Pairing requires one matching installation.

The report groups events by time. Normal cloud dictation measures from the stop handler to the last send,
the result, and the keyboard operation on a monotonic clock. Older events use the recording start plus rounded
audio duration. Check for missing events before drawing conclusions. The keyboard event measures the insertion
call, not the destination app's next screen redraw.
Warm-up runs in parallel. Account checks may overlap the upload. OpenRouter round trip includes transit and provider time.
Reservation is part of preparation. The TCP round-trip estimate is context, never an extra interval to add.
The unexplained portion is a lower bound and cannot identify the network operator responsible.

## Handover Guide Navigation

Read only the files needed for your current task:

| File | Purpose |
| --- | --- |
| [`architecture.md`](architecture.md) | System topology, dictation/billing sequence diagrams, D1 & on-device schemas, security/trust boundaries, and external integrations. |
| [`codebase-map.md`](codebase-map.md) | Full annotated directory tree, all Android/Worker entry points, and module-by-module symbol reference (including flavor overrides and legacy upstream files). |
| [`decisions.md`](decisions.md) | Architectural Decision Records (ADRs) from git history and code comments, plus hard invariants ("NEVER break these"). |
| [`access-and-ops.md`](access-and-ops.md) | Service & dashboard map, secrets/env-var inventory (names & storage locations only), local testing runbook, release/deploy pipelines, and failure recovery. |
| [`roadmap.md`](roadmap.md) | Verified state as of 2026-12-27, open PRs/branches, known caveats/tech debt, and prioritized next steps through Play production launch. |
| [`READ-THIS-LAST.md`](READ-THIS-LAST.md) | Candid orientation: the 5 most fragile parts of the codebase, common time-wasting pitfalls, and an exact "first 5 minutes" checklist. |

### Existing Authoritative Repository Docs

| File | What It Covers |
| --- | --- |
| [`AGENTS.md`](../../AGENTS.md) | Concise active rules for coding agents: flavor rules, APK size policy (`>5%` needs approval), Play compliance boundaries, and testing gotchas. |
| [`README.md`](../../README.md) | Public-facing overview, early-access Play instructions, and GitHub APK download guide. |
| [`PRIVACY.md`](../../PRIVACY.md) | Source of truth for user-facing privacy disclosures (rendered to `docs/privacy.html`). |
| [`docs/play-store/`](../play-store/launch-checklist.md) | Play Store launch checklist, Data Safety & Accessibility declarations (`declarations.md`), store listing draft (`listing.md`), and production access application draft (`production-application.md`). |
