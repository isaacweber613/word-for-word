# Codebase & Function Reference

## 1. Annotated Directory Tree

```text
.
├── .github/workflows/
│   ├── check.yml                  # CI: matrix per flavor (browser/play tests, selfInstall compile), branches only (skips tag runs)
│   └── privacy.yml                # CI: publishes docs/privacy.html + style.css to GitHub Pages
├── app/
│   ├── build.gradle.kts           # Android config, 3 product flavors, signing, dependencies
│   ├── proguard-rules.pro         # R8 keep rules for legacy sherpa-onnx & commons-compress warnings
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── kotlin/com/kafkasl/phonewhisper/   # Core app (32 Kotlin files + 3 legacy upstream files)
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
│       ├── test/
│       │   ├── kotlin/.../        # 18 JVM JUnit 4 unit test files
│       │   └── resources/silero-expected.txt      # Reference Silero VAD probabilities for SileroVadTest
│       └── androidTest/
│           ├── assets/speech15s.pcm               # 15 s 16 kHz PCM test fixture
│           └── kotlin/.../
│               ├── AfterStopSpeedTest.kt          # Release-gating <50 ms post-stop speed & stalled-stream retry tests
│               ├── AmrShareTest.kt                # AMR-NB/WB & binary-attachment share decode tests
│               ├── InstantTextBench.kt            # Release-to-text & upload-byte latency benchmark against fake server
│               ├── ShareBatchTest.kt              # Parallel 13-file shared cloud batch & Recents replay test
│               ├── ShareLanguageTest.kt           # Each share gets its own language answer, also while others are going
│               ├── ShareRecentsTest.kt            # Verifies Recents replay suppression & autoRemoveFromRecents cleanup
│               ├── SharedHistoryTest.kt           # Shared audio retention & History attachment test
│               ├── TranscriptClipboardTest.kt     # Focused/unfocused clipboard verification instrumentation test
│               └── TestRunner.kt                  # Disables PostHog before Application.onCreate
├── bench/                                         # Local latency benchmark harness (fake-server.mjs, run.sh, analyze.mjs, latency-baseline.md, latency-results.md)
├── docs/
│   ├── .assetsignore                              # Blocks *.md from static Wrangler deploys on nuchemweber.com
│   ├── index.html, privacy.html, style.css, main.js, *.svg, *.png  # Static site & icons
│   ├── a/index.html               # Browser fallback page for App Link access codes
│   ├── bus-guide/                 # This handover guide (7 files)
│   └── play-store/                # Launch checklist, declarations, listing, production app draft, assets
├── models/
│   ├── README.md                  # Silero VAD v6 provenance, SHA-256, and MIT license
│   └── silero-vad-v6.bin          # 1.2 MB Silero VAD v6 float32 weights (downloaded on demand by app)
├── scripts/
│   ├── release.sh                 # Tests, builds, speed-tests on emulator, signs, creates GitHub release
│   ├── play-bundle.sh             # Tests & builds upload-key-signed WordForWordPlay.aab
│   ├── render-privacy.py          # Converts PRIVACY.md -> docs/privacy.html
│   ├── play-graphics.py           # Generates store icon & feature graphic assets
│   ├── wfw_timing.py & test_wfw_timing.py  # PostHog dictation timing report & tests
│   └── wfw_router.mjs & test_wfw_router.mjs # OpenRouter Logs detail reader & tests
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
| `MainActivity` | `true` (`singleTop`) | `LAUNCHER`, App Link `https://nuchemweber.com/wordforword/a*`, deep link `wordforword://a/*` | Paged programmatic settings UI (`BackBar`), guided setup walkthrough (mic → accessibility → API key), Play subscription/usage display, access-link activation, update check, settings import/export. |
| `WhisperAccessibilityService` | `false` (`BIND_ACCESSIBILITY_SERVICE`) | Android Accessibility framework (+ debug-only broadcast `com.isaacweber.wordforword.DEBUG_DICTATE`) | Floating mic overlay, side cancel `✕` overlay, physical key shortcut listener, audio recording/streaming, Live transcription (Silero VAD pause-splitting & ElevenLabs Live), transcription dispatch, text injection & live drafting, retry state machine. |
| `ShareActivity` | `true` (`singleTask`, `autoRemoveFromRecents="true"`) | `ACTION_SEND` & `ACTION_SEND_MULTIPLE` for `audio/*`, `video/*`, `application/ogg`, `application/mp4`, `application/x-matroska`, `application/x-flac`, `application/amr`, `application/x-amr`, `application/octet-stream` | Decodes shared media in batches to 16 kHz mono PCM, splits into ~5 min quiet-cut chunks, sends all cloud files in parallel (4 codec slots, keeping pieces and paragraphs in share order; Yiddish PC files stay sequential, with optional speaker labels and whole-file `x-file-seconds`), runs behind the source app with notification-only progress (`ShareNotice` — no dialog until notification tapped; second share stays behind), ignores `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` so Recents never replays finished or in-progress shares, verifies clipboard copy (`TranscriptClipboard`), saves one History entry, attaches audio when `always_save_audio` is on, and queues Yiddish results to `WebAccount`. Must NOT be `excludeFromRecents`. |
| `HistoryActivity` | `false` | Launched from `MainActivity` or `ShareNotice` (`COPY_ENTRY`) | Lists saved transcriptions and failed/kept recordings; a long text ends its fourth line with an inline `… Show more` link (`ClickableSpan`) and shows `Show less` after its last word once opened; tapping verifies clipboard copy via `TranscriptClipboard` (with retry / Share-text dialog if unconfirmed); offers **Name speakers** on Yiddish speaker-labeled entries (`Speakers.remember`); observes `HistoryStore.audioReady` for async shared-audio saves; long-press to delete, Play/Save/Share audio via `FileProvider`. |
| `SubscribeActivity` (`SubscribeSheet.kt`) | `false` (`taskAffinity=""`, `excludeFromRecents="true"`) | Launched from `WhisperAccessibilityService` on out-of-time (`OUT_FREE`, `OUT_HOURS`) | Transparent host activity that displays `SubscribeSheet` over the active app without bringing `MainActivity` forward. |
| `InstallStatusReceiver` (`src/selfInstall/UpdateAction.kt`) | `false` | `PackageInstaller` commit callback (`selfInstall` flavor only) | Launches Android install confirmation dialog or reports failure toast. |

### 2.2 Cloudflare Worker Entry Points (`server/src/worker.ts` & `index.ts`)

| Endpoint / RPC | Auth Headers / Params | Purpose |
| --- | --- | --- |
| `POST /v1/register` | `X-Device-Id`, body `{integrity_token?, integrity_error?, model, android, app_version}` | Verifies Play Integrity token, deletes `failed_checks` row on pass, returns `{device_token}`. Logs failures to `failed_checks`. |
| `GET /v1/usage` | `X-Device-Id`, `X-Device-Token` (or `X-Access-Code`) | Returns `{used_seconds, free_seconds, month, subscribed, out, access, plan}`. Triggers lazy subscription refresh & daily top-up refund check. |
| `POST /v1/purchases` | `X-Device-Id`, `X-Device-Token`, body `{product_id, purchase_token}` | Verifies `monthly` or `extra_hours_4` with Google Play Publisher API and records in D1. Returns `{subscribed, out}`. |
| `HEAD /v1/transcriptions` | Public | Connection warm-up probe; returns `X-Accepts-Audio: ogg` (so clients stream raw Ogg instead of base64 JSON) and `X-Worker-At` (for clock-skew bounding). |
| `POST /v1/transcriptions` | `X-Device-Id`, `X-Device-Token` (or `X-Access-Code`), optional `X-Recording-Id`, JSON or raw `audio/ogg` (+ `X-Options`) | Caps body (<=32 MB), validates audio length, overlaps device-token verification with D1 plan loading, acquires idempotent upfront atomic hold (`claim`/`reserve`, one D1 round trip), proxies sanitized JSON body to OpenRouter (with per-attempt deadlines, model backups + language retry), returns OpenRouter JSON + `X-Model` + `X-Worker-*`/`X-OpenRouter-*` stage timing headers, reconciles hold in `ctx.waitUntil`. |
| `GET /.well-known/assetlinks.json` | Public (routed from `nuchemweber.com`) | Serves Android App Links JSON listing both Play App Signing SHA-256 keys (`BC:1E:...` and `D3:6A:...`) and the GitHub debug SHA-256. |
| `Yiddish.check(device, token, code?, take?, seconds?)` | Cloudflare Service Binding RPC | Authorizes Yiddish take (always requires valid `X-Device-Token` or grant) and optionally holds `2 * (ceil(seconds) + 1)` plan seconds in `yiddish_takes`. |
| `Yiddish.charge(device, seconds, code?, take?, job?)` | Cloudflare Service Binding RPC | Settles a held take (or direct-charges legacy callers) at `2x` weight, recording optional shared-file `job` ID. |
| `Yiddish.release(take)` | Cloudflare Service Binding RPC | Refunds an untyped take's hold once. |
| `Yiddish.refund(job)` | Cloudflare Service Binding RPC | Refunds a previously charged shared-file job that later failed on the model server. |

## 3. Module-by-Module Symbol Reference

### 3.1 Core Android Modules (`app/src/main/kotlin/com/kafkasl/phonewhisper/`)

| File | Key Symbols | Responsibility & Interactions |
| --- | --- | --- |
| `WhisperAccessibilityService.kt` | `instance`, `onStateChanged`, `capturingShortcut`, `PREF_LIVE`, `PREF_ELEVENLABS_KEY`, `applyShortcutSettings()`, `onKeyEvent()`, `applyVisibility()`, `placeCancel()`, `startRecording()`, `stopAndTranscribe()`, `transcribeApi()`, `transcribeYiddish()`, `elevenListener()`, `typeDraft()`, `handleTranscriptionResult()`, `injectText()`, `typeLikeKeyboard()`, `trySetText()`, `checkTextLanded()`, `isPlaceholder()`, `tryPaste()` | Core dictation state machine (`IDLE`, `RECORDING`, `TRANSCRIBING`, `RETRY`). Manages 4 `TYPE_ACCESSIBILITY_OVERLAY` windows (floating button + level bars + spinner, light-red side cancel `✕` during non-live recording, bottom drag-to-hide `✕` target, feedback pill). Passes the `CloudTranscription.warm()` probe into `CloudTranscription.begin(this, warm)`. Drives Live transcription (`PauseSplitter` ordered piece typing + `ElevenLabsLive` WebSocket + Android 13+ `typeDraft()` in-place partial updates), watches network return and saves successful Yiddish takes to `WebAccount`. Debug builds support `filesDir/fake-mic.pcm` as a mic substitute. Saves per-app positions in `button_positions`, keeps failed PCM for retry, and writes to `HistoryStore` via a single-threaded executor. |
| `MainActivity.kt` | `onCreate()`, `onResume()`, `onNewIntent()`, `page()`, `openPage()`, `maybeRunSetup()`, `showAccessibilityStep()`, `showAccessibilityDisclosure()`, `onPlanTap()`, `useAccessLink()`, `loadFreeMinutes()`, `pickCloudModel()`, `pickLanguage()`, `promptApiKey()`, `promptElevenLabsKey()`, `captureShortcut()`, `exportSettings()`, `importSettings()`, `exportHistory()`, `refresh()` | Programmatic paged settings UI (`BackBar` + `OnBackPressedCallback`). Forces `use_local = false` and `use_post_processing = false` on startup. Main page hides `Status` once setup is complete and links to in-place pages (`Transcription settings`—including Yiddish-only `Speaker labels` and `Save to yiddishvoicetotext.com` sign-in/sign-out/delete-account rows, `Mic button`, `Permissions`, `Keyboard shortcuts`, `Privacy`, `Export and import`—including `HistoryExport` ZIP export) plus `History` and `Subscribe`/`Your hours`. Drives setup wizard, Silero VAD weight download when enabling Live transcription, `WebAccount.flush()`, `Billing.sync()`, `Updater.checkForUpdate()`, and `FreeMinutes.usage()`. |
| `BackBar.kt` | `BackBar.make()` | Shared top navigation bar (back arrow + page title) rendered at the top of every in-place settings page in `MainActivity` and in `HistoryActivity`. |
| `SileroVad.kt` | `Weights`, `FRAME`, `FILE_NAME`, `downloaded()`, `weights()`, `download()`, `probability()` | Pure-Kotlin Silero VAD v6 neural network (STFT + 4 Conv1d layers + LSTM + output head, matching `onnxruntime` to `1e-6` with no native runtime). Downloads 1.2 MB `models/silero-vad-v6.bin` on demand from GitHub `main` with SHA-256 verification into `filesDir/silero-vad-v6.bin`. |
| `SpeechGate.kt` | `Event` (`Audio`, `Commit`), `feed()`, `finish()` | Frame-level (32 ms / 512-sample) speech gate driven by `SileroVad.probability`. Drops silence outside the 400 ms `PAD_MS` pre/post-roll, ignores <250 ms clicks/coughs (`MIN_SPEECH_MS`), and emits `Commit` after 500 ms pauses (`PAUSE_MS`). |
| `PauseSplitter.kt` | `FRAME_SAMPLES`, `PAUSE_MS`, `PAD_MS`, `MIN_SPEECH_MS`, `carryOn()`, `feed()`, `finish()` | Collects `SpeechGate` output into pause-delimited PCM chunks for OpenRouter Live transcription. `carryOn()` lowercases the opening word of a chunk when the previous piece did not end with `.`, `?`, `!`, or `…` (preserving `"I"`/`"I'..."` and all-caps words). |
| `ElevenLabsLive.kt` | `MODEL`, `HISTORY_MODEL`, `Listener`, `languageCode()`, `start()`, `audio()`, `finish()`, `cancel()` | WebSocket client for ElevenLabs Scribe v3 Live (`wss://api.elevenlabs.io/v1/speech-to-text/realtime?model_id=scribe_v3_live&audio_format=pcm_16000&commit_strategy=vad`) using the user's own `xi-api-key` and ElevenLabs' defaults (all mic PCM streamed immediately). Emits `onPartial`, `onText` (with segment PCM for History), `onFailure`, and `onDone`; commits unfinished speech on `finish()` with a 70 s answer timeout. |
| `CloudTranscription.kt` | `Take`, `ready()`, `warm()`, `begin()`, `send()`, `run()`, `trackFailure()`, `Outcome` | Orchestrates cloud transcription for both dictation and `ShareActivity`. `warm()` returns an `UploadTiming?` probe passed into `begin(context, warm)` → `Take(context, warm)` → `TranscriberClient.Upload(target, warm)`. `Take` trims >1 s quiet stretches with Silero VAD (`SpeechGate`, 800 ms pad), compresses via `OggOpus.Stream` (bounded 5 s queue), and streams the chunked upload while recording with a UUID `X-Recording-Id` (falling back to buffered whole-file retry on stalled streams, post-header body `IOException`s, 411, or stale raw-Ogg, and WAV on Ogg HTTP 400). Handles `device_unverified` re-registration, `OUT_CODES` `Billing.sync()` retry once, and client-side backup model when using own API key. |
| `TranscriberClient.kt` | `client`, `fullResponseClient`, `uploadClient()`, `Upload`, `DEFAULT_MODEL`, `CLOUD_MODELS`, `LANGUAGES`, `languagesFor()`, `languageCode()`, `shouldTryAnotherModel()`, `fallbackFor()`, `buildBody()`, `buildBodyJson()`, `parseResponse()`, `warm()`, `transcribe()`, `checkKey()`, `serverError()`, `httpError()` | Two OkHttp clients sharing one `connectionPool`: `client` (`OkHttpClient()` defaults—standard pool, timeouts, and connection recovery) handles `warm()` (`HEAD`) and initial streamed server dictation uploads; `fullResponseClient` (`readTimeout = 70 s`, `maxRequestsPerHost = 32`) handles final/buffered uploads, parallel shared batches, and direct own-key calls without queuing mic requests behind shared batches. `uploadClient(base, warm)` bypasses an unanswered warm-up on a reused HTTP/2 socket (`warm.waitingOnReusedHttp2`) via a fresh zero-idle `ConnectionPool` so audio never stalls behind it. `Upload` streams chunked request bodies while recording (raw `audio/ogg` + `X-Options` when `HEAD` returns `X-Accepts-Audio: ogg`, else chunked base64 JSON). `send()` catches post-header `response.body.string()` `IOException`s and routes them to `onFailure` so stalled streamed uploads retry buffered with the same `X-Recording-Id`. Maps language codes per model, adds provider-specific verbatim switches, retries language-rejected 400/422 as `"auto"`, attaches `UploadTiming` listener. |
| `FreeMinutes.kt` | `available`, `inUse()`, `deviceId()`, `deviceToken()`, `identify()`, `registerSoon()`, `register()`, `usage()`, `usageNow()`, `subscribed()`, `out()`, `noTimeLeft()`, `outMessage()`, `remember()`, `OUT_FREE`, `OUT_HOURS`, `OUT_GIVEN`, `OUT_CODES` | Manages Play build server identity, Play Integrity registration (permanent failures set `@Volatile refused` once per process start; transient Play/network errors `-3`, `-12`, `-18`, `-100`, `timeout`, `error:*` stay retryable, while failure reporting to `/v1/register` runs at most once per process via `reportedFailure`), `/v1/usage` polling (retries once on 403 `device_unverified`), and cached local subscription/out-of-time state. Clears stored `Access` code if server returns `"access": null`. |
| `Access.kt` | `LINK`, `codeIn()`, `code()`, `who()`, `clear()`, `normalize()`, `useCode()` | Parses `https://nuchemweber.com/wordforword/a/?c=<code>` and `wordforword://a/<code>`, validates 12-char alphanumeric codes against `GET /v1/usage`, and persists `access_code` / `access_who`. |
| `YiddishServer.kt` | `available()`, `enabled()`, `needsConsent()`, `DISCLOSURE`, `installId()`, `warm()`, `isOff()`, `transcribe()`, `transcribeJob()` | Talks to `yiddishtry` Worker (180 s read timeout). Dictation sends WAV to `/api/transcribe` while pinging `/api/warm` with `FreeMinutes.identify` headers every 10 s (`WARM_EVERY_MS`) to warm Modal fallback. Shared files use async `/api/job` + 3 s `/api/job/status` polling to avoid Cloudflare's 125 s timeout, sending `x-file-seconds` (whole shared file length so >3 min files route their short last piece to cloud too) and optional `x-speakers` for speaker labels. |
| `Speakers.kt` | `PREF`, `JOIN`, `MATCH`, `enabled()`, `Piece`, `parse()`, `alike()`, `pair()`, `Share`, `Voice`, `voices()`, `remember()`, `names()`, `Labels` | Opt-in speaker labeling for shared Yiddish files (`0.9.52`). Parses word-level speaker IDs and 256-dim voice centers from `yiddishtry` job answers, joins speakers across 5-minute pieces and multi-file shares at cosine similarity `>= 0.8` (`JOIN`), and auto-names speakers from local `filesDir/voices.json` at `>= 0.9` (`MATCH`) using names saved in History (**Name speakers**). Voice prints stay strictly on-device. |
| `WebAccount.kt` | `SITE`, `email()`, `signedIn()`, `signIn()`, `signOut()`, `save()`, `flush()`, `watchNetwork()` | Optional Google Sign-In via Android Credential Manager (`GetGoogleIdOption`, no browser) shown only when Yiddish is selected (`0.9.53`). Exchanges the Google ID token at `yiddishvoicetotext.com/api/app/google` for a save-only token kept in private `web_account` prefs, queues finished Yiddish takes (mic + share) in `filesDir/web_account_queue.json`, and flushes them to `/api/app/texts` on app open, service start, next take, and network return (`ACCESS_NETWORK_STATE`). |
| `OggOpus.kt` | `encode(wav)`, `encodeFiles(files, destination)`, `Stream.start()`, `Stream.write()`, `Stream.finish()`, `Stream.cancel()` | Android 10+ (`SDK_INT >= 29`) 24 kbps Opus encoder using `MediaCodec` + `OggWriter`. `encode()` uses async `MediaCodec.Callback` and one encoder slot per CPU core for shared files (`0.9.50`), and `encodeFiles()` packs multi-file shared PCM for `HistoryStore.attachSharedAudio()` (`0.9.47`). `Stream` for live dictation stays synchronous on `"opus-stream"` via `LinkedBlockingQueue` so `finish()` takes `<50 ms`. |
| `OggWriter.kt` | `write(packets, preSkip, inputRate, channels)`, `samples48k(packet)`, `crc(data)` | Pure-Kotlin RFC 7845 Ogg container writer with RFC 6716 packet sample calculation and Ogg CRC-32 (`0x04c11db7`). Built because MAI-Transcribe 2 rejected Android's native `MediaMuxer` Ogg output. |
| `WavWriter.kt` | `header(pcmBytes, ...)`, `encode(pcm, sampleRate, channels, bitsPerSample)` | Builds/prepends standard 44-byte RIFF/WAVE PCM header (16 kHz, 16-bit mono default); `header()` also streams multi-file WAV fallbacks on Android <10. |
| `AudioDecoder.kt` | `AudioDecoder.decode()`, `MonoResampler` (`add`, `flush`), `AudioSplitter.pieceSize()`, `AudioSplitter.quietest()` | Decodes any Android-playable audio/video track via `MediaExtractor` + `MediaCodec` directly to a temp 16 kHz mono PCM file. Packs multiple codec frames into each `MediaCodec` input buffer (AMR-NB/AAC), validated against track duration with a one-frame fallback if a decoder rejects batches or drops audio; Ogg Opus input stays unbatched (`0.9.50`). `MonoResampler` buffers output bytes with explicit `flush()`. `AudioSplitter` cuts long files into ~5 min (`PIECE`) chunks at the lowest-energy 200 ms frame in the final 30 s (`SEARCH`), keeping requests well below OpenRouter's 25 MB limit. |
| `ShareActivity.kt` | `onCreate()`, `onNewIntent()`, `shared()`, `decode()`, `send()`, `sendCloud()`, `finishWith()`, `fail()` | Handles `ACTION_SEND` and `ACTION_SEND_MULTIPLE` media intents (including AMR binary attachments). Ignores `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` in `shared()` (both on creation and `onNewIntent`) alongside `android:autoRemoveFromRecents="true"` so Recents never replays finished or in-progress shares (`0.9.56`). Prompts for Yiddish (with Cancel + fading `"Submitted"` message before moving behind, plus Play consent if needed). Decodes and sends all shared cloud files in parallel (4 codec slots, keeping pieces and paragraphs in share order; one failure question per batch; Yiddish PC files stay sequential, sending `x-file-seconds` and optional `Speakers.Share` labels). When notifications + accessibility service run, progress stays in `ShareNotice` only—no progress box is created unless the notification is tapped, and a second share sends the screen back behind. Verifies clipboard copy (`TranscriptClipboard`), saves one `HistoryStore` entry, attaches shared audio asynchronously when `always_save_audio` is on, and queues finished Yiddish shares to `WebAccount.save()`. |
| `ShareNotice.kt` | `progress()`, `done()`, `problem()`, `cancelProgress()` | Ongoing notification showing elapsed timer and multi-file/chunk progress while `ShareActivity` transcribes in the background; no Stop action on the notification (`0.9.55`), Stop is in the progress box opened by tapping it. `done()` reports copy failures in the title and attaches a `Copy` action opening `HistoryActivity` with `COPY_ENTRY` for a focused verified copy (`0.9.47`). |
| `TranscriptClipboard.kt` | `Result` (`VERIFIED`, `UNVERIFIED`, `LOCKED`, `FAILED`), `copy()`, `write()` | Writes transcript to `ClipboardManager` and verifies by reading back `primaryClip` when the window is focused (retrying once within the same tap; never retrying unfocused background writes on Android 10+ so it cannot overwrite later copies). |
| `HistoryStore.kt` | `Entry`, `audioReady`, `add()`, `addWithAudio()`, `attachSharedAudio()`, `update()`, `all()`, `delete()`, `clear()`, `audioFile()`, `alwaysSaveAudio()` | Synchronized JSON + audio file persistence in `filesDir/history.json` (including optional `Speakers.Labels`) and `filesDir/audio/`. Encodes kept PCM to Ogg Opus (or WAV on Android <10). `attachSharedAudio()` compresses and attaches shared PCM off the main thread without resurrecting deleted entries, notifying `audioReady`. Auto-prunes entries older than 24 h unless `keep_history_forever` is set. |
| `HistoryExport.kt` | `FORMAT`, `Counts`, `Cancelled`, `write()`, `opener()`, `fileName()` | Streams all retained History entries (oldest first) into a single user-picked ZIP (`NNNN_<date>_<time>.txt` + original `.ogg`/`.wav` bytes + `index.json` + UTF-8 `index.csv` with SHA-256 and audio status) on a background thread with cancellation (`0.9.40`). |
| `HistoryActivity.kt` | `COPY_ENTRY`, `render()`, `copyTranscript()`, `togglePlay()`, `share()` | Displays history list with `BackBar` header, 4-line folding (`… Show more` / `Show less`), `Keep history forever` & `Always save audio` toggles, Clear all, verified clipboard copy (`TranscriptClipboard`, with Try-again / Share-text fallback dialog and `COPY_ENTRY` focus handler), **Name speakers** dialog for Yiddish speaker-labeled entries (`Speakers.remember`), `HistoryStore.audioReady` observer, inline `MediaPlayer` playback, SAF document Save, and `FileProvider` Share. |
| `SubscribeSheet.kt` | `SubscribeSheet.offers()`, `SubscribeSheet.offer()`, `SubscribeSheet.show()`, `SubscribeActivity` | Bottom-sheet purchase prompt for Play build out-of-time states (`OUT_FREE`, `OUT_HOURS`). Launches `Billing.subscribe` or `Billing.buyHours` directly; falls back to feedback bubble if Android blocks background activity launch after 1.5 s. |
| `Shortcut.kt` | `Shortcut` (pref helpers + `keyName`, `describe`), `ShortcutMatcher` (`onDown`, `holdElapsed`, `onUp`, `blocks`) | Physical keyboard/keypad shortcut matcher supporting multi-key chords, configurable hold duration, optional single-key consumption (`blockKey`), flip-phone bounce filter (`BOUNCE_MS = 300`), and double-trigger guard (`REFIRE_MS = 1000`). |
| `BackgroundSettings.kt` | `Vendor`, `Step`, `vendor()`, `steps()`, `open()` | OEM battery/autostart guidance (`dontkillmyapp`-style) for Xiaomi, Samsung, Huawei, Honor, OPPO/OnePlus/realme, vivo/iQOO, ASUS, Meizu, Transsion, and stock Android, with fallback to App Info. |
| `SettingsBackup.kt` | `export()`, `parse()`, `apply()`, `THIS_PHONE` | Typed JSON backup/restore of `phonewhisper` SharedPreferences while preserving device-bound keys (`device_token`, `acc_disclosure_agreed`, `yiddish_training_consent`, `yiddish_install`). |
| `Analytics.kt` | `Analytics.init()`, `enabled()`, `setEnabled()`, `track()`, `WordForWordApp` | PostHog wrapper (`sessionReplay = false`, `captureDeepLinks = false`), registers `flavor` and `debug_build` super-properties. |
| `UploadTiming.kt` | `UploadTiming` (`OkHttp.EventListener`), `waitingOnReusedHttp2` | Captures DNS, connect, connection reuse, send, TTFB wait, Worker/OpenRouter headers, and byte counts per upload into PostHog `warm_timing` / `upload_timing`. Tracks `@Volatile waitingOnReusedHttp2` on reused HTTP/2 `head` warm-up probes (cleared on response headers or completion) so `TranscriberClient.uploadClient()` can bypass an unanswered reused HTTP/2 socket. |
| `Updater.kt` | `checkForUpdate()`, `parseRelease()`, `isNewer()`, `Release` | Checks GitHub `/releases/latest` for `BuildConfig.APK_NAME` (`browser` and `selfInstall` only). |
| `LevelBarsView.kt` | `setLevel()`, `start()`, `stop()`, `onDraw()` | Custom animated 5-bar voice-level visualizer rendered inside the floating mic button during recording. |

### 3.2 Flavor-Specific Implementations

| Flavor Source Set | Files | Behavior |
| --- | --- | --- |
| `app/src/play/` | `Billing.kt`, `Integrity.kt`, `UpdateAction.kt` | Real Play Billing 9.1.0 (`subscribe`, `buyHours`, `manage`, `sync`, `register` → `/v1/purchases` with 403 `device_unverified` retry + acknowledge/consume, `launchBillingFlow` error check, `ITEM_ALREADY_OWNED` sync verification); real Play Integrity Standard token fetch; no-op `UpdateAction`. |
| `app/src/github/` (wired to `browser` + `selfInstall`) | `Billing.kt`, `Integrity.kt` | Stand-in `Billing` (`available = false`; `sync` only refreshes `/v1/usage` for access codes); stand-in `Integrity` (always returns `null`). |
| `app/src/browser/` | `UpdateAction.kt` | Opens GitHub release APK URL via `ACTION_VIEW` in the browser (avoids `REQUEST_INSTALL_PACKAGES` and Play Protect warnings). |
| `app/src/selfInstall/` | `UpdateAction.kt`, `AndroidManifest.xml` | Downloads APK to `cacheDir/update.apk` and installs via `PackageInstaller` + `InstallStatusReceiver`. Declares `REQUEST_INSTALL_PACKAGES`. |
| `app/src/debug/` | `AndroidManifest.xml`, `res/xml/network_security_config.xml` | Allows cleartext HTTP to `localhost` and `127.0.0.1` for `AfterStopSpeedTest` and `adb reverse` local Worker testing. |

### 3.3 Legacy Upstream Files (Present in Repo, Disabled at Runtime)

Inherited from `kafkasl/phone-whisper` and kept in-tree but hidden/forced off by `MainActivity.kt` (`use_local = false`, `use_post_processing = false`):
- `LocalTranscriber.kt`, `ModelDownloader.kt`, `PostProcessor.kt`, and `app/src/main/kotlin/com/k2fsa/sherpa/onnx/*` (`OfflineRecognizer.kt`, `OfflineStream.kt`, `FeatureConfig.kt`, `HomophoneReplacerConfig.kt`, `QnnConfig.kt`). No native `.so` Sherpa-ONNX binaries are shipped in the APK.

### 3.4 Cloudflare Worker Modules (`server/src/`)

| File | Key Exported Symbols | Responsibility |
| --- | --- | --- |
| `worker.ts` | `class Yiddish extends WorkerEntrypoint<Env>`, `default` | Production Cloudflare entry point exposing HTTP handler + `Yiddish` RPC (`check`, `charge`, `release`, `refund`). Separated from `index.ts` so unit tests run in Node without `cloudflare:workers`. |
| `index.ts` | `handle()`, `audioLength()`, `audioSeconds()`, `planSeconds()`, `forwardedBody()`, `accessCode()`, `subscribed()`, `recheckDue()`, `refreshed()`, `takeBackRefunds()`, `choices()`, `choose()`, `integrityProblem()`, `deviceToken()`, `tryAnother()`, `yiddishCheck()`, `yiddishCharge()`, `yiddishRelease()`, `yiddishRefund()`, `ASSET_LINKS`, `RECORDING_RUNS_MS`, `TAKE_RUNS_MS`, `YIDDISH_WEIGHT` | Complete HTTP API & business logic: optional rate limiting, Play Integrity decoding + HMAC issuance, parallel device-token check & D1 account load, subscription/refund reconciliation (`/v1/purchases` rejects unverified `grantOnly` devices), dual Play signing keys + debug key in `ASSET_LINKS`, strict audio duration & S/PDIF inspection, one-round-trip upfront hold reservation, OpenRouter forwarding with per-attempt deadlines + model fallback + language retry, `X-Worker-*`/`X-OpenRouter-*` stage timing headers, `ctx.waitUntil` settlement, and Yiddish RPC handlers. |
| `store.ts` | `d1Store()`, `usagePeriod()`, `DEFAULT_MODELS`, `noTable()`, `Store` interface | All SQLite/D1 persistence. Uses single-round-trip `db.batch()` transactions for idempotent/atomic hold reservation (`claim`, `claimed`, `reserve`, `holdTake`), settlement (`settle`, `settleTake`, `releaseTake`, `refundJob`), orphan hold expiration (`expire`, skipping balance updates when no abandoned holds exist), atomic top-up crediting (`addTopup`), and FIFO top-up refund clawback (`takeBackTopups`). |
| `google.ts` | `PACKAGE`, `GOOGLE_TIMEOUT_MS`, `VOIDED_WINDOW_MS`, `verify()`, `productState()`, `voidedPurchases()`, `decodeIntegrity()` | Pure Web Crypto (`RSASSA-PKCS1-v1_5` SHA-256) Google OAuth2 service account token minting (cached per scope in Worker memory) + Android Publisher v3 and Play Integrity REST calls with `GOOGLE_TIMEOUT_MS` (10 s) `AbortSignal.timeout` (treats HTTP 401/403/408/429/5xx as transient errors). |

### 3.5 Test Suites

- **Android JVM unit tests (`app/src/test/`):** `AudioSplitterTest`, `ElevenLabsLiveTest` (opt-in live integration test when `ELEVENLABS_KEY_FILE` is set), `FastFallbackTest` (also verifies OkHttp defaults on `TranscriberClient.client`, shared pool + `70 s` read timeout on `fullResponseClient`, and bypassing unanswered reused HTTP/2 warm-ups), `HistoryExportTest`, `ModelDownloaderTest`, `MonoResamplerTest`, `OggWriterTest`, `PauseSplitterTest`, `PostProcessorTest`, `SettingsBackupTest`, `ShortcutMatcherTest`, `SileroVadTest` (checks pure-Kotlin VAD against `silero-expected.txt` onnxruntime output), `SpeakersTest`, `SpeechGateTest`, `TranscriberClientTest`, `TranscriptClipboardUnitTest`, `UpdaterTest`, `WavWriterTest`.
- **Android instrumented tests (`app/src/androidTest/`):** `AfterStopSpeedTest` (release gate: warm post-stop Ogg finish `<50 ms`, stop-to-first-upload-byte `<50 ms`, and `stalledStreamRetriesIntactWithTheSameRecordingId` on `speech15s.pcm` against local `FakeServer`), `AmrShareTest`, `InstantTextBench`, `ShareBatchTest` (13 parallel cloud files against a barrier fake server, including mid-batch `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` replay check), `ShareRecentsTest` (`restoredShareClosesEvenWithoutSavedState` and `finishedShareLeavesRecentsAndSameFileCanBeSharedAgain`), `SharedHistoryTest`, and `TranscriptClipboardTest`, using `TestRunner` (disables PostHog).
- **Server tests (`server/test/`):** `index.test.ts` (unit tests against in-memory store & Node SQLite D1 shim), `local.test.ts` (adversarial burst, spoofing, refund, hangup, and hold-expiry tests against real bundled Worker in Miniflare via `local-run.ts`), and `yiddish-e2e.test.ts` (opt-in cross-repo E2E test with real `yiddishtry` Worker + Python stand-in model servers).
