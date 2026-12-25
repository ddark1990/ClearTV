"""Security tests: anti-injection, strict allowlists, path traversal, and forbidden destructive commands."""

from __future__ import annotations

from pathlib import Path

import pytest

from android_tv_test_mcp.adb import assert_safe_adb_args
from android_tv_test_mcp.config import ServerConfig
from android_tv_test_mcp.tools import AndroidTvTestToolset
from android_tv_test_mcp.validators import ValidationError
from tests.conftest import MockAdbRunner


@pytest.mark.parametrize(
    "bad_text",
    [
        "hello; rm -rf /",
        "hello && id",
        "$(whoami)",
        "test | cat /etc/passwd",
        "bad`cmd`",
        "line1\nline2",
        "quote'inject",
        'double"quote',
        "redirect > /sdcard/x",
    ],
)
def test_input_text_rejects_shell_metacharacters(toolset: AndroidTvTestToolset, bad_text: str) -> None:
    with pytest.raises(ValidationError):
        toolset.input_text({"text": bad_text, "require_editable": False})


@pytest.mark.parametrize(
    "bad_pkg",
    [
        "com.example; rm -rf /",
        "singleword",
        "../com.example.app",
        "com.example.app && id",
        "-f",
        "",
    ],
)
def test_invalid_package_names_rejected(toolset: AndroidTvTestToolset, bad_pkg: str) -> None:
    with pytest.raises(ValidationError):
        toolset.launch_app({"package": bad_pkg})
    with pytest.raises(ValidationError):
        toolset.get_memory_stats({"package": bad_pkg})


@pytest.mark.parametrize("bad_key", ["POWER", "SLEEP", "KEYCODE_HOME; id", "VOLUME_UP", ""])
def test_disallowed_keys_rejected(toolset: AndroidTvTestToolset, bad_key: str) -> None:
    with pytest.raises(ValidationError):
        toolset.press_key({"key": bad_key})


@pytest.mark.parametrize("bad_tag", ["Tag;id", "Tag -c", "Tag:INVALID", "-c", "a b"])
def test_invalid_logcat_tags_rejected(toolset: AndroidTvTestToolset, bad_tag: str) -> None:
    with pytest.raises(ValidationError):
        toolset.read_logs({"tags": [bad_tag]})


def test_force_stop_enforces_allowlist_and_blocks_system_packages(tmp_path: Path, mock_adb: MockAdbRunner) -> None:
    # Even if a system package is mistakenly added to allowed_packages, it must be rejected.
    cfg = ServerConfig(
        default_device="emulator-5554",
        allowed_packages=frozenset({"com.example.tvapp", "com.android.systemui", "android"}),
        output_dir=tmp_path / "out",
    )
    ts = AndroidTvTestToolset(config=cfg, adb=mock_adb)

    with pytest.raises(ValidationError):
        ts.force_stop_app({"package": "com.other.unlisted"})
    with pytest.raises(ValidationError):
        ts.force_stop_app({"package": "com.android.systemui"})
    with pytest.raises(ValidationError):
        ts.force_stop_app({"package": "android"})

    # Empty allowlist disables force_stop_app entirely.
    empty_ts = AndroidTvTestToolset(
        config=ServerConfig(default_device="emulator-5554", output_dir=tmp_path / "out2"),
        adb=mock_adb,
    )
    with pytest.raises(ValidationError):
        empty_ts.force_stop_app({"package": "com.example.tvapp"})


@pytest.mark.parametrize("bad_name", ["../escape.png", "/etc/passwd", "sub/dir.png", "..\\win.png", ".hidden.png"])
def test_screenshot_and_log_path_traversal_blocked(toolset: AndroidTvTestToolset, bad_name: str) -> None:
    with pytest.raises(ValidationError):
        toolset.capture_screenshot({"filename": bad_name})
    with pytest.raises(ValidationError):
        toolset.stream_logs_window({"save_filename": bad_name, "duration_s": 1.0})


def test_install_apk_blocks_traversal_wrong_ext_and_non_zip(
    toolset: AndroidTvTestToolset, tmp_config: ServerConfig
) -> None:
    assert tmp_config.apk_dir is not None

    # Path traversal
    with pytest.raises(ValidationError):
        toolset.install_apk({"apk_path": str(tmp_config.apk_dir / ".." / "evil.apk")})

    # Outside configured apk_dir
    outside = tmp_config.output_dir.parent / "outside.apk"
    outside.write_bytes(b"PK\x03\x04fake")
    with pytest.raises(ValidationError):
        toolset.install_apk({"apk_path": str(outside)})

    # Wrong extension
    txt = tmp_config.apk_dir / "not_an_apk.txt"
    txt.write_bytes(b"PK\x03\x04fake")
    with pytest.raises(ValidationError):
        toolset.install_apk({"apk_path": str(txt)})

    # Invalid ZIP header
    bad_apk = tmp_config.apk_dir / "corrupt.apk"
    bad_apk.write_bytes(b"NOT_A_ZIP")
    with pytest.raises(ValidationError):
        toolset.install_apk({"apk_path": str(bad_apk)})


@pytest.mark.parametrize(
    "forbidden_args",
    [
        ["uninstall", "com.example.tvapp"],
        ["install", "app.apk"],  # Missing mandatory -r
        ["install", "-r", "-d", "app.apk"],
        ["logcat", "-c"],
        ["logcat", "-dc"],
        ["logcat", "--clear"],
        ["shell", "logcat", "-c"],
        ["shell", "pm", "disable-user", "com.example.tvapp"],
        ["shell", "pm", "disable", "com.example.tvapp"],
        ["shell", "pm", "clear", "com.example.tvapp"],
        ["shell", "pm", "uninstall", "com.example.tvapp"],
        ["shell", "settings", "put", "global", "window_animation_scale", "0.5"],
        ["shell", "settings", "delete", "global", "activity_manager_constants"],
        ["reboot"],
        ["shell", "reboot"],
        ["shell", "rm", "-rf", "/sdcard/x"],
        ["shell", "su", "-c", "id"],
    ],
)
def test_defense_in_depth_blocks_destructive_adb_commands(forbidden_args: list[str]) -> None:
    with pytest.raises(ValidationError):
        assert_safe_adb_args(forbidden_args)
