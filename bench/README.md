# Latency bench

Measures how long dictation takes from releasing the button to the text being ready to type, and how
many bytes go up per minute of recording, with no real transcription calls.

- `make-clips.ps1` makes three test clips with Windows text to speech (10 s, 1 min, 5 min; 16 kHz,
  16-bit mono, the microphone's format): a 600 ms pause after each sentence, 1.5 s after every fifth,
  quiet before the first word and after the last, and a faint noise floor. `responses.json` holds
  each clip's words, the fake server's saved answer.
- `fake-server.mjs` stands in for Word for Word's server. It answers with the saved text after the
  delays a phone would see: each body byte crosses a simulated uplink when the phone sent it, plus
  the round trip, plus the server and model time. `--accept-binary` acts like the server in this
  branch (takes raw Ogg); without it, like the live server.
- `app/src/androidTest/.../InstantTextBench.kt` plays a clip into the same dictation code the
  accessibility service runs, at the microphone's pace, releases, and times release to text.
- `run.sh <label> [clips] [fake-server flags]` builds, installs, runs and prints the table
  (`analyze.mjs`, which also decodes the audio the server got and compares its length, speech
  length and loudness with the clip).

## Live network comparison

From the repository root on Linux or WSL, use Node 22+, FFmpeg with libopus, iproute2 with netem,
ethtool and permission to create private network namespaces. The first command tests the connections
with HEAD requests only. The second sends 240 paid transcriptions (0.267 hours of synthetic audio).
Supply OPENROUTER_API_KEY and WFW_TEST_DEVICE through the environment. Use a dedicated, temporary
test device with a limited grant for the Worker and remove it after the run. The script does not
create grants or change billing settings.

```sh
node bench/network.mjs --check
node bench/network.mjs --live > bench/network.log
```

Each of ten network conditions runs in its own namespace. Linux applies delay, rate limits and loss
to a local TCP leg in each direction. A relay forwards encrypted bytes to the real hosts. DNS and the
Worker's call to OpenRouter are outside the simulation. Loss and jitter vary independently on the
two routes. The test models network trouble, without simulating a mobile radio or Android scheduling.

Each JSON line pairs direct OpenRouter (d) with the production Worker (w) using identical audio
and a fresh connection per route. ms runs from scheduled Stop to the full response. setupMs overlaps
speech. Compare the median of w.ms minus d.ms per pair. Worker processing is account-ms plus
prepare-ms, which includes reserve-ms. OpenRouter time is openrouter-ms. Both paths include separate
model calls, so a single pair cannot isolate network overhead. No audio or transcripts are logged.

## Where the delays come from

The app's own `upload_timing` events in PostHog, last 30 days to 2026-12-07 (read only, aggregates):
1,193 Ogg uploads through Word for Word's server answered 834 ms median (1,510 ms at the slowest
10%) after the body was written, about 930 ms + 6 ms per audio second by a straight-line fit;
uploads ran at 5.4 Mbit/s median (1.7 Mbit/s at the slowest 10%); a new connection took 122 ms
median. The fake server's defaults (730 ms + 2 ms per audio second, 5.4 Mbit/s, 60 ms round trip)
reproduce that 834 ms for the app's median recording (5.8 s).

The model's own time is a guess at its split from those totals, and the emulator is not a phone.
