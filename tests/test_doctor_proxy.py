"""Test the doctor's network checks without making real requests."""

import os
import tempfile
import unittest
from unittest.mock import Mock, patch
import urllib.error

from server_modules import load


os.environ.setdefault("HT_STATE", tempfile.mkdtemp(prefix="tubehaus-test-"))
os.environ.setdefault("HT_YT_PROXY", "")
os.environ.setdefault("HT_WARP_ROTATE", "0")


class DoctorProxy(unittest.TestCase):
    def run_doctor(self, *, proxy, warp, status, broken_proxy=False, broken_youtube=False):
        opener = Mock()

        def open_request(url, timeout):
            if "cdn-cgi/trace" in url:
                if broken_proxy:
                    raise OSError("connection refused")
                return Mock(read=Mock(return_value=f"warp={status}\nip=192.0.2.1\n".encode()))
            if broken_youtube:
                raise OSError("connection refused")
            return Mock(read=Mock(return_value=b""))

        opener.open.side_effect = open_request
        with tempfile.TemporaryDirectory() as state:
            fakes = {
                "env": lambda name, default: "1" if warp else "0",
                "YT_PROXY": proxy,
                "YT_WAY": proxy,
                "YT_FROM": "",
                "YT": opener,
                "YTDLP": "",
                "WHISPER_BIN": "",
                "WHISPER_MODEL": "",
                "STATE": state,
                "eng_search": lambda query, language, country: [{"title": "example"}],
                "eng_video": lambda video_id: {
                    "adaptiveFormats": [{"type": "audio/webm", "url": "fixture"}],
                },
                "gv_open": lambda url, byte_range, timeout: Mock(read=Mock(return_value=b"x" * 10000)),
            }
            ts = load("tubehaus_doctor")
            for name, fake in fakes.items():
                setattr(ts, name, fake)
            with patch("builtins.print"):
                return ts.doctor()

    def test_custom_proxy_can_pass_with_warp_off(self):
        self.assertEqual(self.run_doctor(proxy="proxy:8080", warp=False, status="off"), 0)

    def test_warp_proxy_requires_an_active_tunnel(self):
        self.assertEqual(self.run_doctor(proxy="proxy:8080", warp=True, status="off"), 1)
        self.assertEqual(self.run_doctor(proxy="proxy:8080", warp=True, status="on"), 0)

    def test_unreachable_custom_proxy_fails(self):
        self.assertEqual(
            self.run_doctor(proxy="proxy:8080", warp=False, status="off", broken_proxy=True), 1
        )

    def test_youtube_failure_through_working_proxy_is_required(self):
        self.assertEqual(
            self.run_doctor(proxy="proxy:8080", warp=False, status="off", broken_youtube=True), 1
        )
