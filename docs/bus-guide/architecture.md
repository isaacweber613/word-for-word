# System Architecture & Diagrams

## 1. System Topology & Deployment

Word for Word spans three flavors of one Android codebase, two Cloudflare Workers in this repo (`word-for-word` API and `word-for-word-site` static assets), one Cloudflare D1 database, and an external Yiddish transcription Worker (`yiddishtry`) that communicates with `word-for-word` over a Cloudflare Service Binding RPC (`Yiddish` entrypoint).

```mermaid
flowchart TD
    subgraph Phone["Android Device (Android 6+, minSdk 23, arm64-v8a)"]
        App["Word for Word App\nMainActivity (paged settings) / HistoryActivity / ShareActivity / SubscribeActivity"]
        Svc["WhisperAccessibilityService\nFloating Mic + Cancel X + Key Shortcut + AudioRecord\nOggOpus.Stream / SileroVad + PauseSplitter / ElevenLabsLive"]
        Local["Private App Storage\nSharedPreferences (+ web_account) + filesDir/history.json\nfilesDir/voices.json + web_account_queue.json + recording/ + audio/ + silero-vad-v6.bin"]
        App <--> Local
        Svc <--> Local
    end

    subgraph Flavors["Build Flavors"]
        Play["play (.aab)\nFree minutes + Play Billing + Play Integrity\nNo self-updater"]
        Browser["browser (WordForWord.apk)\nOwn API key or Access Link\nOpens GitHub APK in browser"]
        Self["selfInstall (WordForWordSelfUpdate.apk)\nOwn API key or Access Link\nPackageInstaller self-updater"]
    end

    Flavors -.-> Phone

    subgraph CF["Cloudflare Edge"]
        ApiWorker["Worker: word-for-word\nserver/src/worker.ts & index.ts\nHTTP /v1/* + assetlinks.json + RPC Yiddish"]
        D1[("Cloudflare D1\nword-for-word\n12 SQLite tables")]
        SiteWorker["Worker: word-for-word-site\nsite/wrangler.jsonc\nServes docs/ at /wordforword*"]
        YiddishWorker["External Worker: yiddishtry\nSeparate repo\nCalls word-for-word via WFW RPC"]
        ApiWorker <--> D1
        YiddishWorker <-->|"Service Binding RPC\ncheck / charge / release / refund"| ApiWorker
    end

    subgraph External["External Services"]
        OpenRouter["OpenRouter Speech API\n/api/v1/audio/transcriptions"]
        ElevenLabs["ElevenLabs Realtime STT\nwss://.../speech-to-text/realtime\n(Own key only)"]
        GooglePlay["Google Play APIs\nPlay Integrity + Android Publisher v3"]
        PostHog["PostHog Analytics\nAnonymous counts only"]
        YiddishHost["Yiddish Model Backends\nDeveloper PC + Modal cloud fallback"]
        AdminSite["Website & Admin (External)\nyiddishvoicetotext.com\nReads/writes D1 models, grants, failed_checks;\noptional Yiddish text history sync"]
        GitHub["GitHub Releases, Raw Models & Pages\nAPKs + silero-vad-v6.bin + privacy policy"]
    end

    Svc -->|"Own OpenRouter key\nDirect HTTPS"| OpenRouter
    Svc -->|"Live + own ElevenLabs key\nDirect WebSocket (16 kHz PCM)"| ElevenLabs
    Svc -->|"Play build (no key) or Access Code\nHTTPS /v1/transcriptions"| ApiWorker
    App -->|"Usage / Purchases / Register\nHTTPS /v1/*"| ApiWorker
    Svc -->|"Yiddish hold / shortcut (WAV)\nHTTPS /api/transcribe & /api/warm"| YiddishWorker
    App -->|"Shared Yiddish file\nHTTPS /api/job & /api/job/status"| YiddishWorker
    App -->|"Optional Google Sign-In\nYiddish text history sync"| AdminSite
    App -->|"Update check & on-demand Silero VAD weights"| GitHub
    Phone -->|"Optional anonymous telemetry"| PostHog

    ApiWorker -->|"Proxied audio + model selection"| OpenRouter
    ApiWorker -->|"Verify subscriptions, top-ups,\nvoided purchases & Play Integrity"| GooglePlay
    YiddishWorker --> YiddishHost
    AdminSite <--> D1
```

## 2. Core Dictation, Hold & Text Insertion Flow

This sequence shows the critical path for a standard cloud dictation through Word for Word's server (the Play build with no user API key, or any build using an access link). `CloudTranscription.warm()` fires a `HEAD /v1/transcriptions` probe and returns its `UploadTiming` to `CloudTranscription.begin(context, warm)`. `CloudTranscription.Take` trims long (>1 s) quiet stretches with Silero VAD (`SpeechGate`), compresses via `OggOpus.Stream`, and streams the upload *while recording* starting with the first Ogg page (raw `audio/ogg` + `X-Options` when `HEAD /v1/transcriptions` advertises `X-Accepts-Audio: ogg`, else chunked base64 JSON). Streamed server uploads use OkHttp's default client (`TranscriberClient.client`: standard pool, timeouts, and connection recovery); if the `HEAD` warm-up is still waiting for headers on a reused HTTP/2 socket when the first page is ready (`UploadTiming.waitingOnReusedHttp2`), `TranscriberClient.uploadClient()` bypasses it with a fresh non-retaining connection pool so audio cannot stall behind an unresponsive reused socket. Buffered/final uploads, shared batches, and direct own-key calls share the same connection pool via `TranscriberClient.fullResponseClient` (`readTimeout = 70 s`, `maxRequestsPerHost = 32`). Each recording sends a UUID `X-Recording-Id` so stalled streamed uploads (including post-header response-body `IOException`s) and 411/stale raw-Ogg retries hold and count once. On the Worker, token verification overlaps D1 plan loading, holds reserve in one D1 round trip, OpenRouter attempts enforce per-model deadlines so a slow primary falls through to backups, and responses emit stage timing headers (`X-Worker-*`, `X-OpenRouter-*`). A side cancel `✕` overlay lets the user discard standard takes mid-recording (feedback pill shows 0.5 s).

```mermaid
sequenceDiagram
    actor User
    participant Svc as WhisperAccessibilityService
    participant Enc as SpeechGate + OggOpus.Stream
    participant Client as CloudTranscription.Take / Upload
    participant Worker as Cloudflare Worker (word-for-word)
    participant D1 as Cloudflare D1
    participant OR as OpenRouter STT

    User->>Svc: Tap floating mic (or physical shortcut)
    Svc->>Svc: Start AudioRecord (16 kHz, 16-bit mono PCM)
    Svc->>Client: CloudTranscription.warm() -> HEAD /v1/transcriptions (reads X-Accepts-Audio: ogg; tracks reused H2)
    Svc->>Enc: CloudTranscription.Take(warm) starts SpeechGate + OggOpus.Stream (Android 10+)
    loop While speaking
        Svc->>Enc: Feed PCM -> trim >1s pauses (800ms pad) -> Opus pages (5s bounded queue)
        Enc->>Client: Stream Ogg pages live via chunked POST /v1/transcriptions (X-Recording-Id, X-Options; bypasses stuck H2 warm-up)
    end

    User->>Svc: Tap mic again (stop)
    Svc->>Enc: Finish final Ogg page & close request stream (<50 ms)
    Note over Client,Worker: On stalled stream, post-header body IOException, 411, or stale raw-Ogg, retry buffered whole-file with same X-Recording-Id

    Worker->>Worker: Cap body (<=32 MB), parse audio/ogg or base64 JSON & measure audioLength()
    Worker->>D1: store.account() -> expire stale holds (>100s / >210s) & load usage/grant/sub/credit/models
    Worker->>Worker: Verify X-Device-Token (HMAC) or valid grant
    Worker->>D1: store.claim / reserve(hold, limit, X-Recording-Id) -> atomic upsert + recording_holds
    alt Out of time (402)
        Worker-->>Client: 402 (free_minutes_used / hours_used / given_hours_used)
        Client->>Client: Billing.sync() retry once; else failWithRetry + SubscribeSheet
    else Hold acquired
        loop Main model, then up to 2 backups on 404/408/429/5xx
            Worker->>OR: POST /api/v1/audio/transcriptions (forwardedBody allowlist only)
            OR-->>Worker: JSON transcript + usage.seconds + usage.cost
        end
        Worker->>Worker: ctx.waitUntil(store.settle(hold, planSeconds))
        Worker-->>Client: 200 JSON + X-Model + X-Worker-*/X-OpenRouter-* timing headers
        par Async settlement
            Worker->>D1: Reconcile charged - held & mark recording_holds settled (kept while a retry may come, if named)
        end
        Client-->>Svc: Outcome(text, model)
        Svc->>Svc: Save to HistoryStore (single-thread executor)
        alt Android 13+ with currentInputConnection
            Svc->>User: inputMethod.currentInputConnection.commitText() (no read-back)
        else Older Android or no IME connection
            Svc->>User: ACTION_SET_TEXT -> immediate checkTextLanded()
            opt Text dropped by target app
                Svc->>User: Copy to clipboard + "Couldn't type here"
            end
        end
    end
```

### 2.1 Live Transcription Modes (`type_while_talking`, off by default)

When **Live transcription** is enabled (Transcription settings), the cancel `✕` is hidden (already-typed text cannot be undone) and cloud takes use one of two live paths instead of waiting for stop:

1. **OpenRouter pause-splitting (default when no ElevenLabs key is set):**
   - `SileroVad` + `SpeechGate` classify 32 ms (512-sample) 16 kHz frames on-device (400 ms quiet padding around speech, ≥250 ms minimum speech, 500 ms pause cut; pure silence is never uploaded).
   - `PauseSplitter` emits each finished speech chunk to `CloudTranscription.run()` while recording continues. Returned pieces are typed strictly in order (`pieceAnswers`), with `PauseSplitter.carryOn()` lowercasing a chunk's initial word when the previous piece did not end a sentence (preserving `"I"`/`"I'..."` and all-caps words). Yiddish takes are never split.
2. **ElevenLabs Scribe v3 Live (when the user sets their own `elevenlabs_key`):**
   - `ElevenLabsLive` opens a direct WebSocket (`wss://api.elevenlabs.io/v1/speech-to-text/realtime`, `model_id=scribe_v3_live`, `audio_format=pcm_16000`, `commit_strategy=vad`) using ElevenLabs' own defaults and streams every mic read immediately (including silence; billed directly to the user's ElevenLabs account, never proxied through `server/`).
   - On Android 13+, `WhisperAccessibilityService.typeDraft()` types `partial_transcript` guesses immediately via `currentInputConnection` (deleting and retyping only the changed suffix) and replaces them with each `committed_transcript`; if the user moves the cursor or edits (`draftOk = false`), live drafting pauses for that stretch and falls back to `injectText()` on commit. Older Android builds inject each `committed_transcript`. On stop, unfinished speech is committed with 10 ms of silence; disconnects or API errors stop the take and save unfinished audio to `HistoryStore`.

## 3. Billing Buckets & Plan-Second Accounting

```mermaid
flowchart LR
    Req["Incoming Recording or Yiddish Take"] --> Check1{"Valid Access Code\nor Device Grant\nwith time left?"}
    Check1 -- Yes --> B1["1. grant (grant_usage)\nPaid models, $0.15/hr base\nStands in for Play Integrity"]
    Check1 -- No --> Auth{"Valid HMAC\nX-Device-Token?"}
    Auth -- No --> Deny["403 / 426 device_unverified"]
    Auth -- Yes --> Check2{"Free minutes left?\n(< 1800 plan sec/mo)"}
    Check2 -- Yes --> B2["2. free (usage)\n$0.10/hr base\n(Subscribers still get paid models)"]
    Check2 -- No --> Check3{"Subscribed AND\nsub used < 36,000 s?"}
    Check3 -- Yes --> B3["3. sub (subscription_usage)\n10 hr/paid month, $0.15/hr base"]
    Check3 -- No --> Check4{"Subscribed AND\ncredit > 0?"}
    Check4 -- Yes --> B4["4. credit (credit)\n4 hr top-ups, never expire,\nusable only while subscribed"]
    Check4 -- No --> Out["402 Out of time\nfree_minutes_used / hours_used / given_hours_used"]
```

- **Plan seconds formula (`server/src/index.ts:planSeconds`):**
  `max(audioSeconds, usage.cost / base * 3600)` where `base` is `$0.10/hr` for `free` and `$0.15/hr` for `grant`/`sub`/`credit`. Models at or under the base rate count 1:1; pricier models consume plan seconds proportionally faster.
- **Yiddish weighting (`YIDDISH_WEIGHT = 2`):** Every second of Yiddish audio counts for 2 plan seconds across whichever bucket pays.

## 4. Data Model & Storage

### 4.1 Cloudflare D1 Database (`server/schema.sql`)

All 12 tables live in D1 database `word-for-word`:

| Table | Primary Key / Indexes | Purpose |
| --- | --- | --- |
| `usage` | `(device, month)` | Monthly UTC (`"YYYY-MM"`) free plan seconds used per hashed device ID. |
| `models` | `tier` (`"free"` \| `"paid"`) | JSON array `[{"id": "...", "per_hour": 0.1}, ...]` of primary + backup OpenRouter models. Managed via external Admin UI; defaults to `DEFAULT_MODELS` in `store.ts`. |
| `subscriptions` | `token` | Google Play subscription purchase tokens with `product`, `expiry` (ms), `state` (`ACTIVE`, `IN_GRACE_PERIOD`, `ON_HOLD`, `PAUSED`, `CANCELED`, `EXPIRED`, `PENDING`, `GONE`), `checked` (ms), and `period` (billing cycle anchor). |
| `subscription_devices` | `(device, token)` | Many-to-many map linking a Google account's subscription across multiple phones. |
| `subscription_usage` | `(token, period)` | Plan seconds used per subscription per paid billing period (`period = coalesce(s.period, s.expiry)`). |
| `credit` | `device` | Remaining bought top-up plan seconds per device (can dip slightly below 0 on final overrunning recording; `addTopup` floors from 0). |
| `topups` | `token` | Deduplication and refund-tracking log for `extra_hours_4` purchases (`device`, `seconds`, `created_at`, `checked`, `voided`). |
| `grants` | `id` (`UNIQUE(code)`, `UNIQUE(lower(who))`, `UNIQUE(device)`) | Access-link grants (12-char alphanumeric `code`) and Failed-checks device-specific grants (`device` set). `seconds = NULL` means unlimited. |
| `grant_usage` | `(grant_id, month)` | Monthly UTC plan seconds consumed across all phones using a grant. |
| `yiddish_takes` | `take` (idx: `job`, `(device, state)`) | Upfront hold & settlement ledger for Yiddish takes (`held`, `charged`, `released`, `expired`, `refunded`). Expires after `TAKE_RUNS_MS` (210 s). |
| `recording_holds` | `id` (idx: `(device, state)`, `UNIQUE(device, recording)`) | Upfront hold & settlement ledger for OpenRouter recordings (`held`, `settled`, `expired`). `recording` (`X-Recording-Id`) + `settled_at` ensure streaming uploads, buffered retries, and backups hold and count once (`Store.claim`/`claimed`, kept at least `RECORDING_REUSE_MS` after settlement; `Store.forget` never deletes the recording being sent, nor any while the app sends `X-Recording-Waiting`). Expires after `RECORDING_RUNS_MS` (100 s). |
| `failed_checks` | `device` | Telemetry of Play Integrity failures (`model`, `android`, `app_version`, `reason`, `first_seen`, `last_seen`, `count`). Deleted when device later passes (unless granted hours). |

### 4.2 On-Device Storage (Android Private App Directory)

`android:allowBackup="false"` is set in `AndroidManifest.xml` so Android Auto Backup never copies API keys, device tokens, or transcripts off the phone.

| Store | Location | Contents |
| --- | --- | --- |
| **Main preferences** | `SharedPreferences("phonewhisper")` | `api_key`, `elevenlabs_key`, `cloud_model`, `custom_models`, `verbatim`, `language`, `type_while_talking`, `share_speakers`, `vibrate`, `analytics`, `keep_history_forever`, `always_save_audio`, `show_with_cursor`, `cursor_hidden_apps`, `known_placeholders`, `shortcut_enabled`, `shortcut_keys`, `shortcut_yiddish_keys`, `shortcut_hold_ms`, `shortcut_block_key`, `acc_disclosure_agreed`, `acc_setup_phase`, `yiddish_training_consent`, `yiddish_install`, `device_token`, `access_code`, `access_who`, `plan_subscribed`, `plan_out`, `plan_out_month`. |
| **Website history account** | `SharedPreferences("web_account")` | Save-only API token and Google email for optional `yiddishvoicetotext.com` Yiddish history sync (`WebAccount.kt`). Stored separately from `phonewhisper` so `SettingsBackup` never exports it. |
| **Button positions** | `SharedPreferences("button_positions")` | Per-package overlay edge and vertical fraction (`"L,0.5"` or `"R,0.5"`). |
| **Transcription history** | `filesDir/history.json` | JSON array of `{time, text, model, audio?, error?, speakers?}` entries, atomically written via `.tmp` rename. Pruned at 24 hours unless `keep_history_forever` is true. Unreadable files are never treated as empty: storage read errors throw (leaving the file intact), and malformed JSON is moved aside to `history-unreadable-<time>.json` before starting a fresh History (put-aside files and orphaned recordings prune after 24 h unless `keep_history_forever` is true, or on `clear()`). |
| **In-progress dictation** | `filesDir/recording/<time>.pcm\|saved` | Raw 16 kHz mono PCM streamed to disk as the microphone records (`Recording.kt`, spilling to memory if storage is full). Deleted once transcribed or discarded; leftover `.pcm` files (>=1/3 s) from interrupted runs are recovered into History on next startup. |
| **Saved speaker voices** | `filesDir/voices.json` | On-device named 256-dim voice embeddings (`Speakers.kt`) used to auto-name recurring speakers in shared Yiddish files. Never uploaded. |
| **Website history queue** | `filesDir/web_account_queue.json` | Pending Yiddish takes (`{id, text, seconds, created_at}`) queued for `yiddishvoicetotext.com/api/app/texts` and flushed on app open, service start, next take, and network return (`ACCESS_NETWORK_STATE`). |
| **Saved audio** | `filesDir/audio/<time>.ogg\|wav` | Kept automatically for failed transcriptions and for all dictations and shared files (`HistoryStore.attachSharedAudio`, async) when `always_save_audio` is enabled. Shared via `FileProvider` (`${applicationId}.files`) or exported into a single ZIP via SAF (`HistoryExport.kt`). |
| **On-demand VAD weights** | `filesDir/silero-vad-v6.bin` | 1.2 MB little-endian float32 Silero VAD v6 weights downloaded in the background from GitHub `main` (SHA-256 verified) on first dictation (for pause trimming) or when enabling Live transcription. |
| **Temporary decode & debug cache** | `cacheDir/pcm*`, `cacheDir/shared*`, `cacheDir/recording*`, `cacheDir/update.apk`, `filesDir/fake-mic.pcm` (debug only) | Ephemeral decoded PCM for `ShareActivity` (deleted in `onDestroy` or after `attachSharedAudio`), temp encode outputs, downloaded APK for `selfInstall`, and optional 16 kHz PCM mic override used only in debug emulator tests. |

## 5. Security & Trust Boundaries

1. **Client-to-Server Attestation (Play Integrity + HMAC):**
   - Because the Android app is open source, anyone could forge `X-Device-Id` (SHA-256 of `"word-for-word:" + ANDROID_ID`).
   - On `play` release builds, `Integrity.token()` requests a Google Play Integrity Standard token bound to `requestHash = deviceId`.
   - `POST /v1/register` decodes it via Google Play Integrity API and requires `appRecognitionVerdict == "PLAY_RECOGNIZED"` for `com.isaacweber.wordforword` plus at least `MEETS_BASIC_INTEGRITY` (deliberately basic so GrapheneOS/rooted devices work).
   - The server returns a stateless 64-hex HMAC-SHA256 `X-Device-Token` signed with `DEVICE_TOKEN_SECRET`. Transient Play Integrity/network errors (`-3`, `-12`, `-18`, `-100`, `timeout`) do not lock out retries for the rest of the session, and `POST /v1/purchases` rejects unverified (`grantOnly`) devices so purchases are never acknowledged on phones that cannot spend subscription/credit hours.
2. **Access Code & Own-Key Isolation:**
   - Access links carry a 12-character code (`X-Access-Code`), which authenticates requests even on GitHub builds (no Play Integrity).
   - ElevenLabs Live (`ElevenLabsLive.kt`) runs strictly with the user's own `elevenlabs_key` directly against ElevenLabs—never through Word for Word's Worker or free minutes.
   - Optional Google Sign-In (`WebAccount.kt`) is shown only when Yiddish is selected, uses Android Credential Manager (no browser), and stores only a save-only token for `yiddishvoicetotext.com` in isolated private `web_account` prefs (never exported by `SettingsBackup`, never used for Word for Word billing or access codes).
   - PostHog `captureDeepLinks` is explicitly set to `false` in `Analytics.kt` so access-link URLs are never leaked to analytics.
3. **Abuse Prevention on `POST /v1/transcriptions`:**
   - **Strict payload allowlist (`forwardedBody`):** Only `model` (server-chosen), `input_audio.{data,format}`, optional `language`, and exact per-provider verbatim switches (`azure`, `elevenlabs`, `deepgram`, `assemblyai`) are forwarded to OpenRouter. Clients cannot inject provider routing, remote URLs, or paid add-on flags.
   - **Packet-level duration inspection (`audioLength`):** Server parses raw Ogg Opus packets (RFC 7845 / RFC 6716 TOC bytes) and 16 kHz 16-bit mono WAV headers directly from strict base64, rejecting non-standard headers, chained Ogg streams, and IEC 61937 S/PDIF sync-word bursts (`0x72 0xF8 0x1F 0x4E`, 2+ occurrences in first 64 KB) that `ffmpeg` could decode as hidden compressed audio.
   - **Body cap & idempotent recording holds (`Store.claim` / `reserve` / `holdTake`):** Worker caps incoming request bodies before buffering (32 MB or less with `MAX_RECORDING_SECONDS`). Atomic holds prevent concurrent burst attacks on the last second of any quota bucket, and `X-Recording-Id` + audio-content-hash matching (`recording_holds.recording`) plus `X-Recording-Waiting` guarantee retries count once however late while refusing longer bodies under an already-counted ID.
   - **Spending ceiling:** The server's `OPENROUTER_KEY` has a hard monthly dollar limit configured on OpenRouter; optional `OPENROUTER_PAID_KEY`, `MAX_RECORDING_SECONDS`, `DEVICE_LIMITER`, and `ADDRESS_LIMITER` hooks are implemented and ready to enable in `server/wrangler.jsonc`.
4. **Device-Bound Settings & Privacy Boundaries:**
   - `SettingsBackup.THIS_PHONE` prevents importing another device's `device_token`, `acc_disclosure_agreed`, `yiddish_training_consent`, or `yiddish_install`.
   - `WhisperAccessibilityService.logNode()` logs only node metadata (`package`, `class`, `focused`, `editable`, `textLength`, `actions`)—never text-box contents or user words—because Android logcat persists in release builds.
   - PostHog receives only anonymous event names, durations, byte sizes, model IDs, and error codes—never audio, transcripts, API keys, or deep link URLs. When usage data is turned off, PostHog is not initialized at all, and `SettingsBackup.restore()` immediately syncs PostHog's opt-out/opt-in state via `Analytics.followSwitch()`.
   - AccessibilityService does **not** listen to `TYPE_VIEW_TEXT_CHANGED` and never tracks or transmits user edits.

## 6. External Service Integrations

| Integration | Direction | Protocol / Auth | Code Location |
| --- | --- | --- | --- |
| **OpenRouter Speech API** | App (own key) or Worker → OpenRouter | HTTPS POST JSON, `Authorization: Bearer <key>` | `TranscriberClient.kt`, `server/src/index.ts` |
| **ElevenLabs Realtime STT** | App (own key + Live mode) → ElevenLabs | WebSocket `wss://api.elevenlabs.io/v1/speech-to-text/realtime`, `xi-api-key` header | `ElevenLabsLive.kt` |
| **Google Play Billing** | Play app ↔ Google Play Store | Play Billing Library 9.1.0 (`monthly`, `extra_hours_4`) | `app/src/play/.../Billing.kt` |
| **Google Play Integrity** | Play app → Google Play; Worker → Google API | Standard Integrity API 1.6.0; OAuth2 JWT RS256 service account | `app/src/play/.../Integrity.kt`, `server/src/google.ts` |
| **Google Android Publisher API v3** | Worker → Google API | OAuth2 JWT RS256 (`subscriptionsv2`, `products`, `voidedpurchases`) | `server/src/google.ts` |
| **PostHog Analytics** | App → `https://us.i.posthog.com` | PostHog Android SDK 3.76.1 (public write-only project key) | `Analytics.kt`, `UploadTiming.kt` |
| **Yiddish Model Worker (`yiddishtry`)** | App → `yiddishtry` → Worker RPC | HTTPS (`x-password` header + `X-Device-*` headers) + Cloudflare Service Binding `Yiddish` | `YiddishServer.kt`, `server/src/worker.ts` |
| **Website Yiddish History (`yiddishvoicetotext.com`)** | App → `yiddishvoicetotext.com` (opt-in, Yiddish only) | HTTPS JSON (`POST /api/app/google`, `/api/app/texts`, `/api/app/sign-out`); Credential Manager Google ID token → save-only Bearer key | `WebAccount.kt` |
| **GitHub Releases & Raw Models** | App → GitHub | HTTPS GET `/releases/latest` (`browser`/`selfInstall`) & `raw.githubusercontent.com/.../models/silero-vad-v6.bin` (SHA-256 verified) | `Updater.kt`, `SileroVad.kt`, `src/browser/UpdateAction.kt`, `src/selfInstall/UpdateAction.kt` |
