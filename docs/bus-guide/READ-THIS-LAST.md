# Read This Last — First 5 Minutes for the Next Agent

If you just inherited Word for Word cold, here is the candid, unvarnished orientation on what is subtle, what will waste your time if you don't know it, and what to check before writing a single line of code.

## The 5 Most Fragile / Subtle Parts of the Codebase

### 1. Text Injection & Live Drafting Across Android Versions (`WhisperAccessibilityService.kt`)
- **Why it is tricky:** Android apps handle Accessibility text insertion wildly inconsistently (WhatsApp placeholder quirks, Termux requiring paste, Grok in X silently ignoring `ACTION_SET_TEXT`, Telegram failing read-back after `commitText`).
- **How it works today (`0.9.59`):** Android 13+ uses `inputMethod?.currentInputConnection?.commitText(...)` with **no read-back** (reading back caused false error banners in Telegram). For ElevenLabs Live partial updates, `typeDraft()` uses `getSurroundingText()` + `deleteSurroundingText()` + `commitText()` to patch only the changed suffix in place, stopping live drafting for that stretch if the user edits or moves the cursor (`draftOk = false`) and falling back to `injectText()` on final commit. Older Android or missing input connections use `ACTION_SET_TEXT` + immediate `checkTextLanded()` read-back + clipboard copy on drop, or `ACTION_PASTE` when `ACTION_SET_TEXT` returns false.
- **Rule of thumb:** Never add fixed `postDelayed` waits to text injection, never re-enable read-back on standard `commitText`, and never log `node.text`.

### 2. Atomic D1 Hold & Billing Math (`server/src/store.ts` & `server/src/index.ts`)
- **Why it is tricky:** Every subtle bug here costs real money or steals paid hours. The SQL in `d1Store` relies on exact `db.batch()` ordering and SQLite `changes() = 1` guards across `claim`, `claimed`, `reserve`, `settle`, `holdTake`, `settleTake`, `addTopup`, and `takeBackTopups` (plus `X-Recording-Id` idempotency on `recording_holds.recording`).
- **Two easy ways to break it:**
  - Flooring `credit` at `0` inside `charge()` or `settle()` breaks concurrent holds (releasing a second hold would mint free hours). Only `addTopup()` floors from `0`.
  - Advancing `subscriptions.period` during `IN_GRACE_PERIOD` gives unpaid users 10 fresh hours before renewal succeeds. Always preserve `usagePeriod()` semantics.
- **Safety net:** Run `cd server && npm test` on *every* server edit—`local.test.ts` runs real adversarial concurrency/refund/spoofing tests against the bundled Worker in Miniflare.

### 3. Streaming Upload, Ogg Opus, HTTP/2 Warm-Ups & `<50 ms` Speed Gate (`CloudTranscription.kt`, `TranscriberClient.kt`, `OggOpus.kt`, `OggWriter.kt`, `AfterStopSpeedTest.kt`)
- **Why it is tricky:** Android's built-in `MediaMuxer` produces Ogg files that MAI-Transcribe 2 rejects, which is why `OggWriter.kt` manually packs RFC 7845 pages and CRC-32 checksums. `CloudTranscription.Take` trims >1 s pauses with `SpeechGate`, compresses through a 5 s bounded queue (`OggOpus.Stream` stays synchronous for live dictation, while `OggOpus.encode` uses async `MediaCodec.Callback` across CPU cores for shared files), and streams raw `audio/ogg` (or chunked base64 JSON) *while recording*, while `server/src/index.ts:audioLength()` parses those exact Opus TOC bytes to enforce holds. Warm-up (`HEAD`) and initial streamed server uploads run on plain `OkHttpClient()` defaults (`TranscriberClient.client`), while final/buffered uploads, shared batches, and direct own-key calls use `fullResponseClient` (shared `connectionPool`, `70 s` read timeout, `maxRequestsPerHost = 32`). If `HEAD` is still unanswered on a reused HTTP/2 socket (`UploadTiming.waitingOnReusedHttp2`), `uploadClient()` opens a fresh non-retaining connection pool so audio cannot stall behind it; post-header `response.body.string()` `IOException`s route to `onFailure` so stalled streamed uploads retry buffered with the same `X-Recording-Id`. `AudioDecoder` batches codec input frames for shared files with track-duration validation and a one-frame fallback (leaving Ogg Opus input unbatched).
- **Rule of thumb:** Never block inside `OggOpus.Encoder.drain(wait = false)` during recording, keep `TranscriberClient.client` on OkHttp defaults + `uploadClient()` HTTP/2 bypass, preserve `X-Recording-Id` buffered fallback on stalled streams/411/stale raw-Ogg, and keep `OggWriter.kt` and `server/src/index.ts:oggOpusSeconds()` strictly in sync.

### 4. Flavor Split, Signing Keys, On-Demand VAD Weights & Play Compliance (`app/build.gradle.kts`, `src/play/`, `src/selfInstall/`, `models/`)
- **Why it is tricky:** Three flavors (`browser`, `selfInstall`, `play`) share `src/main/`, while `browser` + `selfInstall` share `src/github/`.
  - Putting `REQUEST_INSTALL_PACKAGES` in `src/main/` gets `browser` flagged by Play Protect and `play` rejected by Play Store.
  - Signing GitHub APKs with the Play upload key breaks in-place upgrades for all existing GitHub users. Any new signing key also needs a matching Android OAuth client SHA-1 in the website's Google Cloud project for Credential Manager sign-in (`WebAccount.kt`).
  - Adding unrequested consent dialogs or mentioning Yiddish/PCs in Play release notes violates explicit project policy in `AGENTS.md`.
  - Installed phones download `models/silero-vad-v6.bin` directly from `main` and check its hardcoded SHA-256 in `SileroVad.kt`—moving or changing that file breaks Live transcription activation.
  - Keep `androidResources { localeFilters += listOf("en") }` (prevents Credential Manager/Google sign-in translations from bloating the APK) and keep `googleid` at `1.2.0` (`1.2.1` drops Android 6 / `minSdk 23`).
- **Rule of thumb:** Always test/compile all three flavors (`./gradlew testBrowserDebugUnitTest testPlayDebugUnitTest compileSelfInstallDebugKotlin`) and check APK size delta (`>5%` needs approval).

### 5. Cross-Worker `Yiddish` RPC & Shared D1 Coupling (`server/src/worker.ts`)
- **Why it is tricky:** Two external systems share this Worker's D1 database and RPC:
  - External `yiddishtry` Worker calls `Yiddish.{check, charge, release, refund}` over a Cloudflare Service Binding.
  - External admin site (`yiddishvoicetotext.com`) reads/writes `models`, `grants`, and `failed_checks` directly in the `word-for-word` D1 database.
- **Rule of thumb:** Treat D1 table/column names and `Yiddish` RPC method signatures as public contracts. Always keep migrations additive and deploy in order: D1 DDL → `server/` → `yiddishtry`.

---

## Biggest Time-Wasting Pitfalls to Avoid

1. **Trying to test Play Integrity or Play Billing on a standard emulator:** `google_apis` AVDs have no Play Store. Debug builds also short-circuit `FreeMinutes.register()` (`!BuildConfig.DEBUG`). (Note: `0.9.26` fixed transient Play Integrity/network errors so offline starts no longer lock out registration for the session.) Use unit/Miniflare tests for server logic and a real phone on Play Internal/Closed Testing for end-to-end Billing/Integrity.
2. **Debugging the floating mic while UI-automator is attached:** Accessibility-based UI inspection tools pause `WhisperAccessibilityService`. Close the snapshot session and tap via `adb shell input tap`.
3. **Testing keyboard shortcuts with `adb shell input keyevent`:** Synthetic `input keyevent` events do not reach `AccessibilityService.onKeyEvent()`. Use `sendevent` on an AVD with `hw.keyboard=yes`.
4. **Booting the emulator while running Gradle release builds on a memory-constrained machine:** `scripts/release.sh` intentionally runs Gradle *first* and boots the emulator *after* to avoid OOM crashes. Don't run them simultaneously.
5. **Re-enabling or editing legacy Sherpa-ONNX / PostProcessor code by mistake:** `LocalTranscriber.kt`, `ModelDownloader.kt`, `PostProcessor.kt`, and `com/k2fsa/sherpa/onnx/` are legacy upstream code disabled in `MainActivity.kt`. Don't spend time maintaining them unless explicitly asked to remove them.
6. **Passing `-PserviceUrl` and forgetting it:** Only ever pass `-PserviceUrl=...` on disposable test builds—never in release commands.

---

## First 5 Minutes Checklist (Before Making Any Edit)

1. **Read [`AGENTS.md`](../../AGENTS.md)** (100 lines) so active project rules, flavor policies, and Play restrictions are fresh in context.
2. **Check git state & recent commits:**
   ```bash
   git status -sb
   git log -n 10 --oneline
   ```
   Verify current `versionCode` / `versionName` in `app/build.gradle.kts`.
3. **Run the fast local test baseline** for the area you plan to touch:
   - Android changes: `./gradlew testBrowserDebugUnitTest testPlayDebugUnitTest compileSelfInstallDebugKotlin`
   - Server changes: `cd server && npm test`
4. **Check flavor impact:** Ask yourself whether your change affects `play`, `browser`, `selfInstall`, or `server/` (and whether `PRIVACY.md` / `docs/privacy.html` needs updating).
5. **Confirm scope & size:** Never touch model choices in D1, never invent rate limits or recording caps, never move `models/silero-vad-v6.bin` without updating `SileroVad.kt`, never log user text or secrets, and measure APK size if adding assets or dependencies.
