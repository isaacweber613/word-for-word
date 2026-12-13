import test from "node:test";
import assert from "node:assert/strict";
import { matchRequest } from "./wfw_router.mjs";

const upload = { event: "upload_timing", via: "server", send_attempts: 1, at: 5000,
  total_ms: 3000, before_send_ms: 100, send_ms: 2000, wait_ms: 895, openrouter_roundtrip_ms: 700 };
const rows = [upload, {event: "transcribed", model: "test/stt", sent_seconds: 3.8}];
const detail = {created: new Date(4200).toISOString(), model: "test/stt-20261203",
  provider: "Azure", providerMs: 250, routingMs: 400, audio: 4, statuses: [200], type: "stt"};

test("matches within the reply window and retains only timing metadata", () => {
  assert.deepEqual(matchRequest(rows), {sent: 4100, received: 4995});
  assert.deepEqual(matchRequest(rows, {...detail, extra: "ignore"}), {
    routingMs: 400, providerMs: 250, provider: "Azure", uploadMs: 3000, roundTripMs: 700
  });
});

test("does not attribute a different request, partial data or retry", () => {
  for (const invalid of [{model: "other"}, {created: new Date(4099).toISOString()},
      {audio: 8}, {type: "other"}, {cancelled: true}, {statuses: [500, 200]},
      {statuses: [403]}, {routingMs: null}, {routingMs: 451}]) {
    assert.throws(() => matchRequest(rows, {...detail, ...invalid}));
  }
  assert.throws(() => matchRequest([...rows, upload], detail));
  assert.throws(() => matchRequest([{...upload, send_attempts: 2}, rows[1]], detail));
});
