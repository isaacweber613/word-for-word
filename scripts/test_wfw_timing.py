"""Run with python -m unittest discover -s scripts -p test_wfw_timing.py."""
import json
import tempfile
from pathlib import Path
from unittest import TestCase
from unittest.mock import patch
import wfw_timing as timing


def event(at, name, **props):
    return dict(at=1600000000000 + at, event=name, **props)


class Timings(TestCase):
    def test_external_time_is_separate_and_missing_or_ambiguous_data_is_not_subtracted(self):
        upload = event(4778, "upload_timing", via="server", wait_ms=824, worker_account_ms=87,
                       worker_prepare_ms=32, openrouter_roundtrip_ms=351)
        rows = [event(0, "recording_started"), upload, event(4780, "transcribed", seconds=3.8),
                event(4781, "text_inserted")]
        report = timing.report(rows)
        self.assertIn("OpenRouter time (external): 351 ms", report)
        self.assertIn("excluding OpenRouter time: 630 ms", report)
        self.assertIn("At least 354 ms", report)
        self.assertNotIn("excluding OpenRouter", timing.report([upload, *rows]))
        del upload["openrouter_roundtrip_ms"]
        self.assertNotIn("excluding OpenRouter", timing.report(rows))
        upload["via"] = "openrouter"
        self.assertIn("excluding OpenRouter time: 157 ms", timing.report(rows))

    def test_clock_offset_cancels_without_assuming_equal_network_directions(self):
        probe = event(1, "warm_timing", headers_elapsed_ms=60, reply_clock_delta_ms=-510)
        post = event(2, "upload_timing", wait_ms=2400, worker_elapsed_ms=550, reply_clock_delta_ms=-480)
        paths = timing.path_times([probe], post)
        self.assertIn("before Worker entry 1760-1820 ms, after Worker exit 30-90 ms", paths)
        post.update(worker_elapsed_ms=9000)
        self.assertIn("before Worker entry 0-0 ms", timing.path_times([probe], post))
        self.assertIsNone(timing.path_times([probe, probe], post))
        post.update(reply_clock_delta_ms=2000)
        self.assertIsNone(timing.path_times([probe], post))

    def test_measured_stop_overrides_rounded_audio_and_nested_times_do_not_add(self):
        rows = [event(0, "recording_started"),
                event(1700, "upload_timing", worker_account_ms=40, worker_body_ms=970,
                      worker_prepare_ms=35, worker_reserve_ms=34, wait_ms=650, client_rtt_ms=60, stop_to_send_ms=19,
                      openrouter_roundtrip_ms=320, openrouter_headers_ms=315, openrouter_attempts=1),
                event(1701, "transcribed", seconds=1, mic_drain_ms=5, stop_to_result_ms=670),
                event(1710, "text_inserted", stop_to_text_ms=679)]
        report = timing.report(rows)
        for part in ("Measured stop to text: 679 ms", "9 ms to insert", "5 ms reading final body",
                     "19 ms through final send, 660 ms until text", "Reservation within preparation 34 ms", "At least 255 ms"):
            self.assertIn(part, report)

    def test_streaming_and_warmup_not_added_to_wait(self):
        rows = [event(0, "recording_started"),
                event(500, "warm_timing", total_ms=500, reused_connection=True),
                event(5200, "upload_timing", total_ms=5100, before_send_ms=50,
                      send_ms=3950, wait_ms=1100, reused_connection=True,
                      worker_account_ms=20, worker_prepare_ms=50, openrouter_roundtrip_ms=300),
                event(5201, "transcribed", seconds=4),
                event(5210, "text_inserted")]
        result = timing.report(rows)
        self.assertIn("stop to text: 1210 ms", result)
        self.assertIn("0 ms before send, 100 ms sending, 1110 ms until text", result)
        self.assertIn("At least 730 ms", result)
        self.assertNotIn("DNS -", result)

    def test_late_start_does_not_attach_to_previous_completed_recording(self):
        rows = [event(0, "recording_started"), event(10, "transcribed"),
                event(11, "text_inserted"), event(20, "upload_timing", wait_ms=331)]
        takes = list(timing.groups(rows))
        self.assertEqual(len(takes), 2)
        self.assertIn("Stop to text unavailable", timing.report(takes[-1]))
        self.assertNotIn("Cloudflare account", timing.report(takes[-1]))

    def test_slow_setup_overlaps_speech(self):
        rows = [event(0, "recording_started"),
                event(6000, "upload_timing", total_ms=5000, before_send_ms=3200,
                      send_ms=5, wait_ms=1795, connect_ms=3000, tls_ms=900),
                event(6001, "transcribed", seconds=2),
                event(6005, "text_inserted")]
        result = timing.report(rows)
        self.assertIn("2200 ms before send, 5 ms sending, 1800 ms until text", result)
        self.assertIn("TLS encryption 900 ms", result)

    def test_retry_is_one_recording(self):
        rows = [event(0, "recording_started"),
                event(1500, "upload_timing", error="IOException"),
                event(2200, "upload_timing"), event(2201, "transcribed", seconds=1),
                event(2202, "text_inserted")]
        self.assertEqual(len(list(timing.groups(rows))), 1)
        self.assertNotIn("After stop (estimated)", timing.report(rows))

    @patch("wfw_timing.query", return_value=[["a"], ["b"]])
    def test_link_refuses_ambiguous_installation(self, query):
        with self.assertRaisesRegex(SystemExit, "No unique installation"):
            timing.link("1", "2020-01-01T01:00:00Z", "900")

    def test_router_details_only_for_matching_upload(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(timing, "HOME", Path(tmp)):
            upload = event(123, "upload_timing", total_ms=700, openrouter_roundtrip_ms=490)
            path = Path(tmp) / "router" / f"{upload['at']}.json"
            path.parent.mkdir()
            info = dict(routingMs=350, providerMs=100, provider="Azure", uploadMs=700, roundTripMs=490)
            path.write_text(json.dumps(info))
            self.assertIn("40 ms outside", timing.router_details(upload))
            for change in ({"uploadMs": 701}, {"roundTripMs": 491}, {"providerMs": 141},
                           {"routingMs": None}, {"provider": "invalid\nvalue"}):
                path.write_text(json.dumps({**info, **change}))
                self.assertIsNone(timing.router_details(upload))
