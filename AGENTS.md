# Word for Word: agent notes

> **Full handover guide:** See [`docs/bus-guide/README.md`](docs/bus-guide/README.md) for architecture diagrams, complete codebase map, ADRs, operations runbook, roadmap, and onboarding checklist.

## Related projects (cross-repo prompts welcome)

Prompts started in this workspace can target this repo or any of the sibling projects below (each keeps its own folder and GitHub repo). When asked to audit, check, or change "all of it" or work on one of them, read that project's entry doc first and commit/deploy each repo under its own workflow:

- **Word for Word** (`.`, GitHub `isaacweber613/word-for-word`, public, branch `main`): Android dictation app (`app/`) and Cloudflare Worker (`server/`). Docs: `AGENTS.md`, `AGENTS.local.md` (local only), `docs/bus-guide/README.md`.
- **yiddishvoicetotext.com** (`../yiddishvoicetotext`, GitHub `isaacweber613/yiddishvoicetotext`, private, branch `master`): Paid Yiddish speech-to-text website (`site/` Cloudflare Worker, `backup/` Modal GPU + Opus workers, Word for Word Admin tabs). Docs: `README.md`, `docs/bus-guide/README.md`.
- **Yiddish speech-to-text** (`../yiddish-stt`, GitHub `isaacweber613/yiddish-stt`, private, branch `main`): STT training/eval pipeline (`scripts/`, `eval/`), PC model server & `yiddishtry` Worker (`tryout/`), and recorder (`recorder/`). Docs: `AGENTS.md`, `docs/TRAINING.md`, `docs/SETTINGS.md`, `docs/bus-guide/README.md`.
- **Yiddish text-to-speech** (`../yiddish-stt/tts`, inside `isaacweber613/yiddish-stt`, data in `E:/yiddish-stt/tts`): F5-TTS base + Isaac's voice training, evaluation, and packaging. Docs: `../yiddish-stt/tts/README.md`.

## Builds and flavors

Three flavors in `app/build.gradle.kts`, all Android 6+ (`minSdk = 23` for PostHog) with the keyboard shortcut:

- `browser` (`WordForWord.apk`, GitHub): Update opens the new APK in the browser (`src/browser/`). No `REQUEST_INSTALL_PACKAGES`, so it installs without a Play Protect warning.
- `selfInstall` (`WordForWordSelfUpdate.apk`, GitHub): downloads and installs updates in-app (`src/selfInstall/`, uses `REQUEST_INSTALL_PACKAGES`). Play Protect flags it as harmful ("Install anyway" works). Keep the in-app installer only in this flavor.
- `play` (`WordForWordPlay.aab`, Play Store only): `BuildConfig.UPDATES = false` (Play bans self-updating). Signed with `~/.android/wordforword-upload.jks` (password in gitignored `keystore.properties`). GitHub builds stay on the debug key so updates install over older releases.

Every change goes into all three flavors, and every GitHub release ships both APKs.

Backups of the keys (Isaac, 2026-11-30): the upload key, `keystore.properties` and `~/.android/debug.keystore` are saved encrypted in the private repo `isaacweber613/secrets` (`C:/Users/Isaac/Documents/code/secrets`, `projects/word-for-word`). After changing any of them, run its `export.ps1 word-for-word`, then commit and push there. Never put them in this public repo, even encrypted.

## App size

Measure every change that grows the APK or installed size. Up to +5%: proceed and report before/after sizes. Over +5%: share before/after sizes and wait for Isaac's OK before shipping.

## Releasing

- **GitHub:** Bump `versionCode` and `versionName` in `app/build.gradle.kts`, commit and push, write release notes to a file, and run `./scripts/release.sh <notes-file>`. It runs unit tests, builds/signs both APKs, runs `AfterStopSpeedTest` on an emulator (after-stop compression and stop-to-upload must each take under 50 ms on a 15 s speech clip; boots `WFW_AVD`, default `FlashDim_Pixel_10_Pro_XL_API_37`, hidden if none is running and shuts it down after), and publishes both APKs while keeping older releases up. Blip APKs to Isaac's phone only when asked.
- **Google Play:** Run `./scripts/play-bundle.sh` to build `WordForWordPlay.aab`. Upload every release (Isaac, 2026-12-01, dropped the old once-every-1-2-days batching). Always upload to **internal and closed testing together**. Isaac's phone is on internal testing (since 2026-12-01: updates arrive with no Google review); closed testing (the Google Group) gets each version after review.
- **Release notes and store text:** Describe what users get only. Never mention Isaac's PC or where servers run (only the privacy policy and Yiddish consent screen disclose that). Leave Yiddish out of Play release notes ("halfway a hidden feature").
- **CI fallback:** `.github/workflows/check.yml` builds and runs unit tests on GitHub when the PC is short on RAM.

## Play-only UI and compliance

Add consent dialogs, settings rows, and policy links only when Play policy requires them, and only in `play` (`BuildConfig.FLAVOR == "play"`):

- Included in `play` only: Settings "Privacy policy" row, "Yiddish training" Agree/No thanks dialog (`YiddishServer.needsConsent`), and Accessibility disclosure (reads only the focused text box, never saves or shares it).
- Left out on purpose (do not add unless Google rejects): consent dialog for normal cloud dictation; settings row to turn off Yiddish training or copy an ID.

## Server (`server/`)

Cloudflare Worker `word-for-word` (`https://word-for-word.ynbsd6242.workers.dev`) backed by D1 `word-for-word` (`server/schema.sql`, `server/wrangler.jsonc`).

- **Deploy and test:** `cd server && npm test && npx wrangler deploy`. `server/test/local.test.ts` runs adversarial tests against the bundled Worker in Miniflare with mocked external APIs.
- **Secrets (`wrangler secret put`):** `OPENROUTER_KEY` ($10/month cap), `GOOGLE_SERVICE_ACCOUNT` (`play-purchases@word-for-word-515315.iam.gserviceaccount.com` in GCP project "Word for Word" #384040985984; needs Play Console "View financial data" plus account-level "View app information and download bulk reports (read-only)"), `DEVICE_TOKEN_SECRET`, and optional `OPENROUTER_PAID_KEY`.
- **Who uses the server:** Play build uses it for 30 free minutes/month (`FREE_SECONDS_PER_MONTH`) when no OpenRouter key is entered, plus paid plans and access links. GitHub builds have no free minutes and use `SERVICE_URL` only with an access link (otherwise they need the user's own OpenRouter key).
- **Play Integrity (`REQUIRE_INTEGRITY = "true"`):** Standard request (`src/play/.../Integrity.kt`) requiring `PLAY_RECOGNIZED` + `MEETS_BASIC_INTEGRITY` (weakest device check, so GrapheneOS/rooted phones work). `POST /v1/register` issues HMAC `X-Device-Token`. Failures report at most once per app start to D1 `failed_checks` and show on `yiddishvoicetotext.com` -> Admin -> Failed checks, where Isaac can grant monthly hours by device ID.
- **Models and billing math:** The server picks the main model and up to two backups (free vs. paid) from D1 `models`, managed on `yiddishvoicetotext.com` -> Admin -> Models (response header `X-Model`). **Leave model picking and benchmarking to Isaac.** Usage counts in plan seconds from OpenRouter's `usage.cost` (free minutes at $0.10/hr, paid/given hours at $0.15/hr; pricier models use time proportionally faster). Recordings reserve audio duration upfront (`Store.reserve`, `recording_holds`, 100 s orphan expiry) and reconcile on completion.
- **Audio and speed:** Cloud dictation streams Ogg Opus while recording (`OggOpus.Stream`, Android 10+) using custom `OggWriter.kt` (MAI-Transcribe 2 rejects Android's Ogg muxer) and warms the upload connection on start (`CloudTranscription.warm`). The server reads duration from audio packets (`audioLength`), not byte size; refused Ogg retries as WAV. Each recording carries `X-Recording-Id` (a UUID from `CloudTranscription.Take`), so its upload, a whole-file retry and the backup model hold and count once on the server (`claim`, `recording_holds.recording`).
- **Dictation delays:** From Stop to text, separate phone connection, Worker processing and external OpenRouter time (round trip). Count overlaps once and flag gaps. Estimate Cloudflare's added network and processing time with paired direct and Worker tests (`bench/README.md`).

## Paid plan (Play Billing)

Implemented in `src/play/.../Billing.kt` (no-op stand-in in `src/github/`).

- **Products:** Subscription `monthly` (US$2.99/mo, 10 hr/mo, 7-day grace, 53-day account hold) and one-time `extra_hours_4` (US$0.99, 4 hr, never expire, usable only while subscribed). Keep Google's $2.99/$0.99 rounding (don't ask about the cent). No yearly plan yet.
- **Play payments profile:** Statement name `WORD FOR WORD`, support `micromaxpro7@gmail.com`, non-trader account, **not offered in the EEA or UK** (keep it that way while selling). Don't remind Isaac about payout bank verification.
- **Renewals and refunds:** Checked lazily on expiry via Android Publisher `subscriptionsv2` (ACTIVE/grace served; grace keeps counting in the prior billing period until ACTIVE with a new expiry; canceled works until paid expiry; EXPIRED/ON_HOLD/PAUSED/PENDING/GONE refused), plus background daily checks for revocations and Voided Purchases API for top-up refunds (no Pub/Sub RTDN).
- **UI:** Settings shows hours left (`plan` from `/v1/usage`). Out-of-time refusals (`OUT_FREE`, `OUT_HOURS`) in Play open `SubscribeSheet` (`SubscribeActivity` over the current app, with a 1.5 s fallback to toast if the overlay button is hidden; GitHub builds and `OUT_GIVEN` keep plain messages). Offer the subscription first; own OpenRouter key stays secondary.

## Access links (given hours)

- Managed at `yiddishvoicetotext.com` -> Admin -> Access (`grants`, `grant_usage`). Link: `https://nuchemweber.com/wordforword/a/?c=<code>` (Android App Link verified via Worker `assetlinks.json` for Play + debug keys; fallback `docs/a/index.html` -> `wordforword://a/<code>`).
- No Settings input row in any build; the link is the only way in. Do not add Google Sign-In (rejected in 0.9.16; unused OAuth clients remain in GCP project "Word for Word").
- `X-Access-Code` (or a device grant from Failed checks) runs first on paid models ($0.15/hr), stands in for Play Integrity, and returns 402 `given_hours_used` without falling back to free minutes.

## Yiddish takes and shared media

- **Yiddish dictation (`YiddishServer.kt`, Play build, or any build with an access code):** With Yiddish selected, long-pressing the idle mic or pressing "Yiddish shortcut keys" sends WAV to the `yiddishtry` Worker (`yiddish-stt/tryout/`) -> Isaac's PC (the live model is whatever `E:/yiddish-stt/tryout.model` names, `r3mix` since 2026-12-06; see yiddish-stt `AGENTS.md`), saved to `E:/yiddish-stt/takes`. Quick tap / normal shortcut sends to the cloud model with Auto language. GitHub builds without an access code treat Yiddish as a normal cloud language. The training-consent dialog (`needsConsent`) shows only in the Play build (checked 2026-12-11).
- **Fallback:** If the PC is off (503/unreachable), falls back to the cloud model with Auto language and says so. **Never stop the PC model server to test.**
- **Authorization and holds:** `yiddishtry` calls this Worker's RPC `Yiddish` (`WFW` binding) with `X-Device-Id` + `X-Device-Token`. Requires Play Integrity and remaining time (counts 2x, reserved in `yiddish_takes`, 210 s expiry); no phone is exempt. Deploy order for RPC changes: D1 migrations -> `server/` -> `yiddish-stt/tryout/worker`.
- **Shared audio/video (`ShareActivity.kt`):** Accepts `audio/*` and `video/*`, decodes audio (`AudioDecoder.kt`), splits into ~5 min quiet-cut chunks (`AudioSplitter`, staying under OpenRouter's 25 MB limit), and copies to clipboard + History. Several files can be shared at once (`SEND_MULTIPLE`, 0.9.35): cloud files all go at once (0.9.49, each file has its own request in flight, outputs kept in share order; `ShareBatchTest`), one paragraph per file, one History entry; long files keep their pieces in order and Yiddish PC files still go one at a time. While it works the screen goes behind the app it came from and `ShareNotice.kt` shows a timer, progress, and Stop, only when notifications are allowed and the accessibility service runs (it keeps the process from being frozen); otherwise the progress box stays up with the timer. With the notification there is no box at all: it appears only when the notification is tapped, and a second share while one is running sends the screen back behind instead of showing it (2026-12-15). `ShareActivity` must not be `excludeFromRecents`: Android destroyed the hidden task within 0.5 s (`recent-task-trimmed`). Shared Yiddish asks "Is this recording in Yiddish?" (with Cancel) and uses async PC jobs (`/api/job`, polled every 3 s to avoid Cloudflare's 125 s timeout) with `x-client: app-share`. After answering that question it shows a brief "Submitted" message that fades out before the screen goes behind (Isaac, 2026-12-15).

## Live transcription and the cancel X

- **Live transcription** (Transcription settings page, `type_while_talking`, off by default; Isaac, 2026-12-01, who named it): OpenRouter has no streaming speech-to-text, so `PauseSplitter` cuts cloud takes at 500 ms pauses and each piece is sent and typed in order while the person keeps talking. Silence is never sent: 400 ms is kept around speech and the rest of each pause is dropped; pieces without 250 ms of speech are not sent. It uses `SileroVad.kt`, Silero VAD v6 written in plain Kotlin (no ONNX Runtime, matches onnxruntime to 1e-6), whose 1.2 MB weights download from `models/silero-vad-v6.bin` on `main` only when the setting is turned on. Yiddish takes to the PC are not split. Loudness alone was tried and rejected (dropped about 10% of long pauses on 231 real app takes). Each piece is transcribed alone, so the model capitalizes its first word; `PauseSplitter.carryOn` lowercases it when the previous piece didn't end with . ? or ! (not "I" or all-caps words). Sending earlier words as context isn't possible on the default model: MAI-Transcribe ignores OpenRouter's `prompt`.
- **ElevenLabs Live** (Isaac, 2026-12-01): with the person's own key in "ElevenLabs API Key" (`elevenlabs_key`, Transcription settings), Live transcription streams to Scribe v3 Live (`ElevenLabsLive.kt`, WebSocket `wss://api.elevenlabs.io/v1/speech-to-text/realtime`, $0.22/hour billed on audio sent) instead of OpenRouter pieces. Never with our key or free minutes. It uses ElevenLabs' defaults (Isaac: "I want to kind of use ElevenLabs defaults"): every microphone read is sent at once, silence included, with `commit_strategy=vad` and no VAD settings; skipping silence is only for the OpenRouter pieces, which aren't live. Words are typed the moment ElevenLabs sends its guesses (`partial_transcript`, about every 0.3 s) and fixed in place as it corrects them and when the final text comes (`typeDraft`: deletes only the part that changed; keyboard-style typing, Android 13+; older phones get each final text). Isaac: "Just give it how they give it. Don't add any extra delays." At the stop, unfinished speech is committed and its final words awaited. A dropped connection or error ends the take and saves its unfinished audio to History. Debug builds read `files/fake-mic.pcm` (16 kHz PCM) in place of the microphone, for emulator dictation tests. `ElevenLabsLiveTest` runs against the real service when `ELEVENLABS_KEY_FILE` is set (2026-12-01, defaults: first guess 0.9 s in; each 15 s clip finished about 4 s after its last word). Isaac finds Live less accurate and doesn't plan to use it himself.
- **Cancel X:** while recording (not with Live transcription, since typed pieces can't be taken back; Isaac, 2026-12-01), a light red X the mic's size sits level with the mic, one mic-width plus 64 dp toward the middle of the screen (Isaac moved it there from below the mic the same day). Tapping it stops and discards the take.

## Settings screen

- Isaac (2026-12-01) asked for pages, not one long list with blue section headings. The main page shows Status only when setup is missing, then Update, Transcription settings, Mic button, History, Subscribe, given hours, Permissions, Keyboard shortcuts, Privacy, and Export and import. Each page opens in place in `MainActivity` (`page()`, `openPage()`), with a back arrow on top (`BackBar`, also on History); Android's back gesture returns to the main page.
- Transcription settings: Cloud model, Verbatim mode, Language, Live transcription, OpenRouter API key. Mic button: Vibrate, "Show with the keyboard closed" (`show_with_cursor`), and "Only with the keyboard open in" (apps where the button was dropped on the X). Permissions: microphone, accessibility, Keep running, always listed; the main page row names only what's not done.

## Dictation and History

- Failed transcriptions (legit recordings, not too-short or empty-word answers) keep their audio in History (`filesDir/audio`) with Play, Save, Share, and retry. "Always save audio" (`always_save_audio`) keeps typed audio too; audio deletes with its entry after 24 h unless "Keep history forever" is on.
- **Long entries fold** (0.9.46; Isaac, 2026-12-14: "the show more belongs at the end of the fourth line"): the text ends the fourth line with "… Show more" in accent color, as a link inside the text (`ClickableSpan`, `LinkMovementMethod`); the cut is measured with a `StaticLayout` so the link sits on line four. Opening shows the whole text with "Show less" after its last word. A text that fits in four lines gets no link. Tapping elsewhere on the text or the entry copies all of it, and long-press still deletes.
- **Export history** (0.9.40; moved from History into Export and import in 0.9.41; Isaac, 2026-12-13, to keep his dictations with their audio): a row under Export and import saves everything into one ZIP the person places with Android's file picker (`HistoryExport.kt`, no permissions, nothing uploaded). Entries are numbered oldest first: `NNNN_<date>_<time>.txt` (exact text, only when there is text) and `.ogg`/`.wav` (the saved recording's original bytes), plus `index.json` and `index.csv` (UTF-8) listing every entry with time, text, error, file names, SHA-256 and whether the audio is included, none, or missing. It streams on a background thread with a Cancel button; a stopped or failed export deletes the unfinished file. It reads History like opening the page does and never changes it. Only what History still holds can be exported: with "Keep history forever" off, entries and audio older than 24 h are already gone, and audio exists only for failed takes unless "Always save audio" is on. Tests: `HistoryExportTest`.
- Do not watch text-changed events or send user edits back to the PC.
- **Typing words in:** on Android 13+ the service types the way a keyboard does (`flagInputMethodEditor`, `commitText`; Isaac, 2026-11-29: Grok's box in X dropped `ACTION_SET_TEXT` text while Gboard's paste worked), with no read-back: 0.9.24 read the box right after and wrongly showed "Couldn't type here" with a clipboard copy in Telegram, where the words had landed (Isaac, 2026-11-29); 0.9.25 removed it. No fixed waits (Isaac asked why there was one). Older Android or no keyboard connection: `ACTION_SET_TEXT`, then the box is re-read at once. Words missing after `ACTION_SET_TEXT` are copied to the clipboard with "Couldn't type here" (PostHog `typed_dropped`), never typed twice or auto-pasted. Grok in X was not reproduced here (needs an X login and arm64). Shipped 2026-11-29 as 0.9.24 (versionCode 61): GitHub, Play internal testing, closed testing sent for review (0.9.23 serves closed testing until then).

## Testing gotchas

- Emulators on this PC use `google_apis` images (no Play Store), so Play Integrity and Play Billing purchase screens cannot complete locally.
- Override server URL for testing with `-PserviceUrl=http://localhost:8787` (with `adb reverse tcp:8787 tcp:8787`; debug allows HTTP to localhost) or a `wrangler versions upload --preview-alias ...` URL. Never set `-PserviceUrl` on releases.
- `adb shell input keyevent` and `keycombination` do not reach accessibility services; send hardware key events with `sendevent` (`getevent -p`, AVD needs `hw.keyboard=yes`).
- UI-automation snapshots (`agent-device snapshot`) pause accessibility services while connected; close the session and use `adb shell input tap` when testing the mic button.
- Inject typed text without audio in debug builds: `am broadcast -a com.isaacweber.wordforword.DEBUG_DICTATE --es text "..."`.
