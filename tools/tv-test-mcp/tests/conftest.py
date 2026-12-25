"""Shared fixtures and MockAdbRunner for android-tv-test-mcp tests."""

from __future__ import annotations

import struct
from pathlib import Path
from typing import Callable, Sequence

import pytest

from android_tv_test_mcp.adb import AdbBytesResult, AdbResult, assert_safe_adb_args
from android_tv_test_mcp.config import ServerConfig
from android_tv_test_mcp.tools import AndroidTvTestToolset


def make_minimal_png(width: int = 1920, height: int = 1080) -> bytes:
    """Create a minimal valid PNG header + IHDR chunk for unit tests."""
    sig = b"\x89PNG\r\n\x1a\n"
    ihdr_data = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    ihdr = struct.pack(">I", len(ihdr_data)) + b"IHDR" + ihdr_data + b"\x00\x00\x00\x00"
    iend = struct.pack(">I", 0) + b"IEND" + b"\xaeB\x60\x82"
    return sig + ihdr + iend


class MockAdbRunner:
    """Mock ADB runner that enforces assert_safe_adb_args and records all calls."""

    def __init__(self) -> None:
        self.calls: list[tuple[str, tuple[str, ...], str | None]] = []
        self.text_handler: Callable[[tuple[str, ...], str | None], AdbResult] | None = None
        self.bytes_handler: Callable[[tuple[str, ...], str | None], AdbBytesResult] | None = None
        self.stream_handler: Callable[[tuple[str, ...], str | None, float, int], tuple[list[str], bool]] | None = None

    def run_text(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        timeout_s: float = 15.0,
    ) -> AdbResult:
        assert_safe_adb_args(args)
        key = tuple(args)
        self.calls.append(("text", key, device))
        if self.text_handler is not None:
            return self.text_handler(key, device)
        return AdbResult(returncode=0, stdout="", stderr="")

    def run_bytes(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        timeout_s: float = 15.0,
    ) -> AdbBytesResult:
        assert_safe_adb_args(args)
        key = tuple(args)
        self.calls.append(("bytes", key, device))
        if self.bytes_handler is not None:
            return self.bytes_handler(key, device)
        return AdbBytesResult(returncode=0, stdout=make_minimal_png(), stderr="")

    def stream_lines(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        duration_s: float = 10.0,
        max_lines: int = 500,
    ) -> tuple[list[str], bool]:
        assert_safe_adb_args(args)
        key = tuple(args)
        self.calls.append(("stream", key, device))
        if self.stream_handler is not None:
            return self.stream_handler(key, device, duration_s, max_lines)
        return ([], False)


SAMPLE_UI_XML = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.example.tvapp" content-desc="" focusable="false" focused="false" clickable="false" enabled="true" selected="false" bounds="[0,0][1920,1080]">
    <node index="0" text="" resource-id="com.example.tvapp:id/card_youtube" class="android.widget.FrameLayout" package="com.example.tvapp" content-desc="" focusable="true" focused="true" clickable="true" enabled="true" selected="false" bounds="[100,200][400,400]">
      <node index="0" text="YouTube" resource-id="com.example.tvapp:id/card_title" class="android.widget.TextView" package="com.example.tvapp" content-desc="" focusable="false" focused="false" clickable="false" enabled="true" selected="false" bounds="[120,350][380,390]" />
    </node>
    <node index="1" text="" resource-id="com.example.tvapp:id/card_twitch" class="android.widget.FrameLayout" package="com.example.tvapp" content-desc="Twitch Live" focusable="true" focused="false" clickable="true" enabled="true" selected="false" bounds="[450,200][750,400]" />
    <node index="2" text="Settings" resource-id="com.example.tvapp:id/btn_settings" class="android.widget.Button" package="com.example.tvapp" content-desc="" focusable="true" focused="false" clickable="true" enabled="true" selected="false" bounds="[450,500][750,620]" />
  </node>
</hierarchy>
UI hierchary dumped to: /dev/tty
"""


@pytest.fixture
def tmp_config(tmp_path: Path) -> ServerConfig:
    apk_dir = tmp_path / "apks"
    apk_dir.mkdir()
    return ServerConfig(
        adb_path="adb",
        default_device="emulator-5554",
        allowed_packages=frozenset({"com.example.tvapp"}),
        output_dir=tmp_path / "out",
        apk_dir=apk_dir,
    )


@pytest.fixture
def mock_adb() -> MockAdbRunner:
    return MockAdbRunner()


@pytest.fixture
def toolset(tmp_config: ServerConfig, mock_adb: MockAdbRunner) -> AndroidTvTestToolset:
    return AndroidTvTestToolset(
        config=tmp_config,
        adb=mock_adb,
        sleep_fn=lambda _: None,
    )
