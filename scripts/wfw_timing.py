"""Read one installation's dictation timings from PostHog. No audio or transcript access."""
import argparse
import json
import os
from datetime import datetime, timezone, timedelta
from pathlib import Path
import re
import sys
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

HOME = Path.home() / ".config" / "word-for-word"
CONFIG = HOME / "timing.json"
FIELDS = """$app_version live seconds sent_seconds compress_ms model method reason http_code
via streamed total_ms dns_ms before_tls_ms tls_ms connect_ms connect_attempts connect_failures
reused_connection before_send_ms send_attempts send_ms wait_ms worker_account_ms
worker_prepare_ms openrouter_roundtrip_ms error stop_to_text_ms stop_to_result_ms mic_drain_ms
protocol raw_ogg headers_elapsed_ms worker_elapsed_ms reply_clock_delta_ms
stop_to_send_ms response_read_ms worker_body_ms worker_reserve_ms client_rtt_ms openrouter_attempts openrouter_headers_ms""".split()
EVENTS = ["recording_started", "recording_canceled", "warm_timing", "upload_timing",
          "transcribed", "transcription_failed", "text_inserted"]


def api_key():
    if os.environ.get("WFW_POSTHOG_KEY"):
        return os.environ["WFW_POSTHOG_KEY"]
    # ConvertFrom-SecureString on Windows uses current-user DPAPI and UTF-16LE.
    import ctypes as c

    class Blob(c.Structure):
        _fields_ = [("size", c.c_uint32), ("data", c.c_void_p)]

    raw = bytes.fromhex((HOME / "posthog.dpapi").read_text(encoding="utf-8-sig").strip())
    buf = c.create_string_buffer(raw)
    encrypted, clear = Blob(len(raw), c.addressof(buf)), Blob()
    if not c.windll.crypt32.CryptUnprotectData(c.byref(encrypted), None, None, None, None, 1, c.byref(clear)):
        raise SystemExit("Cannot open the PostHog key with this Windows account.")
    try:
        return c.string_at(clear.data, clear.size).decode("utf-16-le")
    finally:
        c.memset(clear.data, 0, clear.size)
        c.windll.kernel32.LocalFree(c.c_void_p(clear.data))


def query(project, sql):
    url = f"https://us.posthog.com/api/projects/{int(project)}/query/"
    body = json.dumps({"query": {"kind": "HogQLQuery", "query": sql}, "refresh": "force_blocking"})
    key = api_key()
    if not re.fullmatch(r"phx_[A-Za-z0-9_-]+", key):
        raise SystemExit("Expected a PostHog personal read key.")
    req = Request(url, body.encode(), {"Content-Type": "application/json",
                                      "Authorization": "Bearer " + key})
    try:
        with urlopen(req, timeout=30) as response:
            return json.load(response)["results"]
    except HTTPError as exc:
        raise SystemExit(f"PostHog HTTP {exc.code}. Check project, query:read access and query syntax.") from None
    except (URLError, TimeoutError, KeyError, ValueError):
        raise SystemExit("PostHog did not return a timing report. Check the connection and retry.") from None


def link(project, when, duration):
    # Pair only on an unambiguous known upload. Never select the busiest or newest user.
    stamp = datetime.fromisoformat(when)
    if stamp.tzinfo is None:
        raise SystemExit("Specify the UTC offset or Z for the known upload time.")
    second = stamp.astimezone(timezone.utc).replace(microsecond=0, tzinfo=None)
    matches = query(project, f"""SELECT DISTINCT distinct_id FROM events
        WHERE timestamp >= '{second}' AND timestamp < '{second + timedelta(seconds=1)}'
        AND event = 'upload_timing' AND toString(properties.total_ms) = '{int(duration)}' LIMIT 2""")
    if len(matches) != 1:
        raise SystemExit("No unique installation matched. Configuration unchanged.")
    HOME.mkdir(parents=True, exist_ok=True)
    CONFIG.write_text(json.dumps({"project": int(project), "installation": matches[0][0]}), encoding="utf-8")
    print("Linked one installation.")


def fetch(count, at=None):
    config = json.loads(CONFIG.read_text(encoding="utf-8-sig"))
    install = config["installation"]
    if not re.fullmatch(r"[a-zA-Z0-9_-]+", install):
        raise SystemExit("Invalid installation ID.")
    columns = ", ".join("properties." + k for k in FIELDS)
    window = ""
    if at is not None:
        # Pick starts in the requested second, even when the recording is no longer recent.
        lower = datetime.fromtimestamp(at / 1000, timezone.utc).replace(tzinfo=None)
        window = f"AND timestamp >= '{lower}'"
    direction = "ASC" if at is not None else "DESC"
    rows = query(config["project"], f"""SELECT toString(timestamp), event, {columns}
        FROM events WHERE distinct_id = '{install}' AND event IN {tuple(EVENTS)}
        AND timestamp <= now() {window} ORDER BY timestamp {direction} LIMIT {max(40, count * 10)}""")
    events = []
    for timestamp, event, *values in (rows if at is not None else reversed(rows)):
        at = datetime.fromisoformat(timestamp)
        if at.tzinfo is None:
            at = at.replace(tzinfo=timezone.utc)
        events.append(dict(at=round(at.timestamp()*1000), event=event,
                           **{k: v for k, v in zip(FIELDS, values) if v is not None}))
    return events


def groups(events):
    # Events have no recording ID. Split at starts and terminal events. If PostHog is
    # still ingesting a row, show a partial report instead of borrowing a previous start.
    current = []
    for row in events:
        event = row["event"]
        if current and (event == "recording_started" or
                        (current[-1]["event"] == "transcribed" and event == "upload_timing")):
            yield current
            current = []
        current.append(row)
        if event in ("text_inserted", "recording_canceled", "transcription_failed"):
            yield current
            current = []
    if current:
        yield current


def local(ms):
    return datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="milliseconds")


def router_details(upload):
    # A local, timing-only result from the signed-in Chrome helper. Never trust a
    # different phone/request with the same clock time.
    path = HOME / "router" / f"{upload['at']}.json"
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        if (data["uploadMs"] != upload["total_ms"] or
                data["roundTripMs"] != upload["openrouter_roundtrip_ms"]):
            return None
        routing, provider = data["routingMs"], data["providerMs"]
        if not all(type(v) is int and v >= 0 for v in (routing, provider)):
            return None
        remainder = int(data["roundTripMs"]) - routing - provider
        if remainder < 0 or not re.fullmatch(r"[a-zA-Z0-9 ._-]+", data["provider"]):
            return None
        return (f"  OpenRouter routing {routing} ms, {data['provider']} provider {provider} ms, "
                f"{remainder} ms outside those measurements within the round trip.")
    except (OSError, ValueError, KeyError, TypeError):
        return None


def path_times(rows, upload):
    # The Worker's HEAD timestamp falls between sending the probe and receiving its headers.
    # Cancel clock skew with that interval. Never assume the two directions take equal time.
    probes = [r for r in rows if r["event"] == "warm_timing"]
    if len(probes) != 1 or probes[0]["at"] > upload["at"]:
        return None
    probe = probes[0]
    if any("reply_clock_delta_ms" not in r for r in (probe, upload)):
        return None
    wait, elapsed = (int(upload.get(k, -1)) for k in ("wait_ms", "worker_elapsed_ms"))
    span = int(probe.get("headers_elapsed_ms", -1))
    if min(wait, elapsed, span) < 0:
        return None
    delta = int(upload["reply_clock_delta_ms"]) - int(probe["reply_clock_delta_ms"])
    lo, hi = max(0, delta), min(wait, delta + span)
    if lo > hi:
        return None  # Inconsistent clocks or an unrelated probe.
    before = wait - elapsed
    return (f"  Estimated after final send, assuming stable clocks: before Worker entry "
            f"{max(0, before-hi)}-{max(0, before-lo)} ms, after Worker exit {lo}-{hi} ms.")


def report(rows):
    by = {r["event"]: r for r in rows}
    start, done, typed = (by.get(k) for k in ("recording_started", "transcribed", "text_inserted"))
    uploads = [r for r in rows if r["event"] == "upload_timing"]
    version = rows[-1].get("$app_version", "?")
    lines = [f"{local(rows[0]['at'])}  Word for Word {version}"]
    stop = None
    if "recording_canceled" in by:
        lines.append("Recording canceled.")
    elif "transcription_failed" in by:
        failure = by["transcription_failed"]
        lines.append(f"Failed: {failure.get('reason')} (HTTP {failure.get('http_code')}).")
    elif start and str(start.get("live")).lower() == "true":
        lines.append("Live dictation. Pieces may be inserted during speech.")
    elif start and done and typed and "seconds" in done:
        # Older builds only reported audio duration rounded to 0.1 s.
        measured = int(typed.get("stop_to_text_ms", -1))
        stop = typed["at"] - measured if measured >= 0 else start["at"] + round(float(done["seconds"]) * 1000)
        wait = typed["at"] - stop
        if wait >= 0:
            lines.append(f"{'Measured' if measured >= 0 else 'Estimated'} stop to text: {wait} ms. Recorded {done['seconds']} s. "
                         f"Text event {local(typed['at'])} ({typed.get('method', '?')}).")
            # Only subtract a known, single request. The balance is not all app or Worker work.
            if len(uploads) == 1:
                u = uploads[0]
                reply = int(u.get("wait_ms", -1))
                external = reply if u.get("via") == "openrouter" else int(u.get("openrouter_roundtrip_ms", -1))
                if 0 <= external <= reply <= wait and int(u.get("send_attempts", 1)) == 1:
                    lines.append(f"Stop to text excluding OpenRouter time: {wait-external} ms "
                                 "(includes phone network and any unexplained delay).")
            result = int(done.get("stop_to_result_ms", -1))
            if 0 <= result <= measured:
                lines.append(f"Last microphone read and handoff {done.get('mic_drain_ms', '?')} ms. "
                             f"Stop to result {result} ms, then {measured-result} ms to insert.")
        else:
            stop = None
    if stop is None and rows[-1]["event"] not in ("recording_canceled", "transcription_failed"):
        lines.append("Stop to text unavailable. Events may still be arriving.")
        if typed:
            lines.append(f"Text event {local(typed['at'])}.")
    if done:
        lines.append(f"Model {done.get('model', '?')}. Compression {done.get('compress_ms', '?')} ms. "
                     f"Audio sent {done.get('sent_seconds', '?')} s.")
    if not uploads and (typed or done):
        lines.append("Upload timing unavailable.")
    for r in rows:
        if r["event"] not in ("warm_timing", "upload_timing"):
            continue
        warm = r["event"] == "warm_timing"
        label = "Warm-up (parallel)" if warm else "Upload"

        def num(k):
            return int(r.get(k, -1))

        def val(k):
            return str(num(k)) if num(k) >= 0 else "-"

        reused = str(r.get("reused_connection")).lower() == "true"
        connection = "reused" if reused else "new"
        lines.append(f"{label}: {val('total_ms')} ms, {connection} connection, "
                     f"connection attempts {val('connect_attempts')}, failures {val('connect_failures')}, "
                     f"sends {val('send_attempts')}.")
        if not reused:
            lines.append(f"  DNS {val('dns_ms')} ms. Connect {val('connect_ms')} ms "
                         f"(before TLS {val('before_tls_ms')} ms, TLS encryption {val('tls_ms')} ms).")
        if r.get("error"):
            lines.append(f"  Error: {r['error']}")
        if warm:
            continue
        if r.get("protocol"):
            lines.append(f"  {r['protocol']}, " + ("raw Ogg." if str(r.get("raw_ogg")).lower() == "true" else "JSON."))
        if num("response_read_ms") >= 0:
            lines.append(f"  Reading reply {val('response_read_ms')} ms.")
        lines.append(f"  Before sending {val('before_send_ms')} ms, sending {val('send_ms')} ms "
                     f"(can overlap speech), waiting for reply {val('wait_ms')} ms.")
        if stop and len(uploads) == 1 and 0 <= num("stop_to_send_ms") <= measured:
            sent = num("stop_to_send_ms")
            lines.append(f"  After stop: {sent} ms through final send, {measured-sent} ms until text.")
        elif stop and len(uploads) == 1 and min(num(k) for k in ("total_ms", "before_send_ms", "send_ms")) >= 0:
            send = r["at"] - num("total_ms") + num("before_send_ms")
            sent = send + num("send_ms")
            if stop <= sent <= typed["at"]:
                lines.append(f"  After stop (estimated): {max(0, send-stop)} ms before send, "
                             f"{sent-max(send, stop)} ms sending, {typed['at']-sent} ms until text.")
        keys = ("worker_account_ms", "worker_prepare_ms", "openrouter_roundtrip_ms")
        if r.get("via") == "openrouter" and num("wait_ms") >= 0:
            lines.append(f"  OpenRouter time (direct, after upload): {val('wait_ms')} ms.")
        elif num(keys[2]) >= 0:
            lines.append(f"  OpenRouter time (external): {val(keys[2])} ms.")
        if min(num(k) for k in keys) >= 0:
            lines.append(f"  Cloudflare account {val(keys[0])} ms (may overlap upload), "
                         f"preparation {val(keys[1])} ms.")
            if num("worker_reserve_ms") >= 0:
                lines.append(f"  Worker reading upload {val('worker_body_ms')} ms (may include speech). "
                             f"Reservation within preparation {val('worker_reserve_ms')} ms. "
                             f"Phone to edge TCP round-trip estimate {val('client_rtt_ms')} ms (not additive).")
            headers = num("openrouter_headers_ms")
            if 0 <= headers <= num(keys[2]):
                lines.append(f"  OpenRouter attempts {val('openrouter_attempts')}, {headers} ms through final headers, "
                             f"{num(keys[2])-headers} ms reading final body.")
            details = router_details(r)
            if details:
                lines.append(details)
            paths = path_times(rows, r) if start and len(uploads) == 1 else None
            if paths:
                lines.append(paths)
            elif num("wait_ms") >= 0:
                # Worker elapsed can include speech. Subtracting it gives a lower bound only.
                worker = max(num("worker_elapsed_ms"), sum(num(k) for k in keys))
                lines.append(f"  At least {max(0, num('wait_ms')-worker)} ms of reply wait unexplained.")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--link", nargs=3, metavar=("PROJECT", "UPLOAD_TIME", "TOTAL_MS"))
    parser.add_argument("-n", "--count", type=int, default=1, help="number of recent dictations")
    parser.add_argument("--at", help="recording start as HH:MM:SS today or ISO date and time (local by default)")
    parser.add_argument("--json", action="store_true", help="show only timing event fields")
    args = parser.parse_args()
    if args.link:
        return link(*args.link)
    if args.count < 1:
        parser.error("count must be positive")
    at = None
    if args.at:
        if args.count != 1:
            parser.error("Use either --at or --count.")
        value = args.at
        if re.fullmatch(r"\d{2}:\d{2}:\d{2}", value):
            value = f"{datetime.now().date()}T{value}"
        try:
            at = int(datetime.fromisoformat(value).timestamp()) * 1000
        except ValueError:
            parser.error("Expected HH:MM:SS or an ISO date and time.")
    takes = list(groups(fetch(args.count, at)))
    if at is None:
        takes = takes[-args.count:][::-1]
    else:
        takes = [t for t in takes if t[0]["event"] == "recording_started" and at <= t[0]["at"] < at + 1000]
        if len(takes) != 1:
            raise SystemExit("No unique recording start in that second. Check the time or pending events.")
    if not takes:
        raise SystemExit("No timing events for the linked installation.")
    if args.json:
        print(json.dumps(takes, indent=2))
    else:
        print("\n\n".join(map(report, takes)))
        print("Latest available in PostHog. Events can arrive out of order or several minutes late.")


if __name__ == "__main__":
    try:
        main()
    except FileNotFoundError:
        sys.exit("Missing local configuration. Set up PostHog read access and link one installation.")
