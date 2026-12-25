"""Unit tests for sync, logs, diagnostics, screenshot, and lifecycle tools."""

from __future__ import annotations

from android_tv_test_mcp.adb import AdbResult
from android_tv_test_mcp.config import ServerConfig
from android_tv_test_mcp.tools import AndroidTvTestToolset
from tests.conftest import MockAdbRunner, SAMPLE_UI_XML


def test_wait_for_element_polls_until_present(tmp_config: ServerConfig, mock_adb: MockAdbRunner) -> None:
    calls = {"n": 0}
    clock = {"t": 0.0}

    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        calls["n"] += 1
        if calls["n"] < 3:
            return AdbResult(0, "<hierarchy></hierarchy>", "")
        return AdbResult(0, SAMPLE_UI_XML, "")

    mock_adb.text_handler = handler
    ts = AndroidTvTestToolset(
        config=tmp_config,
        adb=mock_adb,
        sleep_fn=lambda d: clock.__setitem__("t", clock["t"] + d),
        monotonic_fn=lambda: clock["t"],
    )
    res = ts.wait_for_element({"text": "Settings", "timeout_s": 5.0, "poll_interval_ms": 200})
    assert res["matched"] is True
    assert res["polls"] == 3
    assert res["element"]["label"] == "Settings"


def test_wait_for_activity_times_out(tmp_config: ServerConfig, mock_adb: MockAdbRunner) -> None:
    clock = {"t": 0.0}
    mock_adb.text_handler = lambda args, dev: AdbResult(
        0, "mResumedActivity: ActivityRecord{1 u0 com.other.app/.Main t1}", ""
    )
    ts = AndroidTvTestToolset(
        config=tmp_config,
        adb=mock_adb,
        sleep_fn=lambda d: clock.__setitem__("t", clock["t"] + d),
        monotonic_fn=lambda: clock["t"],
    )
    res = ts.wait_for_activity({"package": "com.example.tvapp", "timeout_s": 1.0, "poll_interval_ms": 500})
    assert res["matched"] is False
    assert res["timed_out"] is True


def test_capture_screenshot_saves_inside_sandbox(
    toolset: AndroidTvTestToolset, tmp_config: ServerConfig
) -> None:
    res = toolset.capture_screenshot({"filename": "home-check"})
    assert res["path"].endswith("home-check.png")
    assert res["width"] == 1920
    assert res["height"] == 1080
    assert res["bytes"] > 24
    assert (tmp_config.screenshot_dir / "home-check.png").is_file()


def test_read_logs_and_stream_logs_window(
    toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner, tmp_config: ServerConfig
) -> None:
    mock_adb.text_handler = lambda args, dev: AdbResult(
        0, "12-24 10:00:00.000 I/PlayerTag(100): Playback started\n", ""
    )
    res = toolset.read_logs({"tags": ["PlayerTag:I"], "max_lines": 50})
    assert res["line_count"] == 1
    assert res["tags"] == ["PlayerTag:I"]
    # Verify read_logs never passes -c
    assert all("-c" not in c[1] for c in mock_adb.calls)

    mock_adb.stream_handler = lambda args, dev, dur, ml: (
        ["12-24 10:00:01.000 D/PlayerTag(100): buffer ok"],
        False,
    )
    stream_res = toolset.stream_logs_window(
        {"tags": ["PlayerTag"], "duration_s": 2.0, "save_filename": "playback-window"}
    )
    assert stream_res["line_count"] == 1
    assert stream_res["saved_path"] is not None
    assert (tmp_config.log_dir / "playback-window.log").is_file()


def test_install_apk_and_force_stop_and_device_info(
    toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner, tmp_config: ServerConfig
) -> None:
    assert tmp_config.apk_dir is not None
    apk = tmp_config.apk_dir / "app-release.apk"
    apk.write_bytes(b"PK\x03\x04dummy-apk-payload")

    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[0] == "install":
            return AdbResult(0, "Performing Streamed Install\nSuccess\n", "")
        if args[:3] == ("shell", "dumpsys", "package"):
            return AdbResult(0, "versionCode=138 minSdk=24\nversionName=0.1.28\n", "")
        if args[:3] == ("shell", "getprop", "ro.product.model"):
            return AdbResult(0, "TV_TEST_MODEL\n", "")
        if args[:2] == ("shell", "wm"):
            return AdbResult(0, "Physical size: 1920x1080\n", "")
        if args[:3] == ("shell", "dumpsys", "webviewupdate"):
            return AdbResult(0, "Current WebView package (name, version): (com.google.android.webview, 159.0)", "")
        if args[:2] == ("shell", "cat"):
            return AdbResult(0, "MemTotal: 2097152 kB\nMemAvailable: 1048576 kB\n", "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler

    inst = toolset.install_apk({"apk_path": str(apk), "package": "com.example.tvapp"})
    assert inst["installed"] is True
    assert inst["version_code"] == 138
    assert inst["version_name"] == "0.1.28"
    assert ("text", ("install", "-r", str(apk.resolve())), "emulator-5554") in mock_adb.calls

    stopped = toolset.force_stop_app({"package": "com.example.tvapp"})
    assert stopped == {"stopped": True, "package": "com.example.tvapp"}

    info = toolset.get_device_info({})
    assert info["model"] == "TV_TEST_MODEL"
    assert info["mem_total_mb"] == 2048.0
    assert info["webview"]["version"] == "159.0"
