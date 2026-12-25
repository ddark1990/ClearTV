"""Unit tests for UI XML, dumpsys, logcat, and PNG parsers."""

from __future__ import annotations

import pytest

from android_tv_test_mcp.parsers import (
    parse_app_meminfo,
    parse_bounds,
    parse_crashes,
    parse_devices_list,
    parse_foreground_activity,
    parse_package_version,
    parse_playback_state,
    parse_png_dimensions,
    parse_proc_meminfo,
    parse_screen_awake,
    parse_ui_hierarchy,
    parse_webview_info,
)
from tests.conftest import SAMPLE_UI_XML, make_minimal_png


def test_parse_ui_hierarchy_focused_leanback_derived_label() -> None:
    tree = parse_ui_hierarchy(SAMPLE_UI_XML)
    assert tree.parse_error is None
    assert tree.focused is not None
    assert tree.focused.resource_id == "com.example.tvapp:id/card_youtube"
    # Direct text is empty on FrameLayout, so derived label comes from child TextView.
    assert tree.focused.text == ""
    assert tree.focused.label == "YouTube"
    assert tree.focused.bounds is not None
    assert (tree.focused.bounds.center_x, tree.focused.bounds.center_y) == (250, 300)
    assert len(tree.focusable) == 3


def test_parse_ui_hierarchy_empty_and_malformed() -> None:
    empty = parse_ui_hierarchy("")
    assert empty.parse_error is not None
    assert empty.focused is None

    no_root = parse_ui_hierarchy("ERROR: could not get idle state.")
    assert no_root.parse_error is not None

    malformed = parse_ui_hierarchy("<hierarchy><node text='unclosed'></hierarchy>")
    assert malformed.parse_error is not None

    dtd = parse_ui_hierarchy("<!DOCTYPE foo><hierarchy></hierarchy>")
    assert dtd.parse_error is not None
    assert "DTD" in dtd.parse_error


def test_parse_bounds() -> None:
    b = parse_bounds("[10,20][110,220]")
    assert b is not None
    assert (b.width, b.height) == (100, 200)
    assert (b.center_x, b.center_y) == (60, 120)
    assert parse_bounds("bad") is None


def test_parse_foreground_activity_variants() -> None:
    out1 = "  mResumedActivity: ActivityRecord{abc u0 com.example.tvapp/.MainActivity t12}"
    fg1 = parse_foreground_activity(out1)
    assert fg1["package"] == "com.example.tvapp"
    assert fg1["activity"] == "com.example.tvapp.MainActivity"

    out2 = "  topResumedActivity=ActivityRecord{def u0 com.example.tvapp/com.example.tvapp.PlayerActivity t15}"
    fg2 = parse_foreground_activity(out2)
    assert fg2["package"] == "com.example.tvapp"
    assert fg2["activity"] == "com.example.tvapp.PlayerActivity"

    out3 = "  mCurrentFocus=Window{123 u0 com.example.tvapp/.BrowseActivity}"
    fg3 = parse_foreground_activity(out3)
    assert fg3["package"] == "com.example.tvapp"
    assert fg3["activity"] == "com.example.tvapp.BrowseActivity"


def test_parse_screen_awake() -> None:
    assert parse_screen_awake("  mWakefulness=Awake") is True
    assert parse_screen_awake("  mWakefulness=Dozing") is False
    assert parse_screen_awake("  Display Power: state=ON") is True
    assert parse_screen_awake("") is None


def test_parse_playback_state_playing_with_audio() -> None:
    ms_out = """
MEDIA SESSION SERVICE (dumpsys media_session)
Sessions Stack - have 2 sessions:
  com.example.tvapp/ExoPlayer (userId=0)
    ownerPid=4120, ownerUid=10123, userId=0
    package=com.example.tvapp
    active=true
    state=PlaybackState {state=3, position=42500, buffered position=60000, speed=1.0, updated=12345}
  com.example.other/Music (userId=0)
    active=false
    state=PlaybackState {state=2, position=1000, speed=0.0}
"""
    audio_out = """
AudioPlaybackConfiguration piid:23 type:android.media.AudioTrack u/pid:10123/4120 state:started attr:USAGE_MEDIA
"""
    state = parse_playback_state(ms_out, audio_out)
    assert state["state"] == "playing"
    assert state["active_session_package"] == "com.example.tvapp"
    assert state["position_ms"] == 42500
    assert state["speed"] == 1.0
    assert state["audio_active"] is True
    assert state["active_audio_players"] == 1


def test_parse_playback_state_none() -> None:
    state = parse_playback_state("Sessions Stack - have 0 sessions:", "")
    assert state["state"] == "none"
    assert state["active_session_package"] is None
    assert state["audio_active"] is False


def test_parse_memory_stats() -> None:
    proc = """MemTotal:        1887436 kB
MemFree:          124000 kB
MemAvailable:     622592 kB
SwapTotal:        524288 kB
SwapFree:         400000 kB
"""
    sys_mem = parse_proc_meminfo(proc)
    assert sys_mem["mem_total_kb"] == 1887436
    assert sys_mem["mem_available_mb"] == 608.0

    app_out = """App Summary
                       Pss(KB)                        Rss(KB)
           TOTAL PSS:   143360            TOTAL RSS:   245760
"""
    app_mem = parse_app_meminfo(app_out)
    assert app_mem["total_pss_kb"] == 143360
    assert app_mem["total_rss_kb"] == 245760
    assert app_mem["total_pss_mb"] == 140.0


def test_parse_crashes_filtered_by_package() -> None:
    logs = """12-24 10:00:01.000 E/AndroidRuntime( 1234): FATAL EXCEPTION: main
12-24 10:00:01.001 E/AndroidRuntime( 1234): Process: com.example.tvapp, PID: 1234
12-24 10:00:01.002 E/AndroidRuntime( 1234): java.lang.NullPointerException: boom
12-24 10:00:05.000 E/ActivityManager(  500): ANR in com.other.app
"""
    matched = parse_crashes(logs, package="com.example.tvapp")
    assert len(matched) == 1
    assert matched[0]["kind"] == "fatal_exception"

    all_crashes = parse_crashes(logs)
    assert len(all_crashes) == 2


def test_parse_devices_version_webview_png() -> None:
    devs = parse_devices_list(
        "List of devices attached\nemulator-5554          device product:sdk_tv model:Android_TV device:generic transport_id:1\n"
    )
    assert len(devs) == 1
    assert devs[0]["serial"] == "emulator-5554"
    assert devs[0]["model"] == "Android_TV"

    ver = parse_package_version("    versionCode=137 minSdk=24 targetSdk=34\n    versionName=0.1.27\n")
    assert ver == {"version_code": 137, "version_name": "0.1.27"}

    wv = parse_webview_info("  Current WebView package (name, version): (com.google.android.webview, 159.0.0.1)")
    assert wv == {"package": "com.google.android.webview", "version": "159.0.0.1"}

    assert parse_png_dimensions(make_minimal_png(1280, 720)) == (1280, 720)
    with pytest.raises(ValueError):
        parse_png_dimensions(b"not a png")


def test_parse_ui_hierarchy_canvas_shelf_uses_detail_header_title() -> None:
    """Canvas-drawn shelves expose one unlabeled focused View; the title sits in the header above it."""
    from pathlib import Path

    xml = (Path(__file__).parent / "canvas_shelf_twitch_home.xml").read_text(encoding="utf-8")
    # Trailing status line that 'uiautomator dump /dev/tty' appends on device.
    tree = parse_ui_hierarchy(xml + "UI hierchary dumped to: /dev/tty\r\n")
    assert tree.parse_error is None
    assert tree.focused is not None
    assert tree.focused.class_name == "android.view.View"
    assert tree.focused.text == ""
    assert tree.focused.label == "xQc"
    assert tree.focused.derived_label == "xQc"
    assert tree.focused.matches(label="xQc")
    assert not tree.focused.matches(label="DefinitelyNotFocused")
    focused_listed = [e for e in tree.focusable if e.focused]
    assert len(focused_listed) == 1
    assert focused_listed[0].label == "xQc"
