# Codebase & Function Reference

## 1. Annotated Directory Tree

```text
.
├── .github/workflows/
│   ├── check.yml                  # CI: unit tests (browser + play) & selfInstall Kotlin compile
│   └── privacy.yml                # CI: publishes docs/privacy.html + style.css to GitHub Pages
├── app/
│   ├── build.gradle.kts           # Android config, 3 product flavors, signing, dependencies
│   ├── proguard-rules.pro         # R8 keep rules for legacy sherpa-onnx & commons-compress warnings
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── kotlin/com/kafkasl/phonewhisper/   # Core app (22 Kotlin files)
│       │   ├── kotlin/com/k2fsa/sherpa/onnx/      # Legacy upstream JNI wrappers (unused at runtime)
│       │   └── res/
│       │       ├── drawable/ & mipmap-anydpi-v26/ # Adaptive launcher icon, ic_mic, ic_retry
│       │       ├── values/ & values-night/        # Theme.PhoneWhisper, colors, strings
│       │       └── xml/
│       │           ├── accessibility_service_config.xml
│       │           └── file_paths.xml             # FileProvider filesDir/audio/ export
│       ├── play/kotlin/.../       # Play-only: Billing.kt, Integrity.kt, UpdateAction.kt (no-op)
│       ├── github/kotlin/.../     # Shared by browser & selfInstall: no-op Billing.kt & Integrity.kt
│       ├── browser/kotlin/.../    # UpdateAction.kt (opens APK URL in browser)
│       ├── selfInstall/
│       │   ├── AndroidManifest.xml # Adds REQUEST_INSTALL_PACKAGES + InstallStatusReceiver
│       │   └── kotlin/.../UpdateAction.kt         # In-app APK download + PackageInstaller
│       ├── debug/
│       │   ├── AndroidManifest.xml                # Links cleartext localhost network_security_config
│       │   └── res/xml/network_security_config.xml # Cleartext HTTP for localhost / 127.0.0.1
│       ├── test/kotlin/.../       # 10 JVM JUnit 4 unit test files
│       └── androidTest/
│           ├── assets/speech15s.pcm               # 15 s 16 kHz PCM test fixture
│           └── kotlin/.../
│               ├── AfterStopSpeedTest.kt          # Release-gating <50 ms post-stop speed test
│               └── TestRunner.kt                  # Disables PostHog before Application.onCreate
├── docs/
│   ├── index.html, privacy.html, style.css, main.js, *.svg, *.png  # Static site & icons
│   ├── a/index.html               # Browser fallback page for App Link access codes
│   ├── bus-guide/                 # This handover guide (7 files)
│   └── play-store/                # Launch checklist, declarations, listing, production app draft, assets
├── scripts/
│   ├── release.sh                 # Tests, builds, speed-tests on emulator, signs, creates GitHub release
│   ├── play-bundle.sh             # Tests & builds upload-key-signed WordForWordPlay.aab
│   ├── render-privacy.py          # Converts PRIVACY.md -> docs/privacy.html
│   └── play-graphics.py           # Generates store icon & feature graphic assets
├── server/
│   ├── package.json               # Vitest, Miniflare, Wrangler, TypeScript
│   ├── schema.sql                 # Cloudflare D1 schema (12 tables)
│   ├── wrangler.jsonc             # Worker `word-for-word` config, D1 binding, assetlinks route
│   ├── src/
│   │   ├── worker.ts              # Cloudflare Worker entry + `Yiddish` RPC WorkerEntrypoint
│   │   ├── index.ts               # HTTP router, auth, holds, billing math, OpenRouter proxy, Yiddish RPC logic
│   │   ├── store.ts               # `Store` interface + `d1Store()` atomic SQLite/D1 queries
│   │   └── google.ts              # OAuth2 JWT signing + Play Publisher v3 & Play Integrity HTTP clients
│   └── test/
│       ├── index.test.ts          # Unit tests (in-memory store + SQLite-backed D1 shim)
│       ├── local.test.ts          # Adversarial integration tests on real bundled Worker in Miniflare
│       ├── local-run.ts           # Miniflare harness with mocked OpenRouter & Google APIs
│       ├── yiddish-e2e.test.ts    # Optional cross-repo E2E test with real `yiddishtry` Worker
│       ├── audio.ts & sqlite-d1.ts # Audio fixture builders & Node SQLite D1 shim
├── site/
│   └── wrangler.jsonc             # Static asset Worker `word-for-word-site` serving `../docs`
├── AGENTS.md, README.md, PRIVACY.md, LICENSE, Makefile, .env.example
└── build.gradle.kts, settings.gradle.kts, gradle.properties, gradlew, gradlew.bat
```

## 2. Entry Points

### 2.1 Android App Entry Points (`app/src/main/AndroidManifest.xml`)

| Component | Exported | Trigger / Intent | Role |
| --- | --- | --- | --- |
| `WordForWordApp` (`Analytics.kt`) | N/A (`Application`) | Process start | Initializes PostHog (`Analytics.init`) and kicks off background Play Integrity registration (`FreeMinutes.registerSoon`). |
| `MainActivity` | `true` (`singleTop`) | `LAUNCHER`, App Link `https://nuchemweber.com/wordforword/a*`, deep link `wordforword://a/*` | Settings UI, guided setup walkthrough (mic → accessibility → API key), Play subscription/usage display, access-link activation, update check, settings import/export. |
| `WhisperAccessibilityService` | `false` (`BIND_ACCESSIBILITY_SERVICE`) | Android Accessibility framework (+ debug-only broadcast `com.isaacweber.wordforword.DEBUG_DICTATE`) | Floating mic overlay, physical key shortcut listener, audio recording/streaming, transcription dispatch, text injection, retry state machine. |
| `ShareActivity` | `true` | `ACTION_SEND` for `audio/*`, `application/ogg`, `video/*` | Decodes shared media to 16 kHz mono PCM, splits into ~5 min quiet-cut chunks, transcribes (cloud or Yiddish async job), copies to clipboard + saves to History. |
| `HistoryActivity` | `false` | Launched from `MainActivity` | Lists saved transcriptions and failed/kept recordings; tap to copy, long-press to delete, Play/Save/Share audio via `FileProvider`. |
| `SubscribeActivity` (`SubscribeSheet.kt`) | `false` (`taskAffinity=""`, `excludeFromRecents="true"`) | Launched from `WhisperAccessibilityService` on out-of-time (`OUT_FREE`, `OUT_HOURS`) | Transparent host activity that displays `SubscribeSheet` over the active app without bringing `MainActivity` forward. |
| `InstallStatusReceiver` (`src/selfInstall/UpdateAction.kt`) | `false` | `PackageInstaller` commit callback (`selfInstall` flavor only) | Launches Android install confirmation dialog or reports failure toast. |

### 2.2 Cloudflare Worker Entry Points (`server/src/worker.ts` & `index.ts`)

| Endpoint / RPC | Auth Headers / Params | Purpose |
| --- | --- | --- |
| `POST /v1/register` | `X-Device-Id`, body `{integrity_token?, integrity_error?, model, android, app_version}` | Verifies Play Integrity token, deletes `failed_checks` row on pass, returns `{device_token}`. Logs failures to `failed_checks`. |
| `GET /v1/usage` | `X-Device-Id`, `X-Device-Token` (or `X-Access-Code`) | Returns `{used_seconds, free_seconds, month, subscribed, out, access, plan}`. Triggers lazy subscription refresh & daily top-up refund check. |
| `POST /v1/purchases` | `X-Device-Id`, `X-Device-Token`, body `{product_id, purchase_token}` | Verifies `monthly` or `extra_hours_4` with Google Play Publisher API and records in D1. Returns `{subscribed, out}`. |
| `POST /v1/transcriptions` | `X-Device-Id`, `X-Device-Token` (or `X-Access-Code`), OpenRouter-compatible JSON | Validates audio length, acquires upfront atomic hold, proxies sanitized body to OpenRouter (with model backups + language retry), returns OpenRouter JSON + `X-Model`, reconciles hold in `ctx.waitUntil`. |
| `GET /.well-known/assetlinks.json` | Public (routed from `nuchemweber.com`) | Serves Android App Links JSON listing Play signing SHA-256 and GitHub debug SHA-256. |
| `Yiddish.check(device, token, code?, take?, seconds?)` | Cloudflare Service Binding RPC | Authorizes Yiddish take (always requires valid `X-Device-Token` or grant) and optionally holds `2 * (ceil(seconds) + 1)` plan seconds in `yiddish_takes`. |
| `Yiddish.charge(device, seconds, code?, take?, job?)` | Cloudflare Service Binding RPC | Settles a held take (or direct-charges legacy callers) at `2x` weight, recording optional shared-file `job` ID. |
| `Yiddish.release(take)` | Cloudflare Service Binding RPC | Refunds an untyped take's hold once. |
| `Yiddish.refund(job)` | Cloudflare Service Binding RPC | Refunds a previously charged shared-file job that later failed on the model server. |

## 3. Module-by-Module Symbol Reference

### 3.1 Core Android Modules (`app/src/main/kotlin/com/kafkasl/phonewhisper/`)

| File | Key Symbols | Responsibility & Interactions |
| --- | --- | --- |
| `WhisperAccessibilityService.kt` | `instance`, `onStateChanged`, `capturingShortcut`, `applyShortcutSettings()`, `onKeyEvent()`, `applyVisibility()`, `startRecording()`, `stopAndTranscribe()`, `transcribeApi()`, `transcribeYiddish()`, `handleTranscriptionResult()`, `injectText()`, `typeLikeKeyboard()`, `trySetText()`, `checkTextLanded()`, `isPlaceholder()`, `tryPaste()` | Core dictation state machine (`IDLE`, `RECORDING`, `TRANSCRIBING`, `RETRY`). Manages 3 `TYPE_ACCESSIBILITY_OVERLAY` windows (floating button + level bars + spinner, bottom drag-to-hide `✕` target, feedback pill). Saves per-app positions in `button_positions`. Keeps failed PCM for retry and writes to `HistoryStore` via a single-threaded executor. |
| `MainActivity.kt` | `onCreate()`, `onResume()`, `onNewIntent()`, `maybeRunSetup()`, `showAccessibilityStep()`, `showAccessibilityDisclosure()`, `onPlanTap()`, `useAccessLink()`, `loadFreeMinutes()`, `pickCloudModel()`, `pickLanguage()`, `captureShortcut()`, `exportSettings()`, `importSettings()`, `refresh()` | Programmatic settings UI. Forces `use_local = false` and `use_post_processing = false` on startup. Drives setup wizard (mic → accessibility disclosure + sideload 3-step or Play 1-step → API key when needed). Calls `Billing.sync()` on launch and `Updater.checkForUpdate()` + `FreeMinutes.usage()` on resume. |
| `CloudTranscription.kt` | `ready()`, `warm()`, `run()`, `trackFailure()`, `Outcome` | Orchestrates cloud transcription for both dictation and `ShareActivity`. Decides direct OpenRouter vs. server proxy (`FreeMinutes.inUse`), finishes `OggOpus.Stream` (or encodes WAV to Ogg), retries Ogg HTTP 400 as WAV, handles server `device_unverified` re-registration and `OUT_CODES` `Billing.sync()` retry once, and tries client-side backup model when using own API key. |
| `TranscriberClient.kt` | `DEFAULT_MODEL`, `CLOUD_MODELS`, `LANGUAGES`, `languagesFor()`, `languageCode()`, `shouldTryAnotherModel()`, `fallbackFor()`, `buildBody()`, `buildBodyJson()`, `parseResponse()`, `warm()`, `transcribe()`, `checkKey()`, `serverError()`, `httpError()` | OkHttp client (15 s connect, 70 s read, 30 s write) for OpenRouter and Word for Word server. Maps language codes per model (e.g., `no -> nb`, `tl -> fil`, `yi -> he` for GPT Transcribe), adds provider-specific verbatim switches (`azure`, `elevenlabs`, `deepgram`, `assemblyai`), retries language-rejected 400/422 as `"auto"`, attaches `UploadTiming` listener. |
| `FreeMinutes.kt` | `available`, `inUse()`, `deviceId()`, `deviceToken()`, `identify()`, `registerSoon()`, `register()`, `usage()`, `usageNow()`, `subscribed()`, `out()`, `noTimeLeft()`, `outMessage()`, `remember()`, `OUT_FREE`, `OUT_HOURS`, `OUT_GIVEN`, `OUT_CODES` | Manages Play build server identity, Play Integrity registration (retries only once per process start via `@Volatile refused`), `/v1/usage` polling, and cached local subscription/out-of-time state. Clears stored `Access` code if server returns `"access": null`. |
| `Access.kt` | `LINK`, `codeIn()`, `code()`, `who()`, `clear()`, `normalize()`, `useCode()` | Parses `https://nuchemweber.com/wordforword/a/?c=<code>` and `wordforword://a/<code>`, validates 12-char alphanumeric codes against `GET /v1/usage`, and persists `access_code` / `access_who`. |
| `YiddishServer.kt` | `available()`, `enabled()`, `needsConsent()`, `DISCLOSURE`, `installId()`, `warm()`, `isOff()`, `transcribe()`, `transcribeJob()` | Talks to `yiddishtry` Worker (180 s read timeout). Dictation sends WAV to `/api/transcribe` while pinging `/api/warm` every 10 s (`WARM_EVERY_MS`) to warm Modal fallback. Shared files use async `/api/job` + 3 s `/api/job/status` polling to avoid Cloudflare's 125 s timeout. |
| `OggOpus.kt` | `encode(wav)`, `Stream.start()`, `Stream.write()`, `Stream.finish()`, `Stream.cancel()` | Android 10+ (`SDK_INT >= 29`) 24 kbps Opus encoder using `MediaCodec` + `OggWriter`. `Stream` runs on background thread `"opus-stream"` via `LinkedBlockingQueue`, draining without blocking during recording so `finish()` takes `<50 ms`. |
| `OggWriter.kt` | `write(packets, preSkip, inputRate, channels)`, `samples48k(packet)`, `crc(data)` | Pure-Kotlin RFC 7845 Ogg container writer with RFC 6716 packet sample calculation and Ogg CRC-32 (`0x04c11db7`). Built because MAI-Transcribe 2 rejected Android's native `MediaMuxer` Ogg output. |
| `WavWriter.kt` | `encode(pcm, sampleRate, channels, bitsPerSample)` | Prepends standard 44-byte RIFF/WAVE PCM header (16 kHz, 16-bit mono default). |
| `AudioDecoder.kt` | `AudioDecoder.decode()`, `MonoResampler`, `AudioSplitter.pieceSize()`, `AudioSplitter.quietest()` | Decodes any Android-playable audio/video track via `MediaExtractor` + `MediaCodec` directly to a temp 16 kHz mono PCM file. `AudioSplitter` cuts long files into ~5 min (`PIECE`) chunks at the lowest-energy 200 ms frame in the final 30 s (`SEARCH`), keeping requests well below OpenRouter's 25 MB limit. |
| `ShareActivity.kt` | `onCreate()`, `decode()`, `nextPiece()`, `send()`, `sendCloud()`, `finishWith()`, `fail()` | Handles `ACTION_SEND` media intents. Prompts for Yiddish (and Play consent if needed), streams 5-minute chunks sequentially, shows `%` progress, opens `SubscribeSheet` inline on out-of-time, joins text, copies to clipboard, and saves to `HistoryStore`. |
| `HistoryStore.kt` | `Entry`, `add()`, `addWithAudio()`, `update()`, `all()`, `delete()`, `clear()`, `audioFile()`, `alwaysSaveAudio()` | Synchronized JSON + audio file persistence in `filesDir/history.json` and `filesDir/audio/`. Encodes kept PCM to Ogg Opus (or WAV on Android <10). Auto-prunes entries older than 24 h unless `keep_history_forever` is set. |
| `HistoryActivity.kt` | `render()`, `togglePlay()`, `share()`, `copyTo()` | Displays history list, `Keep history forever` & `Always save audio` toggles, Clear all, inline `MediaPlayer` playback, SAF document Save, and `FileProvider` Share. |
| `SubscribeSheet.kt` | `SubscribeSheet.offers()`, `SubscribeSheet.offer()`, `SubscribeSheet.show()`, `SubscribeActivity` | Bottom-sheet purchase prompt for Play build out-of-time states (`OUT_FREE`, `OUT_HOURS`). Launches `Billing.subscribe` or `Billing.buyHours` directly; falls back to feedback bubble if Android blocks background activity launch after 1.5 s. |
| `Shortcut.kt` | `Shortcut` (pref helpers + `keyName`, `describe`), `ShortcutMatcher` (`onDown`, `holdElapsed`, `onUp`, `blocks`) | Physical keyboard/keypad shortcut matcher supporting multi-key chords, configurable hold duration, optional single-key consumption (`blockKey`), flip-phone bounce filter (`BOUNCE_MS = 300`), and double-trigger guard (`REFIRE_MS = 1000`). |
| `BackgroundSettings.kt` | `Vendor`, `Step`, `vendor()`, `steps()`, `open()`, `hasRecentsLock()` | OEM battery/autostart guidance (`dontkillmyapp`-style) for Xiaomi, Samsung, Huawei, Honor, OPPO/OnePlus/realme, vivo/iQOO, ASUS, Meizu, Transsion, and stock Android, with fallback to App Info. |
| `SettingsBackup.kt` | `export()`, `parse()`, `apply()`, `THIS_PHONE` | Typed JSON backup/restore of `phonewhisper` SharedPreferences while preserving device-bound keys (`device_token`, `acc_disclosure_agreed`, `yiddish_training_consent`, `yiddish_install`). |
| `Analytics.kt` | `Analytics.init()`, `enabled()`, `setEnabled()`, `track()`, `WordForWordApp` | PostHog wrapper (`sessionReplay = false`, `captureDeepLinks = false`), registers `flavor` and `debug_build` super-properties. |
| `UploadTiming.kt` | `UploadTiming` (`OkHttp.EventListener`) | Captures DNS, connect, connection reuse, send, TTFB wait, and byte counts per upload into PostHog `upload_timing`. |
| `Updater.kt` | `checkForUpdate()`, `parseRelease()`, `isNewer()`, `Release` | Checks GitHub `/releases/latest` for `BuildConfig.APK_NAME` (`browser` and `selfInstall` only). |
| `LevelBarsView.kt` | `setLevel()`, `start()`, `stop()`, `onDraw()` | Custom animated 5-bar voice-level visualizer rendered inside the floating mic button during recording. |

### 3.2 Flavor-Specific Implementations

| Flavor Source Set | Files | Behavior |
| --- | --- | --- |
| `app/src/play/` | `Billing.kt`, `Integrity.kt`, `UpdateAction.kt` | Real Play Billing 9.1.0 (`subscribe`, `buyHours`, `manage`, `sync`, `register` → `/v1/purchases` + acknowledge/consume); real Play Integrity Standard token fetch; no-op `UpdateAction`. |
| `app/src/github/` (wired to `browser` + `selfInstall`) | `Billing.kt`, `Integrity.kt` | Stand-in `Billing` (`available = false`; `sync` only refreshes `/v1/usage` for access codes); stand-in `Integrity` (always returns `null`). |
| `app/src/browser/` | `UpdateAction.kt` | Opens GitHub release APK URL via `ACTION_VIEW` in the browser (avoids `REQUEST_INSTALL_PACKAGES` and Play Protect warnings). |
| `app/src/selfInstall/` | `UpdateAction.kt`, `AndroidManifest.xml` | Downloads APK to `cacheDir/update.apk` and installs via `PackageInstaller` + `InstallStatusReceiver`. Declares `REQUEST_INSTALL_PACKAGES`. |
| `app/src/debug/` | `AndroidManifest.xml`, `res/xml/network_security_config.xml` | Allows cleartext HTTP to `localhost` and `127.0.0.1` for `AfterStopSpeedTest` and `adb reverse` local Worker testing. |

### 3.3 Legacy Upstream Files (Present in Repo, Disabled at Runtime)

Inherited from `kafkasl/phone-whisper` and kept in-tree but hidden/forced off by `MainActivity.kt` (`use_local = false`, `use_post_processing = false`):
- `LocalTranscriber.kt`, `ModelDownloader.kt`, `PostProcessor.kt`, and `app/src/main/kotlin/com/k2fsa/sherpa/onnx/*` (`OfflineRecognizer.kt`, `OfflineStream.kt`, `Vad.kt`, `FeatureConfig.kt`, `HomophoneReplacerConfig.kt`, `QnnConfig.kt`). No native `.so` Sherpa-ONNX binaries are shipped in the APK.

### 3.4 Cloudflare Worker Modules (`server/src/`)

| File | Key Exported Symbols | Responsibility |
| --- | --- | --- |
| `worker.ts` | `class Yiddish extends WorkerEntrypoint<Env>`, `default` | Production Cloudflare entry point exposing HTTP handler + `Yiddish` RPC (`check`, `charge`, `release`, `refund`). Separated from `index.ts` so unit tests run in Node without `cloudflare:workers`. |
| `index.ts` | `handle()`, `audioLength()`, `audioSeconds()`, `planSeconds()`, `forwardedBody()`, `accessCode()`, `subscribed()`, `recheckDue()`, `refreshed()`, `takeBackRefunds()`, `choices()`, `choose()`, `integrityProblem()`, `deviceToken()`, `tryAnother()`, `yiddishCheck()`, `yiddishCharge()`, `yiddishRelease()`, `yiddishRefund()`, `ASSET_LINKS`, `RECORDING_RUNS_MS`, `TAKE_RUNS_MS`, `YIDDISH_WEIGHT` | Complete HTTP API & business logic: optional rate limiting, Play Integrity decoding + HMAC issuance, subscription/refund reconciliation, strict audio duration & S/PDIF inspection, upfront hold reservation, OpenRouter forwarding with model fallback + language retry, `ctx.waitUntil` settlement, and Yiddish RPC handlers. |
| `store.ts` | `d1Store()`, `usagePeriod()`, `DEFAULT_MODELS`, `noTable()`, `Store` interface | All SQLite/D1 persistence. Uses single-round-trip `db.batch()` transactions for atomic hold reservation (`reserve`, `holdTake`), idempotent settlement (`settle`, `settleTake`, `releaseTake`, `refundJob`), orphan hold expiration (`expire`), atomic top-up crediting (`addTopup`), and FIFO top-up refund clawback (`takeBackTopups`). |
| `google.ts` | `PACKAGE`, `VOIDED_WINDOW_MS`, `verify()`, `productState()`, `voidedPurchases()`, `decodeIntegrity()` | Pure Web Crypto (`RSASSA-PKCS1-v1_5` SHA-256) Google OAuth2 service account token minting (cached per scope in Worker memory) + Android Publisher v3 and Play Integrity REST calls. |

### 3.5 Test Suites

- **Android JVM unit tests (`app/src/test/`):** `AudioSplitterTest`, `ModelDownloaderTest`, `MonoResamplerTest`, `OggWriterTest`, `PostProcessorTest`, `SettingsBackupTest`, `ShortcutMatcherTest`, `TranscriberClientTest`, `UpdaterTest`, `WavWriterTest`.
- **Android instrumented tests (`app/src/androidTest/`):** `AfterStopSpeedTest` (release gate: warm post-stop Ogg finish `<50 ms` and stop-to-first-upload-byte `<50 ms` on `speech15s.pcm` against local `FakeServer`), using `TestRunner` (disables PostHog).
- **Server tests (`server/test/`):** `index.test.ts` (unit tests against in-memory store & Node SQLite D1 shim), `local.test.ts` (adversarial burst, spoofing, refund, hangup, and hold-expiry tests against real bundled Worker in Miniflare via `local-run.ts`), and `yiddish-e2e.test.ts` (opt-in cross-repo E2E test with real `yiddishtry` Worker + Python stand-in model servers).
