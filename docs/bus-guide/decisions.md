# Key Decisions & Invariants ("Why It's Built This Way")

This file records the major architectural decisions found in git history, `AGENTS.md`, and code comments—along with the non-negotiable invariants future changes must preserve.

## Architectural Decision Records (ADRs)

### ADR-01: Cloud-Only, Verbatim-First Fork
- **Decision:** Forked from `kafkasl/phone-whisper` into a cloud-only dictation app that inserts the speech model's exact words without LLM post-processing.
- **Why:** Keeps APK size small (no on-device Sherpa-ONNX `.so` binaries or multi-hundred-MB local models) and guarantees zero AI rewording.
- **Implementation detail:** `MainActivity.onCreate()` explicitly resets `use_local = false` and `use_post_processing = false` and hides those UI sections; legacy upstream files (`LocalTranscriber.kt`, `PostProcessor.kt`, `com/k2fsa/sherpa/onnx/`) remain in-tree to minimize fork diff churn.

### ADR-02: Three Product Flavors (`browser`, `selfInstall`, `play`)
- **Decision:** Build three flavors from one codebase, differing in update mechanism, Play Billing, Play Integrity, and Play compliance UI.
- **Why:**
  - Google Play bans apps that check for or install their own updates (`play` sets `BuildConfig.UPDATES = false`).
  - Declaring `REQUEST_INSTALL_PACKAGES` alongside `AccessibilityService` causes Google Play Protect to flag sideloaded APKs as harmful. Putting `REQUEST_INSTALL_PACKAGES` *only* in `src/selfInstall/AndroidManifest.xml` lets `browser` (`WordForWord.apk`) install cleanly without Play Protect blocks while keeping in-app updates available for users who want `WordForWordSelfUpdate.apk`.
- **Invariant:** Every feature change ships to all three flavors, and every GitHub release attaches both `WordForWord.apk` and `WordForWordSelfUpdate.apk` with exact filenames (each flavor's `Updater` looks up `BuildConfig.APK_NAME`).

### ADR-03: Separate Signing Keys for GitHub vs. Google Play
- **Decision:** GitHub APKs continue to be signed with the developer debug keystore; Google Play AABs are signed with the private upload keystore (`keystore.properties`) and re-signed by Play App Signing. Signing keys are backed up encrypted in a separate private secrets repository (never committed to this public repo).
- **Why:** Existing GitHub installs cannot upgrade over a different signing key without uninstalling and losing local settings/history. Both Play App Signing SHA-256 fingerprints (`BC:1E:...` and `D3:6A:...`) plus the GitHub debug certificate fingerprint (`90:79:...`) are listed in `ASSET_LINKS` (`server/src/index.ts`) so Android App Links work across all installs.

### ADR-04: Streaming Ogg Opus, Upload-While-Recording, `<50 ms` Gate & Stalled-Socket Recovery (0.9.6–0.9.9, 0.9.36 PR #4, 0.9.57–0.9.59)
- **Decision:** Compress speech to 24 kbps Ogg Opus *while recording* (`OggOpus.Stream`, 5 s bounded encoder queue) using Android's `MediaCodec` + a custom pure-Kotlin RFC 7845 muxer (`OggWriter.kt`), warm the HTTP connection on record start (`CloudTranscription.warm`), and gate every GitHub release with `AfterStopSpeedTest`. Since `0.9.36` (PR #4), `CloudTranscription.Take` also trims >1 s quiet stretches with Silero VAD (`SpeechGate`, 800 ms speech pad; weights downloaded in background on first dictation) and streams Ogg pages over a chunked upload *while speaking* (`TranscriberClient.Upload`: raw `audio/ogg` + `X-Options` when `HEAD /v1/transcriptions` returns `X-Accepts-Audio: ogg`, else chunked base64 JSON), attaching a UUID `X-Recording-Id` so retries hold and count once on the server (`recording_holds.recording`, `Store.claim`/`claimed`). Since `0.9.57`–`0.9.59`, `TranscriberClient.client` uses plain `OkHttpClient()` defaults for warm-up and initial streamed server uploads, while `TranscriberClient.fullResponseClient` shares its `connectionPool` with `readTimeout = 70 s` and `maxRequestsPerHost = 32` for final/buffered uploads, shared batches, and direct own-key calls; post-header `response.body.string()` `IOException`s route through `onFailure` so stalled streams retry whole-file buffered Ogg with the same `X-Recording-Id` (`AfterStopSpeedTest.stalledStreamRetriesIntactWithTheSameRecordingId`); and if the `HEAD` warm-up is still unanswered on a reused HTTP/2 socket (`UploadTiming.waitingOnReusedHttp2`), `TranscriberClient.uploadClient()` opens a fresh non-retaining `ConnectionPool` for the audio upload instead of multiplexing behind the stalled connection.
- **Why:**
  - Uncompressed WAV was 12× larger (~440 KB vs ~38 KB for 14 s), stalling on weak cellular networks; MAI-Transcribe 2 rejected Android's native `MediaMuxer` Ogg output (2026-11-19).
  - Uploading while recording + trimming pauses + raw binary Ogg cut release-to-text latency by 14% (10 s), 32% (1 min), and 68% (5 min: 4,160 ms → 1,320 ms) and shrank uploaded bytes per minute by 37–43% (`bench/latency-results.md`), while `X-Recording-Id` prevents double-charging across retries.
  - Using OkHttp defaults on the initial streamed upload (with `fullResponseClient` keeping the 70 s read window for the retry/final upload) lets dead mobile connections time out and recover instead of hanging for 70 s, and bypassing an unanswered reused HTTP/2 warm-up prevents OkHttp from multiplexing audio onto a half-open HTTP/2 socket.

### ADR-05: Android 13+ IME `commitText` Without Read-Back (0.9.22–0.9.25)
- **Decision:** On Android 13+ (`SDK_INT >= 33`), `WhisperAccessibilityService.injectText()` types directly via `inputMethod.currentInputConnection.commitText()` (`flagInputMethodEditor`) with **no read-back check**. Older Android or missing input connections fall back to `ACTION_SET_TEXT` followed by an immediate synchronous `checkTextLanded()` read-back; if dropped, copy to clipboard with `"Couldn't type here. Copied to clipboard and saved to history"`.
- **Why:**
  - Some custom boxes (notably Grok in X, 2026-11-29) reported success to `ACTION_SET_TEXT` while silently dropping the text, whereas keyboard typing / Gboard paste worked.
  - In `0.9.24`, reading back the text box right after `commitText` caused false-positive clipboard copies and error banners in Telegram even though the words landed fine. `0.9.25` removed read-back for `commitText` (any box dropping IME `commitText` would break normal keyboards too).
  - Fixed sleeps/delays before verification were explicitly rejected (no artificial waits).

### ADR-06: Play Integrity (`MEETS_BASIC_INTEGRITY`) + Stateless HMAC Device Tokens (0.9.11, 0.9.17)
- **Decision:** Require `PLAY_RECOGNIZED` + at least `MEETS_BASIC_INTEGRITY` on `POST /v1/register`, issue an HMAC-SHA256 `X-Device-Token`, and log failures (at most once per app start) to D1 `failed_checks`.
- **Why:** Prevents trivial spoofing of free minutes from scripts against this open-source repo, while `MEETS_BASIC_INTEGRITY` still allows GrapheneOS and rooted phones. Devices that fail Play Integrity can be granted monthly hours individually via the Admin Failed checks page (stored in `grants.device`).

### ADR-07: Access Links Instead of Google Sign-In (0.9.15–0.9.20)
- **Decision:** Grant non-subscribed hours exclusively via tappable Android App Links (`https://nuchemweber.com/wordforword/a/?c=<code>`), with fallback page `docs/a/index.html` → `wordforword://a/<code>`. No Google Sign-In for Word for Word access/billing, and no Settings row to type an access code in any build. (Optional Google Sign-In in `WebAccount.kt`, `0.9.53`, applies solely to saving Yiddish takes to the external website history when Yiddish is selected; see ADR-18.)
- **Why:** Google Sign-In was rejected (0.9.16) because users question why a dictation app with no accounts asks for Google Sign-In. Manual code entry was removed from GitHub builds in 0.9.20 to match Play and keep the UX simple.

### ADR-08: Plan-Second Billing, Atomic Upfront Holds & Lazy Play Verification (0.9.10–0.9.19, PR #1 & #2)
- **Decision:**
  - Products: `monthly` (US$2.99/mo → 10 hr/mo, 7-day grace, 53-day account hold) and `extra_hours_4` (US$0.99 → 4 hr, never expire, usable only while subscribed). Keep Google's `.99` rounding.
  - Count usage in plan seconds from OpenRouter `usage.cost` (`$0.10/hr` free, `$0.15/hr` paid/given; Yiddish takes count `2x`).
  - Reserve estimated audio duration upfront in D1 (`recording_holds` / `yiddish_takes`) inside a single atomic `db.batch()`, settle actual cost in `ctx.waitUntil()`, and auto-expire orphaned holds on the device's next request (`RECORDING_RUNS_MS = 100 s`, `TAKE_RUNS_MS = 210 s`).
  - Verify subscriptions lazily on expiry + daily in the background via Android Publisher `subscriptionsv2`, and check top-up refunds daily via Voided Purchases API (plus individual `productState` checks for top-ups untouched >30 days). No Pub/Sub Real-Time Developer Notifications (RTDN) infrastructure.
- **Why:**
  - Upfront holds close concurrent burst-exhaustion attacks on the last second of any bucket.
  - Grace periods keep counting in the prior billing `period` (`usagePeriod()` in `store.ts`) because Google advances `expiryTime` during unpaid grace—preventing free 10-hour resets before payment clears.
  - FIFO top-up clawback (`takeBackTopups` SQL in `store.ts`) ensures refunding an already-consumed older top-up cannot steal hours from a newer top-up.
  - Voiding/revoking a subscription (`EXPIRED`, `ON_HOLD`, `PAUSED`, `PENDING`, `PENDING_PURCHASE_CANCELED`, `GONE`) revokes access immediately even if a stored `expiry` is still in the future.

### ADR-09: Packet-Level Audio Length & Strict Forwarded Body (PR #2, 2026-11-25)
- **Decision:** Compute recording duration in `server/src/index.ts:audioLength()` by parsing Opus TOC bytes / WAV headers rather than estimating from byte count, reject WAVs containing 2+ IEC 61937 S/PDIF sync words (`0x72 0xF8 0x1F 0x4E`) in the first 64 KB, and forward only allowlisted JSON fields (`forwardedBody`) to OpenRouter.
- **Why:** Adversarial review demonstrated that silent/crafted Opus packets can be 12–24× smaller per second than speech (bypassing byte-based holds), S/PDIF bursts inside a small PCM WAV could cause `ffmpeg` to decode 15 s of compressed audio from a 2.1 s-sized WAV, and raw JSON pass-through allowed clients to abuse OpenRouter provider options or remote URL fetching.

### ADR-10: Minimal Play-Only Compliance UI & Non-Trader Geography
- **Decision:** Include Play-mandated disclosures and links (`Privacy policy` row, `Yiddish training` consent dialog, `Accessibility` disclosure) **only** in the `play` flavor (`BuildConfig.FLAVOR == "play"`). Exclude the EEA and UK from Play distribution while operating as a non-trader.
- **Why:** Keeps GitHub builds uncluttered and avoids displaying the developer's home address (Google's trader rule requires publishing a public physical address for paid apps in EEA/UK). Do not add extra consent dialogs (e.g., for normal cloud dictation) or settings rows unless Play review explicitly rejects without them.

### ADR-11: Disk-Backed Dictation Recovery, Preserved History & No Edit-Tracking for Yiddish (0.9.3, 0.9.13, 0.9.60, 0.9.64)
- **Decision:** Keep failed transcription audio in `HistoryStore` (with Play/Save/Share and retry) so users never lose speech due to network/quota failures. Since `0.9.60`, `Recording.kt` writes dictation PCM to `filesDir/recording/<time>.pcm` from the first second (spilling to memory if storage is full) and recovers interrupted runs into History on next startup; since `0.9.64` (PR #15), an unreadable `history.json` is never treated as empty (I/O errors throw to keep the file intact, and malformed JSON is moved aside to `history-unreadable-<time>.json`). Stop watching `TYPE_VIEW_TEXT_CHANGED` or uploading user corrections after Yiddish takes (removed in 0.9.3).
- **Why:** Eliminates silent speech loss (including app kills, updates, OOM, and History corruption) while simplifying Accessibility privacy guarantees ("reads only the focused text box, never saves or shares it").

### ADR-12: Live Transcription — Pure-Kotlin Silero VAD & Own-Key ElevenLabs Live, Plus Side Cancel `✕` (0.9.27–0.9.33)
- **Decision:**
  - Add optional **Live transcription** (`type_while_talking`, off by default) in Transcription settings.
  - For OpenRouter (which has no streaming STT endpoint), implement Silero VAD v6 in pure Kotlin (`SileroVad.kt`, matching `onnxruntime` to `1e-6`), download its 1.2 MB weights (`models/silero-vad-v6.bin`, SHA-256 checked) only when the user enables the toggle, drop silence outside a 400 ms pad (`SpeechGate.kt`), cut chunks at 500 ms pauses (`PauseSplitter.kt`), and lowercase mid-sentence continuations via `PauseSplitter.carryOn()`. Yiddish takes are not split.
  - When the user enters their own ElevenLabs API key (`elevenlabs_key`), stream directly over WebSocket to ElevenLabs Scribe v3 Live (`ElevenLabsLive.kt`) using ElevenLabs' own defaults (`commit_strategy=vad`, every mic read sent immediately including silence) and type/fix partial guesses in place on Android 13+ (`typeDraft()`). Never run ElevenLabs Live on the app's own keys or free minutes.
  - Show a light-red cancel `✕` overlay level with the mic (one mic-width + 64 dp toward the middle of the screen) during standard recording, and hide it when Live transcription is on.
- **Why:**
  - Pure Kotlin + on-demand weights avoids shipping a multi-MB ONNX Runtime `.so` or inflating the base APK for users who leave Live transcription off.
  - Simple energy/loudness VAD was tested and rejected (dropped ~10% of long pauses on 231 real takes because room noise rivals soft speech).
  - MAI-Transcribe 2 ignores OpenRouter's `prompt` field, so `carryOn()` prevents stray capitals after mid-sentence pauses (preserving `"I"` and all-caps words).
  - ElevenLabs' defaults avoid artificial client-side delays; hiding cancel `✕` in Live mode reflects that already-typed chunks cannot be taken back.

### ADR-13: Paged Settings UI with Top Back Bar (0.9.30)
- **Decision:** Replace the single long settings screen and blue section headers in `MainActivity` with in-place pages (`page()`, `openPage()`) sharing a top back arrow (`BackBar.kt`, also used by `HistoryActivity`), and hide the `Status` row once setup is complete.
- **Why:** As settings grew (Live transcription, ElevenLabs key, cursor-visibility exceptions, shortcuts, billing, privacy, backup), grouped pages keep the top-level screen uncluttered while Android's system back gesture naturally returns to the main page.

### ADR-14: Parallel Multi-File Background Share, Batched Decode/Async Encode, Notification-Only Progress & Recents Safety (0.9.35, 0.9.47–0.9.51, 0.9.55–0.9.56, 0.9.61–0.9.62)
- **Decision:**
  - Accept `ACTION_SEND_MULTIPLE` (including AMR binary attachments via `application/octet-stream` / `application/*amr`, `0.9.44`) in `ShareActivity`, keeping each file's chunks and final paragraphs in share order inside one History entry. Since `0.9.61`–`0.9.62`, each share asks its own language independently even while other shares are running, and separately shared recordings while one is in progress each get their own History entry, clipboard copy, and notification.
  - Send all shared cloud files concurrently (`0.9.49`, 4 codec slots, OkHttp `maxRequestsPerHost = 32` on `fullResponseClient`, one failure question per batch; `ShareBatchTest`), while Yiddish PC jobs remain sequential and send `x-file-seconds` (`0.9.51`) so the `yiddishtry` Worker routes a >3 min file's short last piece to the cloud model too.
  - Decode shared files by packing multiple codec frames per `MediaCodec` input buffer (`AudioDecoder`, validated against track duration with a one-frame fallback; Ogg Opus input left unbatched) and encode shared Ogg Opus via async `MediaCodec.Callback` with one encoder slot per CPU core (`OggOpus.encode`, `0.9.50`), while keeping `OggOpus.Stream` synchronous for live dictation.
  - Move `ShareActivity` behind the calling app when notifications + the accessibility service are active, showing progress **only** in `ShareNotice` (`0.9.48`: never create the progress dialog unless the user taps the notification, and send a second share straight back behind). Give the Yiddish share prompt a Cancel button and a fading `"Submitted"` confirmation before moving behind. Set `android:autoRemoveFromRecents="true"` (so finished share tasks leave Recents) and ignore `Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` in `ShareActivity.shared()` on both creation and `onNewIntent` (`0.9.56`, `ShareRecentsTest` + `ShareBatchTest`), while **never** setting `excludeFromRecents`. No Stop action on the progress notification (`0.9.55`); tapping the notification opens the progress box, which has Stop.
  - When `always_save_audio` is enabled, attach compressed shared audio asynchronously (`HistoryStore.attachSharedAudio`, `0.9.47`) without resurrecting deleted entries.
- **Why:**
  - Users sharing batches of voice notes (e.g., 13 files) previously waited ~30 s decoding one 20 ms AMR/AAC frame per codec buffer, ~15 s encoding Opus, and sequential network round trips; batching + async encode + parallel uploads cut 60 s AMR-NB decode from 3.4 s to 0.2 s, AAC from 1.2 s to 0.15 s, Opus encode from 1.6 s to 1.0 s, and overlap all cloud requests.
  - A second share while one was running previously popped the hidden progress box over the active app (`0.9.48`); Android also trimmed the hidden task within 0.5 s (`recent-task-trimmed`) when `excludeFromRecents` was enabled, whereas without `autoRemoveFromRecents` + the `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` guard, restoring the old task from Recents could replay a finished or in-progress share (`0.9.56`).

### ADR-15: Verified Transcript Clipboard Copy (`TranscriptClipboard.kt`, 0.9.47)
- **Decision:** Wrap transcript copies in `TranscriptClipboard.copy()`, which reads back `primaryClip` when the window is focused (`VERIFIED` / `UNVERIFIED` / `FAILED`) and retries once within the same tap on mismatch. Because Android 10+ blocks background apps from reading the clipboard, `ShareNotice.done()` surfaces copy failures in its title and adds a `Copy` action opening `HistoryActivity` (`COPY_ENTRY`) for a focused verified copy; unconfirmed copies in `HistoryActivity` offer **Try again** and **Share text** dialogs instead of claiming success.
- **Why:** A successful `setPrimaryClip()` call does not guarantee the full transcript landed (e.g., binder transaction limits on very long transcripts or dropped background writes), and retrying unfocused writes later would risk overwriting something the user copied in another app.

- **Update (0.9.63):** Added `LOCKED`: the write succeeded but `KeyguardManager.isDeviceLocked` is still true with the app in focus, so Android returns nothing to any app. History explains it and offers **Lock phone** (accessibility `GLOBAL_ACTION_LOCK_SCREEN`, Android 9+); once Android agrees the phone is unlocked after returning, the copy is repeated and verified (`CopyWhileLockedTest`).

### ADR-16: Single-ZIP History Export (`HistoryExport.kt`, 0.9.40–0.9.41)
- **Decision:** Provide an **Export history** row under **Export and import** (`MainActivity`) that streams all retained entries oldest-first into one user-picked SAF ZIP (`NNNN_<date>_<time>.txt`, original `.ogg`/`.wav` bytes stored uncompressed for Ogg, plus `index.json` and UTF-8 `index.csv` with SHA-256 and audio status) on a background thread with cancellation.
- **Why:** Lets users archive dictations together with their recordings offline using Android's file picker—no storage permissions, no uploads, and no mutation of History.

### ADR-17: Shared-File Yiddish Speaker Labels & On-Device Voice Naming (`Speakers.kt`, 0.9.52)
- **Decision:** Offer an opt-in **Speaker labels** switch (`share_speakers`, off by default, shown only when Yiddish is selected) for files shared to the app. When enabled, `YiddishServer.transcribeJob()` sends `x-speakers`, receives word-level speaker indices and 256-dim voice centers, joins speakers across 5-minute pieces and multi-file shares at cosine similarity `>= 0.8` (`Speakers.JOIN`), and auto-names voices at `>= 0.9` (`Speakers.MATCH`) against names saved locally in `filesDir/voices.json` via History's **Name speakers** dialog.
- **Why:** Thresholds were measured on speaker-label test recordings so distinct speakers within a file are not merged (`JOIN = 0.8`) and auto-naming requires high confidence (`MATCH = 0.9`), while keeping all voice prints strictly on the phone.

### ADR-18: Optional Credential Manager Sign-In for Yiddish Website History & English-Only Resources (`WebAccount.kt`, 0.9.53–0.9.54)
- **Decision:** When Yiddish is selected, Transcription settings offers **Save to yiddishvoicetotext.com**, using Android Credential Manager (`GetGoogleIdOption`, no browser) to exchange a Google ID token at `/api/app/google` for a save-only token kept in private `web_account` prefs (excluded from `SettingsBackup`). Finished Yiddish takes (mic and share) queue in `filesDir/web_account_queue.json` and retry on app open, service start, next take, and network return (`ACCESS_NETWORK_STATE`). Keep `googleid` at `1.2.0` (`minSdk 23` support) and restrict `androidResources.localeFilters` to `"en"`. Account deletion steps are published in `PRIVACY.md` / `docs/privacy.html` and linked from the signed-in dialog (`/account`).
- **Why:** Credential Manager lets users pick an existing phone Google account in one sheet without a browser redirect. Without `localeFilters = ["en"]`, Google's sign-in libraries added ~100 language translations (+219 KB of +354 KB, +14% APK growth in `0.9.53`); restricting to English made `0.9.54` smaller than `0.9.52`.

---

## Hard Invariants ("NEVER Break These")

1. **No text-box content or user words in logs or analytics:** Never log `node.text`, `node.contentDescription`, transcripts, or access-link URLs. Keep `Analytics` `captureDeepLinks = false` and `sessionReplay = false`.
2. **APK size gate:** Measure before/after APK or installed size for any dependency or asset change. Up to `+5%`: report sizes; over `+5%`: stop and wait for maintainer approval before shipping. Keep `androidResources { localeFilters += listOf("en") }` so library translations do not bloat the APK.
3. **Never add `REQUEST_INSTALL_PACKAGES` to `main`, `browser`, or `play`:** It belongs strictly in `app/src/selfInstall/AndroidManifest.xml`.
4. **Never set `-PserviceUrl` on release builds:** Releases must always point to production `word-for-word.ynbsd6242.workers.dev`.
5. **Respect `<50 ms` post-stop speed gate:** `AfterStopSpeedTest` must pass on emulator before any GitHub release. Never regress to blocking post-stop Ogg encoding or remove connection warming.
6. **Leave model selection & benchmarking to the maintainer:** Do not change D1 `models` choices or push unsolicited model changes.
7. **Keep Play release notes user-facing and Yiddish-free:** Describe user benefits only; never mention developer hardware/PCs, server locations, or Yiddish in Play Store release notes.
8. **Preserve GitHub APK asset names & debug-key signing:** `WordForWord.apk` and `WordForWordSelfUpdate.apk` must keep their exact names and signing key so existing users can upgrade in place.
9. **Always deploy D1 migrations before Worker code, and `server/` before `yiddishtry`:** `store.ts` gracefully tolerates missing hold tables during rollout (`noTable`), but schema changes must land first.
10. **Never clamp `credit` to `0` inside `charge()` / `settle()`:** Negative `credit` balances during concurrent holds prevent creating phantom hours when another hold releases; only `addTopup()` floors from `0`.
11. **Do not stop the live PC Yiddish model server to test fallback:** Use Miniflare (`local.test.ts` / `yiddish-e2e.test.ts`) or preview deployments instead.
12. **Do not move or alter `models/silero-vad-v6.bin` without updating `SileroVad.kt`:** Installed apps download that exact path on `main` and verify its hardcoded SHA-256; breaking the URL or hash prevents phones from enabling Live transcription.
13. **ElevenLabs Live uses the user's own key only:** Never proxy ElevenLabs Live through `server/` or charge it against free minutes.
14. **Never serve Markdown from `docs/` on `nuchemweber.com`:** Keep `docs/.assetsignore` blocking `*.md` and `**/*.md` so static Wrangler deploys (`site/`) publish HTML, images, and scripts only.
