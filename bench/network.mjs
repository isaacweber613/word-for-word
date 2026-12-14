import net from "node:net";
import h2 from "node:http2";
import tls from "node:tls";
import fs from "node:fs";
import { once } from "node:events";
import { randomUUID } from "node:crypto";
import { execFileSync, spawn } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
const source = fs.readFileSync("app/src/androidTest/assets/speech15s.pcm");
const model = "microsoft/mai-transcribe-2.5";
const now = () => performance.now();
const at = async t => { if (t > now()) await sleep(t - now()); };
const dest = [
  ["openrouter.ai", "/api/v1/audio/transcriptions"],
  ["word-for-word.ynbsd6242.workers.dev", "/v1/transcriptions"],
];
const options = { provider: { options: {
  azure: { enhancedMode: { modelOptions: { transcribeStyle: "clean" } } },
  elevenlabs: { no_verbatim: true }, deepgram: { filler_words: false }, assemblyai: { disfluencies: false },
} } };
const profiles = [
  ["Baseline", "delay 0ms", "delay 0ms"],
  ["Upload lag", "delay 1000ms", "delay 0ms"],
  ["Download lag", "delay 0ms", "delay 1000ms"],
  ["Jitter", "delay 180ms 140ms 30% rate 128kbit", "delay 100ms 85ms 30% rate 512kbit"],
  ["Packet loss", "delay 55ms loss 3%", "delay 55ms loss 3%"],
  ["Blackout at Stop", "delay 40ms", "delay 40ms"],
  ["Slow upload", "delay 60ms rate 20kbit", "delay 40ms rate 256kbit"],
  ["Startup loss", "delay 40ms", "delay 40ms"],
  ["Mixed", "delay 85ms 45ms 20% loss 2% rate 96kbit", "delay 55ms 30ms 20% loss 1% rate 384kbit"],
  ["500 ms each way", "delay 500ms rate 96kbit", "delay 500ms rate 384kbit"],
];
const [mode, dir, profile] = process.argv.slice(2);
if (!["--check", "--live"].includes(mode)) throw Error("Use --check (HEAD only) or --live (240 paid transcriptions)");
const check = mode === "--check",
  k = Number(profile);
if (dir && fs.readlinkSync("/proc/self/ns/net") === fs.readlinkSync("/proc/1/ns/net")) throw Error("Expected private network");
let device;
if (!check) {
  device = process.env.WFW_TEST_DEVICE ?? "";
  if (!/^[a-f0-9]{64}$/.test(device) || !process.env.OPENROUTER_API_KEY) throw Error("missing test access");
}
// Relay TLS bytes without terminating encryption. Each child shapes only its own loopback.
function bridge(a, b) {
  for (const s of [a, b]) {
    s.setNoDelay(true);
    s.on("error", () => { a.destroy(); b.destroy(); });
  }
  a.pipe(b).pipe(a);
}

if (!dir) {
  const dir = fs.mkdtempSync("/tmp/wfw-net-");
  const servers = dest.map(([host], i) =>
    net.createServer(a => bridge(a, net.connect({ host, port: 443, family: 4 }))).listen(dir + "/" + i));
  try {
    const steps = check ? [4] : profiles.map((_, i) => i);
    await Promise.all(
      steps.map(async (k, idx) => {
        await sleep(idx * 330);
        const p = spawn("unshare", ["-n", "bash", "bench/network.sh", mode, dir, String(k)], { stdio: "inherit" });
        const [code] = await once(p, "exit");
        if (code !== 0) process.exitCode = 1;
      }),
    );
  } finally {
    await Promise.all(servers.map((s) => new Promise((resolve) => s.close(resolve))));
    fs.rmdirSync(dir);
  }
} else {
  function clip(i) {
    let seconds = i % 2 ? 6 : 2,
      start = Math.floor(((i * 1.113) % (15 - seconds)) * 16000) * 2;
    const args = "-v error -f s16le -ar 16000 -ac 1 -i pipe:0 -c:a libopus -b:a 24k -frame_duration 20 -page_duration 200000 -f ogg pipe:1";
    const bytes = execFileSync("ffmpeg", args.split(" "), { input: source.subarray(start, start + seconds * 32000) });
    let pages = [],
      pos = 0,
      last = 0;
    while (pos < bytes.length) {
      if (bytes.toString("ascii", pos, pos + 4) !== "OggS") throw Error("ogg");
      const n = bytes[pos + 26],
        granule = Number(bytes.readBigInt64LE(pos + 6));
      pos += 27;
      pos += n + bytes.subarray(pos, pos + n).reduce((s, b) => s + b, 0);
      // Keep headers with the first page. Save the last frame for stop.
      if (granule > 0 && granule / 48 + 20 < seconds * 1000) {
        pages.push({ at: granule / 48 + 20, data: bytes.subarray(last, pos) });
        last = pos;
      }
    }
    pages.push({ at: seconds * 1000, data: bytes.subarray(last) });
    return { pages, seconds, bytes };
  }
  const clips = check ? [{ seconds: 0 }] : Array.from({ length: 12 }, (_, i) => clip(i));
  // Each route gets one queue per direction. Odd queues carry outgoing traffic.
  function configure(drop = false) {
    const cmds = [1, 2, 3, 4].map(
      (n) => "qdisc change dev lo parent 1:" + n + " handle " + n + "0: netem " + (drop ? "loss 100%" : profiles[k][n % 2 ? 1 : 2]),
    );
    execFileSync("tc", ["-batch", "-"], { input: cmds.join("\n") + "\n" });
  }
  const drops = () =>
    JSON.parse(execFileSync("tc", ["-s", "-j", "qdisc", "show", "dev", "lo"]))
      .filter((q) => q.kind === "netem")
      .sort((a, b) => a.handle.localeCompare(b.handle))
      .map((q) => q.drops);
  function retrans() {
    const [fields, values] = fs
      .readFileSync("/proc/net/snmp", "utf8")
      .split("\n")
      .filter((l) => l.startsWith("Tcp:"))
      .map((l) => l.split(/ +/));
    return Number(values[fields.indexOf("RetransSegs")]);
  }
  async function setup(route, i) {
    const [host, path] = dest[route],
      sockets = [];
    const proxy = net.createServer((a) => {
      proxy.close();
      const b = net.connect(dir + "/" + route);
      sockets.push(a, b);
      bridge(a, b);
    });
    proxy.listen(20000 + route, "127.0.0.1");
    await once(proxy, "listening");
    return async (start) => {
      const { pages, seconds, bytes } = clips[i],
        stop = start + 1000 * seconds;
      const socket = net.connect(proxy.address().port, "127.0.0.1");
      socket.setNoDelay(true);
      const c = h2.connect("https://" + host, {
        createConnection: () => tls.connect({ socket, servername: host, ALPNProtocols: ["h2"] }),
      });
      c.on("error", () => {});
      c.setTimeout(20000, () => c.destroy(new Error("timeout")));
      try {
        await once(c, "connect");
        if (!c.socket.authorized || c.alpnProtocol !== "h2") throw Error("TLS");
        const setupMs = now() - start;
        const warm = c.request({ ":method": "HEAD", ":path": path });
        warm.on("error", () => {});
        warm.resume();
        warm.end();
        if (check) {
          const [headers] = await once(warm, "response");
          const status = headers[":status"];
          return { status, valid: route ? status === 204 : status > 0, ms: now() - start, setupMs };
        }
        const headers = {
          ":method": "POST",
          ":path": path,
          "content-type": route ? "audio/ogg" : "application/json",
          ...(route
            ? {
                "x-device-id": device,
                "x-recording-id": randomUUID(),
                "x-options": JSON.stringify({ model: "microsoft/mai-transcribe-2", ...options }),
              }
            : { authorization: "Bearer " + process.env.OPENROUTER_API_KEY, "x-title": "Word for Word" }),
        };
        await at(start + pages[0].at);
        const st = c.request(headers);
        let status = {};
        const result = [];
        st.on("response", h => { status = h; });
        st.on("data", b => result.push(b));
        const end = once(st, "end");
        end.catch(() => {});
        const [pre, post] = JSON.stringify({ model, input_audio: { data: "INSERTAUDIO", format: "ogg" }, ...options }).split(
          "INSERTAUDIO",
        );
        let carry = Buffer.alloc(0);
        if (!route) st.write(pre);
        for (let x = 0; x < pages.length; x++) {
          const p = pages[x],
            last = x === pages.length - 1;
          await at(start + p.at);
          let b = p.data;
          if (!route) {
            b = Buffer.concat([carry, b]);
            const n = last ? b.length : b.length - (b.length % 3);
            carry = b.subarray(n);
            b = b.toString("base64", 0, n) + (last ? post : "");
          }
          if (last) st.end(b);
          else st.write(b);
        }
        await end;
        const ms = now() - stop;
        const data = JSON.parse(Buffer.concat(result).toString());
        const out = {
          status: status[":status"], valid: status[":status"] === 200 && !!data?.text?.trim(),
          cost: data?.usage?.cost, seconds, bytes: bytes.length, setupMs, ms, edge: status["cf-ray"]?.split("-").pop(),
        };
        if (route) {
          out.model = status["x-model"];
          for (const key of ["account-ms", "prepare-ms", "body-ms", "worker-ms", "openrouter-ms", "openrouter-attempts", "reserve-ms"])
            out[key] = Number(status["x-" + key]);
        }
        return out;
      } finally {
        proxy.close();
        c.destroy();
        socket.destroy();
        sockets.forEach((s) => s.destroy());
      }
    };
  }
  async function run(i) {
    const p = profiles[k],
      id = k + "-" + i;
    const fns = await Promise.all([setup(0, i), setup(1, i)]);
    // Counters span both connections in this namespace, including late close packets.
    const initial = drops(),
      prior = retrans();
    configure(k === 7);
    const start = now();
    // Drop the initial handshake, or interrupt both directions across Stop.
    if (k === 7) setTimeout(() => configure(), 550);
    if (k === 5) setTimeout(() => {
      configure(true);
      setTimeout(() => configure(), 1000);
    }, clips[i].seconds * 1000 - 100);
    const order = (i + k) % 2 ? [0, 1] : [1, 0];
    const responses = await Promise.allSettled(order.map((x) => fns[x](start)));
    const [d, w] = [0, 1].map((x) => {
      const r = responses[order.indexOf(x)];
      return r.value ?? { valid: false, error: r.reason?.code ?? r.reason?.name };
    });
    const row = { id, profile: p[0], i, time: new Date(), d, w,
      drops: drops().map((x, i) => x - initial[i]), retrans: retrans() - prior };
    console.log(JSON.stringify(row));
    if (!d.valid || !w.valid || (!check && (w.model !== model || w["openrouter-attempts"] !== 1)))
      throw Error("inspect failed pair " + id);
  }
  if (!profiles[k]) throw Error("Start with bench/network.mjs");
  for (let i = 0; i < clips.length; i++) await run(i);
}
