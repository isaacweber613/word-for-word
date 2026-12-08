// Sums up one or more bench runs (bench/README.md) as a markdown table, and checks the audio the
// fake server received: it must decode, and its loudness and the length of its speech must match
// the original clip's.
//   node bench/analyze.mjs <label> [<label> ...]
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const labels = process.argv.slice(2);
if (!labels.length) { console.error("usage: node bench/analyze.mjs <label> ..."); process.exit(1); }

const median = (xs) => { const s = [...xs].sort((a, b) => a - b); const m = s.length >> 1; return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2; };

/** Decodes any audio file (or raw clip PCM) with ffmpeg and measures it. */
function measure(file, raw = false) {
  const input = raw ? ["-f", "s16le", "-ar", "16000", "-ac", "1", "-i", file] : ["-i", file];
  const run = spawnSync("ffmpeg", ["-hide_banner", "-nostats", ...input,
    "-af", "silencedetect=n=-45dB:d=0.3,ebur128=framelog=quiet,volumedetect", "-f", "null", "-"],
    { encoding: "utf8", maxBuffer: 64 << 20 });
  // ffmpeg writes its report to stderr.
  const err = run.stderr;
  // Length: the raw clip's size, or what ffprobe reads from the file's own timestamps.
  const probe = raw ? null : spawnSync("ffprobe", ["-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", file], { encoding: "utf8" });
  const seconds = raw ? fs.statSync(file).size / 32000 : parseFloat(probe.stdout) || null;
  const quiet = [...err.matchAll(/silence_duration: ([\d.]+)/g)].reduce((s, m) => s + +m[1], 0);
  const lufs = err.match(/I:\s+(-?[\d.]+) LUFS/);
  const mean = err.match(/mean_volume: (-?[\d.]+) dB/);
  const decodeError = run.status !== 0;
  return { seconds, speech: seconds != null ? seconds - quiet : null, lufs: lufs ? +lufs[1] : null, meanDb: mean ? +mean[1] : null, decodeError };
}

const original = {};
const rows = [];
for (const label of labels) {
  const file = path.join(here, "out", label, "results.jsonl");
  const runs = fs.readFileSync(file, "utf8").trim().split("\n").map((l) => JSON.parse(l));
  const byClip = Map.groupBy(runs, (r) => r.clip);
  for (const [clip, rs] of byClip) {
    original[clip] ??= measure(path.join(here, "clips", `${clip}.pcm`), true);
    const got = measure(path.join(here, rs[0].server.file));
    rows.push({
      label, clip, n: rs.length, clipSeconds: rs[0].clipSeconds,
      releaseToTextMs: median(rs.map((r) => r.releaseToTextMs)),
      minMs: Math.min(...rs.map((r) => r.releaseToTextMs)), maxMs: Math.max(...rs.map((r) => r.releaseToTextMs)),
      wireBytes: median(rs.map((r) => r.server.wireBytes)),
      format: rs[0].server.format + (rs[0].server.binary ? " (binary)" : " (base64 JSON)"),
      audioSeconds: rs[0].server.audioSeconds, got, orig: original[clip],
    });
  }
}

console.log("| Run | Clip | Runs | Release to text, median (min to max) | Upload body | Per minute of recording | Audio sent | Decodes | Speech kept | Loudness (sent vs clip) |");
console.log("|---|---|---|---|---|---|---|---|---|---|");
for (const r of rows) {
  const perMin = r.wireBytes / (r.clipSeconds / 60);
  console.log(`| ${r.label} | ${r.clip} | ${r.n} | ${Math.round(r.releaseToTextMs)} ms (${Math.round(r.minMs)} to ${Math.round(r.maxMs)}) | ` +
    `${(r.wireBytes / 1000).toFixed(1)} KB ${r.format} | ${(perMin / 1000).toFixed(1)} KB | ${r.got.seconds?.toFixed(2)} s of ${r.clipSeconds} s | ` +
    `${r.got.decodeError || r.got.seconds == null ? "NO" : "yes"} | ${r.got.speech?.toFixed(2)} s of ${r.orig.speech?.toFixed(2)} s | ` +
    `${r.got.lufs} vs ${r.orig.lufs} LUFS |`);
}
