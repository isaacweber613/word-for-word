// A stand-in for Word for Word's server (and OpenRouter) for the latency bench (bench/README.md).
// Never calls a real transcription model: it answers each recording with a saved response for the
// clip being played, after the delays a phone on a mobile network would see:
//
//   upload   every body byte crosses a simulated uplink of --uplink-kbps, in the order and at the
//            moment the phone sent it, so a body sent while the person is still talking is mostly
//            across before they stop, and a body sent all at once after the stop waits its turn.
//   latency  --rtt-ms: half on the way up, half on the way back.
//   model    --model-base-ms + --model-ms-per-s for each second of audio the request carries.
//
// It also records what arrived: body bytes on the wire, the audio format and length, and the audio
// itself (bench/out/<label>/), so bench/analyze.mjs can check the audio is decodable and compare its
// length and loudness with the original clip.
//
//   node bench/fake-server.mjs [--port 8799] [--uplink-kbps 5400] [--rtt-ms 60]
//        [--model-base-ms 730] [--model-ms-per-s 2] [--accept-binary]
//
// The defaults come from the app's own upload_timing events in PostHog (last 30 days to 2026-12-07,
// 1,193 Ogg uploads through Word for Word's server; see bench/README.md): the server's answer took
// 834 ms median after the body was written, growing about 6 ms per audio second; uploads ran at
// 5.4 Mbit/s median (1.7 Mbit/s at the slowest 10%); a new connection took 122 ms median (894 ms at
// the slowest 10%), about 60 ms of round trip.
//
// Control (from the bench test): POST /bench/clip?name=clip60s&label=baseline picks the response for
// the next recordings and where to save them; GET /bench/last returns the last request's numbers.
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const arg = (name, fallback) => {
  const i = process.argv.indexOf("--" + name);
  return i < 0 ? fallback : process.argv[i + 1];
};
const flag = (name) => process.argv.includes("--" + name);
const PORT = Number(arg("port", 8799));
const UPLINK_BPS = Number(arg("uplink-kbps", 5400)) * 1000 / 8; // bytes per second
const RTT_MS = Number(arg("rtt-ms", 60));
const MODEL_BASE_MS = Number(arg("model-base-ms", 730));
const MODEL_MS_PER_S = Number(arg("model-ms-per-s", 2));
// The new server's binary upload (audio/ogg body); off mimics the live server, which takes only JSON.
const ACCEPT_BINARY = flag("accept-binary");

const responses = JSON.parse(fs.readFileSync(path.join(here, "responses.json"), "utf8"));
let clip = "clip10s", label = "run", count = 0, last = null;

/** Seconds of audio in an Ogg Opus file: the last page's granule minus the pre-skip, at 48 kHz. */
function oggSeconds(b) {
  if (b.length < 47 || b.toString("latin1", 0, 4) !== "OggS") return null;
  const preSkip = b.readUInt16LE(27 + b[26] + 10); // OpusHead: magic (8), version, channels, then pre-skip
  let i = 0, granule = 0n;
  while (i + 27 <= b.length && b.toString("latin1", i, i + 4) === "OggS") {
    const segs = b[i + 26];
    let len = 27 + segs;
    for (let s = 0; s < segs; s++) len += b[i + 27 + s];
    granule = b.readBigInt64LE(i + 6);
    i += len;
  }
  return Math.max(0, Number(granule) - preSkip) / 48000;
}

function audioOf(req, body) {
  const type = (req.headers["content-type"] || "").split(";")[0];
  if (type.startsWith("audio/")) {
    return { format: type.slice(6), bytes: body, options: JSON.parse(req.headers["x-options"] || "{}"), binary: true };
  }
  const json = JSON.parse(body.toString("utf8"));
  return { format: json.input_audio?.format, bytes: Buffer.from(json.input_audio?.data || "", "base64"), options: json, binary: false };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, "http://x");
  if (url.pathname === "/bench/clip" && req.method === "POST") {
    clip = url.searchParams.get("name") || clip;
    label = url.searchParams.get("label") || label;
    fs.mkdirSync(path.join(here, "out", label), { recursive: true });
    res.end("ok");
    return req.resume();
  }
  if (url.pathname === "/bench/last") {
    res.setHeader("Content-Type", "application/json");
    return res.end(JSON.stringify(last));
  }
  if (req.method === "HEAD") {
    // The live server answers the app's warm-up HEAD with 404; the new one says it takes binary audio.
    if (ACCEPT_BINARY) res.writeHead(204, { "X-Accepts-Audio": "ogg" }); else res.writeHead(404);
    return res.end();
  }
  if (req.method !== "POST") { res.writeHead(404); return res.end(); }

  // The simulated uplink: each chunk starts crossing when it was sent or when the one before has
  // crossed, whichever is later.
  const started = performance.now();
  let linkFree = started, wire = 0;
  const chunks = [];
  const firstByteAt = [];
  req.on("data", (c) => {
    const now = performance.now();
    if (!firstByteAt.length) firstByteAt.push(now);
    linkFree = Math.max(linkFree, now) + c.length / UPLINK_BPS * 1000;
    wire += c.length;
    chunks.push(c);
  });
  req.on("end", () => {
    const endedAt = performance.now();
    const body = Buffer.concat(chunks);
    let audio;
    try { audio = audioOf(req, body); } catch {
      res.writeHead(400, { "Content-Type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "The request isn't valid JSON." } }));
    }
    if (audio.binary && !ACCEPT_BINARY) {
      res.writeHead(400, { "Content-Type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "The request isn't valid JSON." } }));
    }
    const seconds = audio.format === "ogg" ? oggSeconds(audio.bytes)
      : audio.format === "wav" ? (audio.bytes.length - 44) / 32000 : null;
    const modelMs = MODEL_BASE_MS + MODEL_MS_PER_S * (seconds ?? 0);
    // Body across the uplink and half the round trip up; the model; half the round trip back.
    const answerAt = linkFree + RTT_MS / 2 + modelMs + RTT_MS / 2;
    const n = ++count;
    const file = path.join(here, "out", label, `${String(n).padStart(3, "0")}-${clip}.${audio.format}`);
    fs.writeFileSync(file, audio.bytes);
    last = {
      n, clip, label, format: audio.format, binary: audio.binary,
      wireBytes: wire, headerBytes: Object.entries(req.headers).reduce((s, [k, v]) => s + k.length + String(v).length + 4, 0),
      audioBytes: audio.bytes.length, audioSeconds: seconds,
      sendMs: Math.round(endedAt - (firstByteAt[0] ?? started)),
      uplinkDoneAfterEndMs: Math.round(linkFree - endedAt), modelMs: Math.round(modelMs),
      model: audio.options.model, language: audio.options.language ?? null, file: path.relative(here, file),
    };
    fs.appendFileSync(path.join(here, "out", "requests.jsonl"), JSON.stringify(last) + "\n");
    const text = responses[clip] ?? "";
    setTimeout(() => {
      res.writeHead(200, { "Content-Type": "application/json", "X-Model": audio.options.model || "microsoft/mai-transcribe-2" });
      res.end(JSON.stringify({ text }));
    }, Math.max(0, answerAt - performance.now()));
  });
});
server.keepAliveTimeout = 120_000;
server.requestTimeout = 0;
server.listen(PORT, "127.0.0.1", () =>
  console.log(`fake server on :${PORT} uplink ${UPLINK_BPS * 8 / 1000} kbit/s, rtt ${RTT_MS} ms, model ${MODEL_BASE_MS} ms + ${MODEL_MS_PER_S} ms/s${ACCEPT_BINARY ? ", binary audio" : ""}`));
