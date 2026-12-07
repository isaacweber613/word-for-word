# Latency baseline (before any change), 2026-12-07

Code: `main` at 9912fd77 (0.9.35), Play debug build, on the Android 17 emulator
`FlashDim_Pixel_10_Pro_XL_API_37`, against `bench/fake-server.mjs` with its defaults
(typical network: 5.4 Mbit/s upload, 60 ms round trip; server and model 730 ms + 2 ms per audio
second). See `bench/README.md` for where those numbers come from.

"Release to text" is from the release (the main thread's stop) to the text being ready to type on
the main thread. Upload body is the request body on the wire.

| Run | Clip | Runs | Release to text, median (min to max) | Upload body | Per minute of recording | Audio sent | Decodes | Speech kept | Loudness (sent vs clip) |
|---|---|---|---|---|---|---|---|---|---|
| baseline-typical | clip10s | 5 | 968 ms (955 to 1018) | 39.9 KB ogg (base64 JSON) | 239.7 KB | 10.01 s of 10 s | yes | 5.39 s of 5.20 s | -20.2 vs -20 LUFS |
| baseline-typical | clip60s | 3 | 1332 ms (1330 to 1344) | 240.6 KB ogg (base64 JSON) | 240.6 KB | 60.01 s of 60 s | yes | 37.95 s of 37.64 s | -20.2 vs -19.9 LUFS |
| baseline-typical | clip300s | 2 | 4160 ms (3259 to 5061) | 1201.1 KB ogg (base64 JSON) | 240.2 KB | 300.01 s of 300 s | yes | 193.28 s of 189.09 s | -20.5 vs -20.2 LUFS |

A second baseline on a weak network (1.7 Mbit/s, 450 ms) stopped partway when another session
reinstalled the app on the same emulator; its finished runs were clip10s 1460 to 1505 ms (5 runs)
and clip60s 2477 and 2554 ms (2 runs). It isn't used for the comparison.

Command:

```
bench/run.sh baseline-typical clip10s:5,clip60s:3,clip300s:2
```
