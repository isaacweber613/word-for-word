// Read only the visible timing fields in OpenRouter Logs using the official Chrome
// extension in the Codex Node REPL. Never export the generation, credentials or audio.
import { execFileSync } from "node:child_process";
import { mkdir, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const script = fileURLToPath(new URL("./wfw_timing.py", import.meta.url));

export function matchRequest(rows, detail) {
  const uploads = rows.filter(e => e.event === "upload_timing");
  const done = rows.find(e => e.event === "transcribed");
  const upload = uploads[0];
  if (uploads.length !== 1 || upload.send_attempts !== 1 || upload.via !== "server" ||
      !done?.model || !Number.isFinite(done.sent_seconds) || !(upload.openrouter_roundtrip_ms > 0)) {
    throw Error("Need one complete, single-send Cloudflare upload.");
  }
  const sent = upload.at - upload.total_ms + upload.before_send_ms + upload.send_ms;
  const received = sent + upload.wait_ms;
  if (!(sent < received && received <= upload.at)) throw Error("Incomplete upload timings.");
  if (!detail) return { sent, received };
  const created = Date.parse(detail.created);
  const model = detail.model;
  if (!(created >= sent && created <= received) || detail.type !== "stt" ||
      !(model === done.model || model?.startsWith(done.model + "-")) ||
      !Number.isFinite(detail.audio) || Math.abs(detail.audio - done.sent_seconds) > 1 ||
      detail.cancelled || detail.statuses?.length !== 1 || detail.statuses[0] !== 200) {
    throw Error("No unique successful provider match. Check timing, model, duration or retries.");
  }
  const { routingMs, providerMs, provider } = detail;
  if (![routingMs, providerMs].every(n => Number.isInteger(n) && n >= 0) ||
      !provider || !/^[a-zA-Z0-9 ._-]+$/.test(provider) ||
      routingMs + providerMs > upload.openrouter_roundtrip_ms) {
    throw Error("Provider timings missing or inconsistent with the round trip.");
  }
  return { routingMs, providerMs, provider, uploadMs: upload.total_ms,
           roundTripMs: upload.openrouter_roundtrip_ms };
}

export async function inspect(chrome, at) {
  const args = ["-I", script, ...(at ? ["--at", at] : [])];
  const run = (...flags) => execFileSync("python", [...args, ...flags], { encoding: "utf8", windowsHide: true });
  const [rows] = JSON.parse(run("--json"));
  const { sent, received } = matchRequest(rows);
  const url = new URL("https://openrouter.ai/logs");
  url.searchParams.set("from", new Date(Math.floor(sent / 1000) * 1000).toISOString());
  url.searchParams.set("to", new Date(Math.ceil(received / 1000) * 1000).toISOString());
  url.searchParams.set("date_preset", "custom_range");
  const tab = await chrome.tabs.new();
  try {
    await tab.goto(url.href);
    const page = tab.playwright;
    const row = page.getByRole("cell", { name: "Word for Word server", exact: true });
    await row.first().waitFor({state: "visible"});
    if (await row.count() !== 1) throw Error("Multiple Word for Word requests in this interval.");
    const request = page.getByRole("row").filter({has: row}).last();
    await request.getByRole("cell", {name: /^\d+(\.\d+)? s$/}).first().click();
    await page.getByRole("heading", {name: "Provider Responses"}).waitFor({state:"visible"});
    const panel = page.getByRole("button", { name: "Generation Data Raw JSON" });
    await panel.waitFor({state: "visible"});
    if (await panel.getAttribute("aria-expanded") !== "true") {
      await panel.press("Enter", {timeout: 10000});
    }
    await page.locator("pre").waitFor({state:"visible", timeout:10000});
    const detail = await page.locator("pre").evaluate(el => {
      const g = JSON.parse(el.innerText);
      return { type: g.api_type, created: g.created_at, model: g.model,
               provider: g.provider_name, providerMs: g.latency, routingMs: g.router_latency,
               cancelled: g.cancelled, audio: g.stt_audio_input_duration,
               statuses: g.provider_responses?.map(p => p.status) };
    });
    const result = matchRequest(rows, detail);
    const dir = join(homedir(), ".config", "word-for-word", "router");
    await mkdir(dir, { recursive: true });
    const upload = rows.find(e => e.event === "upload_timing");
    await writeFile(join(dir, upload.at + ".json"), JSON.stringify(result), {mode: 0o600});
    return result;
  } finally {
    await tab.close();
  }
}
