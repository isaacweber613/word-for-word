# Current Status, In-Flight Work & Continuation Plan

> **Verified snapshot date:** 2026-12-27
> **HEAD on `main`:** `18220a6a` (`0.9.64`, `versionCode = 101`)

## 1. Verified Current State (Live & Working)

| Area | Status as of 2026-12-27 | Evidence |
| --- | --- | --- |
| **Latest GitHub Release** | **`v0.9.64`** published 2026-12-25 (`WordForWord.apk` + `WordForWordSelfUpdate.apk`) | `gh release list -R isaacweber613/word-for-word` + `app/build.gradle.kts` (`versionCode = 101`). Since `0.9.59`, adds disk-backed dictation recording from the first second with crash/interruption recovery to History (`0.9.60`, `Recording.kt`), server audio-content-hash matching on repeated recordings (`40a18b6e`), updated privacy policy (`f06db2eb`), independent language prompts and separate History/clipboard/notification results for concurrent shares (`0.9.61`–`0.9.62`), stuck-lock clipboard detection and post-unlock verified copy (`0.9.63`, `TranscriptClipboard.Result.LOCKED`), and `0.9.64` reliability fixes (PRs #10–#15): `X-Recording-Waiting` so Try again counts once however late (#13), catching `InterruptedException` when stopping shared Yiddish jobs (#10), retryable errors on truncated Yiddish HTTP answers (#11), `SettingsBackup.restore()` + `Analytics.followSwitch()` so importing with usage data off disables PostHog (#12), `Access.drop()` so late `/v1/usage` replies never erase a newly tapped access link (#14), and preserving unreadable `history.json` instead of overwriting History (#15). |
| **Google Play Testing & Production Application** | Every release uploads to **Internal + Closed testing together**. **Production access application submitted 2026-12-07 9:09 AM** (1,754 dictations over 14 days from 9 phones with stats on; 64 off; Google review usually <=7 days). | `docs/play-store/production-application.md` (`9912fd77`), `AGENTS.md`. |
| **Cloudflare Worker (`word-for-word`)** | Live with `REQUIRE_INTEGRITY = "true"`, `FREE_SECONDS_PER_MONTH = "1800"`, Play Billing (`monthly` + `extra_hours_4`), one-round-trip atomic holds (`recording_holds` with `X-Recording-Id` + audio-hash matching + `X-Recording-Waiting` preservation + `yiddish_takes`), parallel device-token verification, `HEAD /v1/transcriptions` (`X-Accepts-Audio: ogg`, `X-Worker-At`) + raw `audio/ogg` + 32 MB body cap, packet-level `audioLength`, S/PDIF burst rejection, per-attempt OpenRouter deadlines + `X-Worker-*`/`X-OpenRouter-*` stage timing headers, 10 s Google timeouts, refund clawbacks, access links, dual Play App Signing keys in `ASSET_LINKS`, unverified-device rejection on `/v1/purchases`, Google HTTP `408`/`429` transient handling, and `Yiddish` RPC. | `server/wrangler.jsonc`, `server/schema.sql`, `server/src/index.ts`, `server/src/store.ts`, `server/src/google.ts`. |
| **Static Site & Privacy Policy** | `docs/privacy.html` auto-publishes via `.github/workflows/privacy.yml` (`v5` actions); `site/` Worker serves `docs/` at `nuchemweber.com/wordforword*` with `docs/.assetsignore` blocking `*.md`. | `.github/workflows/privacy.yml`, `site/wrangler.jsonc`, `docs/.assetsignore`. |
| **CI** | `.github/workflows/check.yml` runs each flavor (`browser` unit tests, `play` unit tests, `selfInstall` Kotlin compile) on its own runner in parallel (`fail-fast: false`) with Gradle local build caching (`gradle.properties`, #6) on branch pushes to `app/**` and Gradle files, skipping duplicate `v*` tag runs (#5). | `.github/workflows/check.yml`, `gradle.properties`. |

## 2. Open PRs, Issues & Branches

### Open Pull Requests (1)
- **PR #3 — `review/type-into-start-box`** *(opened 2026-11-26, product decision pending)*
  - **Title:** *"Your choice: type dictated words into the box you started talking in, not where the cursor is when they arrive"*
  - **What it changes:** Captures the focused box when recording starts so switching chats/apps mid-dictation never types into the wrong chat (instead copies to clipboard + History with a clear message). Includes screen-rotation re-matching (`SameBox.kt`, `SameBoxTest.kt`).
  - **Status & known gap:** Split out of PR #1 because it is a UX behavior change requiring product approval. Has one documented edge case: in apps that recreate their entire window on rotation, switching chats *after* rotating and *before* text arrives can still match the new chat's box. Closing that gap requires tracking focus immediately post-rotation (with emulator verification) and rebasing onto `main`'s `0.9.33` IME `commitText` + Live transcription (`typeDraft`) text-insertion flow.

### Open GitHub Issues (0)
- No open issues on `isaacweber613/word-for-word` as of 2026-12-27.

### Remote Branches
- `origin/main` — production trunk (`18220a6a`, `v0.9.64`).
- `origin/review/type-into-start-box` — active branch for open PR #3.
- Merged/stale remote branches safe to prune once confirmed no longer referenced: `origin/bold/instant-text`, `origin/ci/build-cache-and-trim-tests`, `origin/ci/probe-1224`, `origin/fix/access-link-code`, `origin/fix/history-unreadable`, `origin/fix/import-usage-off`, `origin/fix/retry-counts-once`, `origin/fix/stop-shared-yiddish`, `origin/fix/yiddish-answer-cut`, `origin/refactor/dead-legacy-code`, `origin/review/bug-security-pass`, `origin/review/server-security-money`, `origin/t3/5008901a`, `origin/t3/fix-grok-text-insertion`.

## 3. Known Caveats, Technical Debt & Pending Decisions

1. **Live transcription accuracy & default:** Live transcription (`type_while_talking`) shipped in `0.9.27`–`0.9.33` (both OpenRouter pause-splitting and own-key ElevenLabs Scribe v3 Live) and stays **off by default**; the maintainer considers it less accurate than standard dictation and does not plan to use it personally.
2. **Stale Play Store draft docs:** `docs/play-store/listing.md` and `docs/play-store/declarations.md` were drafted on 2026-11-10 (before paid subscriptions, Play Integrity, and removing Yiddish edit-tracking in `0.9.3`)—although `declarations.md` received a `0.9.53` note for website sign-in, earlier sections still contain outdated lines (e.g., `"Paid plans are not available in the app"`, `"watches that text box for corrections"`). The live Play Console forms were updated separately on 2026-11-17+, but these Markdown drafts should be reconciled before submitting the production listing.
3. **Optional server abuse controls (implemented, awaiting thresholds):**
   - `OPENROUTER_PAID_KEY`: isolates subscriber traffic from `OPENROUTER_KEY`'s monthly spending cap.
   - `MAX_RECORDING_SECONDS`: caps single-request audio duration (`>= 330` required for `AudioSplitter`).
   - `DEVICE_LIMITER` & `ADDRESS_LIMITER`: Cloudflare rate limits in `server/wrangler.jsonc`.
   - *Rule:* Never invent these numbers; wait for maintainer-chosen thresholds.
4. **MAI-Transcribe 2 launch promo deadline (2026-12-31):** `TranscriberClient.kt` notes MAI-Transcribe 2's `$0.10/hour` price is a launch promotion through December 31, 2026. Monitor OpenRouter pricing in late December; if the price rises, update D1 `models` via the Admin page (`per_hour` / model order) and `CLOUD_MODELS` copy in `TranscriberClient.kt`.
5. **Legacy upstream code & unused dependency:** PR #7 (`bd094e62`) removed dead model/prompt UI in `MainActivity.kt`, `OfflineRecognizer.getOfflineModelConfig()`, and unused `Vad.kt`, but `LocalTranscriber.kt`, `ModelDownloader.kt`, `PostProcessor.kt`, minimal `com/k2fsa/sherpa/onnx/*` wrappers, and `org.apache.commons:commons-compress:1.27.1` (only used by `ModelDownloader`) remain in `app/`. R8 (`isMinifyEnabled = true`) strips most unused code in release builds, but cleaning these up later would reduce compile time and maintenance surface.
6. **Grok in X verification:** Android 13+ `commitText` fixes the root cause behind Grok dropping `ACTION_SET_TEXT` and `0.9.25` fixed Telegram's false read-back, but Grok in X itself has not been reproduced on an emulator (requires an X login on arm64)—verify on a real phone.
7. **Future monetization roadmap:** A yearly subscription tier was noted as a future option (`git log f29af1f`), not yet implemented.
8. **CI does not yet run `server/` tests:** `.github/workflows/check.yml` checks Android only; `cd server && npm test` currently runs manually before deploys.

## 4. Prioritized Step-by-Step Continuation Plan

### Step 1 — Verify `0.9.64` on Play Internal & Closed Testing and Watch Production Review
1. Confirm `WordForWordPlay.aab` (`versionCode = 101`, `0.9.64`) is uploaded to **both Internal testing and Closed testing** in Play Console (omit Yiddish from Play release notes), and confirm the latest `server/` Worker deploy is live (with `40a18b6e` audio-hash matching and `00f0d42f` `X-Recording-Waiting` hold retention).
2. Monitor email / Play Console for Google's decision on the **2026-12-07 Production access application** (usually <=7 days). Once approved, reconcile `docs/play-store/listing.md` and `docs/play-store/declarations.md` with current behavior before publishing the production release.
3. Watch PostHog for spikes in `transcription_failed`, `live_failed`, `typed_dropped`, `device_check` refusals, or `upload_timing` / `warm_timing` regressions after the `0.9.60`–`0.9.64` disk-recording, share-isolation, clipboard-lock, and retry/reliability changes.

### Step 2 — Resolve Open PR #3 (`review/type-into-start-box`)
1. Confirm with the maintainer whether "always type into the start box (clipboard if switched)" is desired over current "type at current cursor" behavior.
2. If yes: rebase onto `main`, adapt to Android 13+ IME `commitText` and Live transcription (`typeDraft`), close the post-rotation chat-switch gap, test on emulator, and merge.
3. If no: close PR #3 and prune merged/stale remote branches (`bold/instant-text`, `review/bug-security-pass`, `review/server-security-money`, `t3/5008901a`, `t3/fix-grok-text-insertion`).

### Step 3 — Pre-Scale Hardening (Before Opening Production Widely)
1. Ask maintainer for concrete values to enable `OPENROUTER_PAID_KEY`, `MAX_RECORDING_SECONDS`, `DEVICE_LIMITER`, and `ADDRESS_LIMITER` in `server/wrangler.jsonc`.
2. Add a `server-test` job (`cd server && npm ci && npm test`) to `.github/workflows/check.yml` so server regressions are caught automatically on push.
3. Before 2026-12-31, review MAI-Transcribe 2 pricing on OpenRouter and confirm free/paid model selection in D1 `models`.
