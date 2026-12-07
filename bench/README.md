# Latency bench

Measures how long dictation takes from releasing the button to the text being ready to type, how
many bytes go up per minute of recording, and cold start, with no real transcription calls.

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
  length and loudness with the clip). `cold-start.sh <label>` times `am start -W` on the Play
  release build.

## Where the delays come from

The app's own `upload_timing` events in PostHog, last 30 days to 2026-12-07 (read only, aggregates):
1,193 Ogg uploads through Word for Word's server answered 834 ms median (1,510 ms at the slowest
10%) after the body was written, about 930 ms + 6 ms per audio second by a straight-line fit;
uploads ran at 5.4 Mbit/s median (1.7 Mbit/s at the slowest 10%); a new connection took 122 ms
median. The fake server's defaults (730 ms + 2 ms per audio second, 5.4 Mbit/s, 60 ms round trip)
reproduce that 834 ms for the app's median recording (5.8 s).

The model's own time is a guess at its split from those totals, and the emulator is not a phone.
