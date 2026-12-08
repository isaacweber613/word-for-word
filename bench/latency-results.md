# Latency before and after, 2026-12-07

Same clips, fake server settings (typical network: 5.4 Mbit/s up, 60 ms round trip, server and
model 730 ms + 2 ms per audio second) and bench test. Before: `main` at 9912fd77 on
`FlashDim_Pixel_10_Pro_XL_API_37`. After: this branch at a67ef475 on `wfw_instant_bench_api37`
(the same Android 17 image; a separate emulator because another session reinstalled the app on the
first one mid-run). The fake server ran with `--accept-binary`, as this branch's server would.

| Clip | Release to text, before | After | Change | Upload per minute, before | After | Change | Audio sent after | Decodes | Speech length (sent vs clip) | Loudness (sent vs clip) |
|---|---|---|---|---|---|---|---|---|---|---|
| 10 s | 968 ms | 828 ms | -14% | 239.7 KB | 136.5 KB | -43% | 7.6 s of 10 s | yes | 5.40 vs 5.20 s | -20.2 vs -20.0 LUFS |
| 1 min | 1,332 ms | 910 ms | -32% | 240.6 KB | 148.0 KB | -38% | 49.1 s of 60 s | yes | 37.97 vs 37.64 s | -20.3 vs -19.9 LUFS |
| 5 min | 4,160 ms | 1,320 ms | -68% | 240.2 KB | 151.1 KB | -37% | 251.5 s of 300 s | yes | 193.64 vs 189.09 s | -20.4 vs -20.2 LUFS |

Medians of 5, 3 and 2 runs. The 5 min "before" runs were 3,259 and 5,061 ms; against the faster
one the cut is 59%. "Speech length" is the clip minus its quiet stretches of 0.3 s or more (ffmpeg
silencedetect at -45 dB): trimming kept all of it.

Cold start (Play release build, debug-signed, 15 runs of `am start -S -W` after 3 warm-ups, fresh
install): median 595 ms (547 to 700). This branch doesn't touch startup code (MainActivity,
WordForWordApp), so this is also today's cold start; it was not measured on `main` separately.
APK 2,749,606 bytes. (The script that ran that, `bench/cold-start.sh`, was removed: it uninstalled the
app, which is too easy to run against a phone. The numbers stand as measured.)

Commands:

```
bench/run.sh baseline-typical clip10s:5,clip60s:3,clip300s:2               # on main
bench/run.sh after-typical clip10s:5,clip60s:3,clip300s:2 --accept-binary  # on this branch
```
