# Access Map, Credentials Inventory & Operations Runbook

> **Public-repo safety note:** This document lists **service dashboards, variable/secret names, and storage locations only**. Never commit real keys, passwords, service account JSONs, or personal identifiers into this repository.

## 1. Services & Dashboards Map

| Service | Purpose | Dashboard / URL | What Lives There |
| --- | --- | --- | --- |
| **GitHub** | Source repo, Actions CI, GitHub Releases (APKs), GitHub Pages (privacy mirror) | `https://github.com/isaacweber613/word-for-word` | Code (`main`), release APKs (`WordForWord.apk`, `WordForWordSelfUpdate.apk`), CI logs. |
| **Google Play Console** | App distribution (`play` flavor), Internal & Closed Testing, Play App Signing, Play Billing products (`monthly`, `extra_hours_4`), Play Integrity linking | `https://play.google.com/console` | Upload key verification, testing tracks, Data Safety & Accessibility declarations, payments profile (non-trader; EEA & UK excluded). |
| **Google Cloud Platform** | Service account for Android Publisher v3 & Play Integrity APIs | `https://console.cloud.google.com` (Project: "Word for Word") | Service account JSON key (stored in Cloudflare secret `GOOGLE_SERVICE_ACCOUNT`). Requires Play Console permissions: *View financial data* + account-level *View app information and download bulk reports (read-only)*. |
| **Cloudflare Dashboard** | Workers (`word-for-word`, `word-for-word-site`, external `yiddishtry`), D1 database (`word-for-word`), DNS/routes for `nuchemweber.com` | `https://dash.cloudflare.com` | Worker deployments, secrets, logs/observability, D1 SQL console, `nuchemweber.com/.well-known/assetlinks.json` and `nuchemweber.com/wordforword*` routes. |
| **OpenRouter** | Speech-to-text API provider for proxied users | `https://openrouter.ai` | API keys (`OPENROUTER_KEY` with monthly spending cap, optional `OPENROUTER_PAID_KEY`), spend & model availability. |
| **PostHog (US Cloud)** | Anonymous usage telemetry & upload timing analytics | `https://us.posthog.com` | Events: `recording_started`, `transcribed`, `transcription_failed`, `live_failed`, `text_inserted`, `upload_timing`, `device_check`, `analytics_turned_off`. |
| **Yiddish Website & Admin (External)** | Manages Word for Word D1 `models`, `grants` (Access links), and `failed_checks`; hosts optional Yiddish text history sync | `https://yiddishvoicetotext.com` (Admin → Models / Access / Failed checks; `/account` for deletion) | Writes directly to the shared `word-for-word` D1 database; receives opt-in Credential Manager Google Sign-In (`/api/app/google`, `/api/app/texts`, `/api/app/sign-out`). |
| **Google Groups** | Closed-testing opt-in group linked to Play Console | `https://groups.google.com/g/word-for-word-testers` | Early-access tester membership (14-day closed test completed; Play production access application submitted 2026-12-07). |

## 2. Environment Variables, Secrets & Config Inventory

### 2.1 Cloudflare Worker (`server/`)

| Name | Type | Required | Where Stored | Purpose |
| --- | --- | --- | --- | --- |
| `DB` | D1 Binding | Required | `server/wrangler.jsonc` | Binds D1 database `word-for-word`. |
| `FREE_SECONDS_PER_MONTH` | Plain var | Required | `server/wrangler.jsonc` | Monthly free quota in plan seconds (`"1800"` = 30 min). |
| `REQUIRE_INTEGRITY` | Plain var | Required | `server/wrangler.jsonc` | `"true"` enforces HMAC `X-Device-Token` on all non-grant requests. |
| `OPENROUTER_KEY` | Worker Secret | Required | `wrangler secret put OPENROUTER_KEY` | Primary OpenRouter API key (configured with a monthly spending cap on OpenRouter). |
| `GOOGLE_SERVICE_ACCOUNT` | Worker Secret | Required | `wrangler secret put GOOGLE_SERVICE_ACCOUNT` | Full JSON key of the GCP service account authorized in Play Console for Android Publisher + Play Integrity APIs. |
| `DEVICE_TOKEN_SECRET` | Worker Secret | Required | `wrangler secret put DEVICE_TOKEN_SECRET` | Random secret used to compute/verify HMAC-SHA256 `X-Device-Token`. Rotating it forces all Play installs to re-verify once via Play Integrity automatically (`device_unverified` retry). |
| `OPENROUTER_PAID_KEY` | Worker Secret | Optional | `wrangler secret put OPENROUTER_PAID_KEY` | Dedicated OpenRouter key for active subscribers so free/grant spend capping never disrupts paying users. |
| `MAX_RECORDING_SECONDS` | Plain var | Optional | `server/wrangler.jsonc` (commented out) | Hard cap on single-request audio length in seconds (keep `>= 330` so 5 min `AudioSplitter` chunks succeed). |
| `DEVICE_LIMITER` / `ADDRESS_LIMITER` | Rate Limit Bindings | Optional | `server/wrangler.jsonc` (commented out) | Cloudflare per-PoP rate limits for `/v1/transcriptions` + `/v1/purchases` (per device) and `/v1/register` (per IP). |

### 2.2 Android Build & Release Environment (`app/`, `scripts/`)

| Name | Required | Where Stored | Purpose |
| --- | --- | --- | --- |
| `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) | Required for `play` release | Repo root (gitignored; encrypted backup in private secrets repo) | Points Gradle's `upload` signing config to the private Play upload keystore (typically `~/.android/wordforword-upload.jks`). Never commit to this public repo. |
| `~/.android/debug.keystore` | Required for GitHub releases | Local machine (`~/.android/`; encrypted backup in private secrets repo) | Signs `WordForWord.apk` and `WordForWordSelfUpdate.apk` via `scripts/release.sh` (standard Android debug key so existing sideloaded installs upgrade cleanly). |
| `JAVA_HOME` | Required | Shell env (or `.dev/jdk-17*`) | JDK 17 required by Gradle and AGP 8.11.1. |
| `ANDROID_HOME` | Required | Shell env (`$LOCALAPPDATA/Android/Sdk` fallback) | Android SDK (`compileSdk 36`, `build-tools`, `platform-tools`, `emulator`). |
| `WFW_AVD` | Optional | Shell env | Emulator AVD name used by `scripts/release.sh` for `AfterStopSpeedTest` (defaults to `wfw_instant_bench_api37`). |
| `ELEVENLABS_KEY_FILE` | Optional (test only) | Shell env | Path to a local file containing an ElevenLabs API key; enables the opt-in live `ElevenLabsLiveTest` JVM test. |
| `-PserviceUrl=<url>` | Optional (test only) | Gradle CLI property | Overrides `BuildConfig.SERVICE_URL` in `play` flavor for local (`http://localhost:8787`) or Wrangler preview testing. **Never pass on release builds.** |
| `POSTHOG_KEY` / `POSTHOG_HOST` | Configured | `app/build.gradle.kts` | Public write-only PostHog project key (`phc_*`, cannot read data). Set empty to disable analytics in custom forks. |
| `YiddishServer.PASSWORD` | Configured | `YiddishServer.kt` | Shared `x-password` header value for `yiddishtry` Worker (takes still require Play Integrity + quota via RPC). |

### 2.3 Cross-Repo E2E Test Env Vars (Optional)

Used only when running `server/test/yiddish-e2e.test.ts` alongside the separate Yiddish repositories:
`YIDDISHTRY_WORKER`, `YIDDISH_STANDIN`, `YIDDISH_CLOUD_PY`, `YIDDISH_PC_PY` (plus Python with `numpy` and `ffmpeg` on `PATH`).

## 3. Local Development & Testing Runbook

### 3.1 Android Unit Tests & Compilation
```bash
# Run all unit tests + compile all three flavors (matches GitHub Actions check.yml)
./gradlew testBrowserDebugUnitTest testPlayDebugUnitTest compileSelfInstallDebugKotlin
```
> **Low-RAM fallback:** If a local machine is memory-constrained, push to a branch—`.github/workflows/check.yml` runs each of the three flavor tasks on its own `ubuntu-latest` runner in parallel (`fail-fast: false`, skipping duplicate `v*` tag pushes).

### 3.2 Testing Against a Local or Preview Worker
```bash
# Terminal 1: run Worker locally with Miniflare / Wrangler
cd server && npx wrangler dev

# Terminal 2: forward device/emulator localhost:8787 and install debug Play build
adb reverse tcp:8787 tcp:8787
./gradlew installPlayDebug -PserviceUrl=http://localhost:8787
```
Or deploy an isolated Cloudflare preview URL:
```bash
cd server && npx wrangler versions upload --preview-alias my-test
./gradlew installPlayDebug -PserviceUrl=https://my-test-word-for-word.ynbsd6242.workers.dev
```

### 3.3 Emulator & Device Testing Gotchas
- **Debug text injection (no mic needed):**
  ```bash
  adb shell am broadcast -a com.isaacweber.wordforword.DEBUG_DICTATE --es text "hello world"
  ```
- **Debug fake microphone audio (for emulator dictation / Live tests):** In debug builds, placing a 16 kHz 16-bit mono PCM file at the app's private `filesDir/fake-mic.pcm` feeds it in place of the live microphone during recording.
- **Opt-in live ElevenLabs test:** Set `ELEVENLABS_KEY_FILE` to a local file holding an ElevenLabs API key and run `./gradlew testBrowserDebugUnitTest --tests '*ElevenLabsLiveTest*'`.
- **No Play Store on AOSP/`google_apis` emulators:** Play Integrity and Play Billing purchase UIs cannot complete on standard `google_apis` AVDs. Use a real phone on the Play Closed Testing track (or a `google_apis_playstore` image + Play license tester account) to test billing/integrity end to end.
- **Testing physical keyboard shortcuts:** `adb shell input keyevent` bypasses `AccessibilityService.onKeyEvent()`. Use low-level `adb shell sendevent` (discover device path with `getevent -p`, ensure AVD has `hw.keyboard=yes`).
- **UI-automation conflict:** UI-automator/accessibility inspection tools pause `WhisperAccessibilityService` while attached. Detach them and use `adb shell input tap` when testing the floating mic button.

### 3.4 Server Unit & Adversarial Miniflare Tests
```bash
cd server
npm ci
npm test
```
- `server/test/index.test.ts` tests billing math, audio parsers, S/PDIF rejection, SQLite D1 queries, and edge cases.
- `server/test/local.test.ts` bundles the real Worker (`server/.wrangler/local-test`) into Miniflare with local D1 and mocked Google/OpenRouter endpoints to test concurrency bursts, spoofed audio lengths, hangup recovery, and refund clawbacks.

## 4. Build, Release & Deploy Pipelines

### 4.1 GitHub Release (Both Sideloaded APKs)
1. Update `versionCode` (+1) and `versionName` in `app/build.gradle.kts`.
2. Commit and push to `main`.
3. Write user-facing release notes to a temporary file (no developer hardware/server details).
4. Run:
   ```bash
   ./scripts/release.sh /path/to/notes.txt
   ```
   What `release.sh` automates:
   - Runs `testBrowserDebugUnitTest`, `testSelfInstallDebugUnitTest`, `assembleBrowserRelease`, `assembleSelfInstallRelease`.
   - Finds or cold-boots the headless `WFW_AVD` emulator *after* Gradle finishes (preventing OOM), runs `connectedPlayDebugAndroidTest` (`AfterStopSpeedTest`, `<50 ms` gate), prints timings, and shuts down any emulator it booted.
   - `zipalign`s and signs `WordForWord.apk` and `WordForWordSelfUpdate.apk` with `~/.android/debug.keystore`.
   - Publishes GitHub release `v<versionName>` on `isaacweber613/word-for-word` without deleting older releases.
5. Check before/after APK sizes if dependencies or resources changed (`>5%` growth requires approval).

### 4.2 Google Play Release (`WordForWordPlay.aab`)
1. Ensure `keystore.properties` is present in the repo root (gitignored).
2. Run:
   ```bash
   ./scripts/play-bundle.sh
   ```
   This runs `testPlayDebugUnitTest`, builds `bundlePlayRelease`, copies to `WordForWordPlay.aab`, and runs `jarsigner -verify`.
3. Upload **every release** (uploads are no longer batched every 1–2 days).
4. In Play Console, upload `WordForWordPlay.aab` to **both Internal testing and Closed testing together**. Internal testing delivers updates immediately without Google review; Closed testing (the Google Group) delivers each version after review.
5. Keep Play release notes user-facing and **omit Yiddish** ("halfway a hidden feature").

### 4.3 Cloudflare Worker (`server/`) & D1 Migrations
1. **Run tests first:** `cd server && npm test`.
2. **Apply D1 migrations first (if `server/schema.sql` changed — e.g. `0.9.36` added `recording_holds.recording`, `settled_at`, and unique index `recording_holds_recording`):**
   ```bash
   cd server
   npx wrangler d1 execute word-for-word --remote --command "<ALTER / CREATE TABLE SQL>"
   ```
3. **Deploy Worker:**
   ```bash
   cd server && npx wrangler deploy
   ```
4. **If `Yiddish` RPC signatures changed:** Deploy `yiddishtry` Worker (external repo) *after* `server/` is live.
5. **Verify live:** `curl -i https://word-for-word.ynbsd6242.workers.dev/.well-known/assetlinks.json` (or hit `GET /v1/usage` with a test device header).

### 4.4 Static Site (`site/`) & Privacy Policy
- If `PRIVACY.md` changed:
  ```bash
  python scripts/render-privacy.py
  ```
  Commit `PRIVACY.md` and `docs/privacy.html` to `main`. `.github/workflows/privacy.yml` automatically deploys GitHub Pages.
- Deploy `nuchemweber.com/wordforword*`:
  ```bash
  cd site && ../server/node_modules/.bin/wrangler deploy
  ```
  `docs/.assetsignore` excludes `*.md` and `**/*.md` so Markdown docs in `docs/` are never served publicly on `nuchemweber.com`.

## 5. Rollback & Troubleshooting

### Rollback Procedures
- **Cloudflare Worker (`server/`):** List deployments via `cd server && npx wrangler deployments list` and roll back immediately with `npx wrangler rollback <deployment-id>`. (Keep D1 schema changes additive so older Workers stay compatible.)
- **GitHub Release:** Keep the tag/release up or edit release notes; publish a new bumped `versionCode`/`versionName` fix release (never downgrade `versionCode`, as Android refuses downgrade installs).
- **Google Play:** Halt rollout in Play Console or upload a higher `versionCode` build built from the last known good commit.

### Common Failure Modes & Fixes

| Symptom | Likely Cause | Fix |
| --- | --- | --- |
| Play app shows `"Free minutes are paused right now"` | `OPENROUTER_KEY` hit its monthly OpenRouter spend limit or became invalid. | Check spend/status on OpenRouter; raise cap or rotate via `wrangler secret put OPENROUTER_KEY` (or enable `OPENROUTER_PAID_KEY` to protect subscribers). |
| Play purchase fails with `"couldn't confirm it yet"` (`503` in Worker logs) | GCP service account lacks Play Console permissions or `GOOGLE_SERVICE_ACCOUNT` JSON is stale. | Check Worker logs (`npx wrangler tail`) for HTTP 401/403 from Android Publisher; verify Play Console permissions (*View financial data* + *View app information and download bulk reports*). |
| Legitimate phone blocked with `device_unverified` | Device failed `MEETS_BASIC_INTEGRITY` (or sideloaded Play AAB). | Inspect `failed_checks` on `yiddishvoicetotext.com` → Admin → Failed checks; optionally grant device hours there. |
| `AfterStopSpeedTest` fails (`>50 ms`) | Regression in `OggOpus.Stream` draining, `CloudTranscription.run` ignoring `stream`, or overloaded emulator host. | Inspect `AfterStopSpeed` logcat lines; verify `stream.finish()` is called and no extra sync work happens before OkHttp sends first byte. |
| `WordForWord.apk` fails to install over prior GitHub version | Signed with a different keystore than `~/.android/debug.keystore`. | Verify cert fingerprint matches `90:79:A6:...:BE:1A` via `apksigner verify --print-certs WordForWord.apk`. |
| Accessibility service stops working after phone sits idle | OEM battery killer / recents clear killed service process. | Guide user through MainActivity → **Keep running** (`BackgroundSettings.kt`) for their OEM. |
| `privacy.yml` GitHub Pages deploy fails | Stale Pages action version (previously fixed by upgrading to `v5`). | Ensure `configure-pages`, `upload-pages-artifact`, and `deploy-pages` stay on `v5+`. |
| Live transcription toggle fails to enable (`"The download was damaged"` or `"Download failed"`) | `models/silero-vad-v6.bin` was moved/modified on `main` without updating `SileroVad.kt`'s `SHA256`, or phone is offline. | Verify `models/silero-vad-v6.bin` exists on `main` and matches `SileroVad.SHA256`. |
| ElevenLabs Live stops mid-take (`auth_error`, `quota_exceeded`, `unaccepted_terms`) | User's own ElevenLabs key is invalid, lacks STT permission, is out of credits, or needs terms acceptance at `elevenlabs.io`. | Unfinished audio is saved in History automatically; user updates their key/account under Transcription settings → **ElevenLabs API Key**. |
| Credential Manager Google Sign-In fails (`WebAccount`) on a new build/key | APK/AAB signing certificate SHA-1 lacks a matching Android OAuth client in the website's Google Cloud project, or `googleid` was bumped past `1.2.0` on Android 6. | Register an Android OAuth client for the new signing key SHA-1 in the website's Google Cloud project; keep `googleid:1.2.0` for `minSdk 23`. |
