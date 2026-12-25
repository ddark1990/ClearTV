"""Unit tests for focus-aware navigation: press_key, click_focused, navigate_to, input_text."""

from __future__ import annotations

from android_tv_test_mcp.adb import AdbResult
from android_tv_test_mcp.tools import AndroidTvTestToolset
from tests.conftest import MockAdbRunner, SAMPLE_UI_XML


def _make_grid_xml(focused_id: str) -> str:
    def f(nid: str) -> str:
        return "true" if nid == focused_id else "false"

    return f"""<?xml version='1.0' encoding='UTF-8' ?>
<hierarchy rotation="0">
  <node text="YouTube" resource-id="com.example.tvapp:id/yt" class="android.widget.Button" package="com.example.tvapp" content-desc="" focusable="true" focused="{f('yt')}" clickable="true" enabled="true" selected="false" bounds="[100,100][300,200]" />
  <node text="Twitch" resource-id="com.example.tvapp:id/tw" class="android.widget.Button" package="com.example.tvapp" content-desc="" focusable="true" focused="{f('tw')}" clickable="true" enabled="true" selected="false" bounds="[400,100][600,200]" />
  <node text="Settings" resource-id="com.example.tvapp:id/set" class="android.widget.Button" package="com.example.tvapp" content-desc="" focusable="true" focused="{f('set')}" clickable="true" enabled="true" selected="false" bounds="[400,300][600,400]" />
</hierarchy>"""


def test_press_key_aborts_on_package_mismatch(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.other.launcher/.Home t1}", "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    res = toolset.press_key({"key": "RIGHT", "expect_package": "com.example.tvapp"})
    assert res["pressed"] is False
    assert res["aborted"] is True
    assert res["reason"] == "package_mismatch"
    # Verify NO keyevent was sent.
    assert not any("keyevent" in call[1] for call in mock_adb.calls)


def test_click_focused_aborts_on_label_mismatch(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.example.tvapp/.MainActivity t1}", "")
        if args[:2] == ("exec-out", "uiautomator"):
            return AdbResult(0, SAMPLE_UI_XML, "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    # Focused item is YouTube, not Twitch!
    res = toolset.click_focused({"expected_label": "Twitch", "expect_package": "com.example.tvapp"})
    assert res["clicked"] is False
    assert res["aborted"] is True
    assert res["reason"] == "focus_mismatch"
    assert res["actual_focused"]["label"] == "YouTube"
    assert not any("KEYCODE_DPAD_CENTER" in call[1] for call in mock_adb.calls)


def test_click_focused_aborts_on_package_mismatch(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.google.android.tvlauncher/.Main t1}", "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    res = toolset.click_focused({"expected_label": "YouTube", "expect_package": "com.example.tvapp"})
    assert res["clicked"] is False
    assert res["aborted"] is True
    assert res["reason"] == "package_mismatch"


def test_click_focused_succeeds_on_match(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.example.tvapp/.MainActivity t1}", "")
        if args[:2] == ("exec-out", "uiautomator"):
            return AdbResult(0, SAMPLE_UI_XML, "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    res = toolset.click_focused({"expected_label": "youtube", "expect_package": "com.example.tvapp"})
    assert res["clicked"] is True
    assert res["aborted"] is False
    assert any("KEYCODE_DPAD_CENTER" in call[1] for call in mock_adb.calls)


def test_navigate_to_steers_2d_and_reaches_target(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    # Start on yt [100,100][300,200], navigate to Settings [400,300][600,400].
    # dx=+300, dy=+200 -> RIGHT -> lands on tw [400,100][600,200].
    # dx=0, dy=+200 -> DOWN -> lands on set [400,300][600,400].
    state = {"focused": "yt"}

    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.example.tvapp/.MainActivity t1}", "")
        if args[:2] == ("exec-out", "uiautomator"):
            return AdbResult(0, _make_grid_xml(state["focused"]), "")
        if args[:3] == ("shell", "input", "keyevent"):
            key = args[3]
            if state["focused"] == "yt" and key == "KEYCODE_DPAD_RIGHT":
                state["focused"] = "tw"
            elif state["focused"] == "tw" and key == "KEYCODE_DPAD_DOWN":
                state["focused"] = "set"
            return AdbResult(0, "", "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    res = toolset.navigate_to({"text": "Settings", "expect_package": "com.example.tvapp"})
    assert res["reached"] is True
    assert res["aborted"] is False
    assert res["steps_taken"] == 2
    assert [h["key"] for h in res["history"]] == ["RIGHT", "DOWN"]
    assert res["focused"]["label"] == "Settings"


def test_navigate_to_aborts_when_stuck(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.example.tvapp/.MainActivity t1}", "")
        if args[:2] == ("exec-out", "uiautomator"):
            # Focus never moves from yt despite key presses.
            return AdbResult(0, _make_grid_xml("yt"), "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    res = toolset.navigate_to({"text": "Settings", "expect_package": "com.example.tvapp", "max_steps": 10})
    assert res["reached"] is False
    assert res["aborted"] is True
    assert res["reason"] == "stuck"
    assert res["steps_taken"] <= 2


def test_navigate_to_aborts_when_package_changes(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    step_count = {"n": 0}

    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            if step_count["n"] >= 1:
                return AdbResult(0, "mResumedActivity: ActivityRecord{2 u0 com.other.app/.Home t2}", "")
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.example.tvapp/.MainActivity t1}", "")
        if args[:2] == ("exec-out", "uiautomator"):
            return AdbResult(0, _make_grid_xml("yt"), "")
        if args[:3] == ("shell", "input", "keyevent"):
            step_count["n"] += 1
            return AdbResult(0, "", "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    res = toolset.navigate_to({"text": "Settings", "expect_package": "com.example.tvapp"})
    assert res["reached"] is False
    assert res["aborted"] is True
    assert res["reason"] == "package_changed"
    assert res["actual_package"] == "com.other.app"


def test_input_text_requires_editable_and_encodes_spaces(
    toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner
) -> None:
    edit_xml = """<hierarchy><node text="" resource-id="com.example.tvapp:id/search" class="android.widget.EditText" package="com.example.tvapp" content-desc="Search" focusable="true" focused="true" clickable="true" enabled="true" selected="false" bounds="[10,10][400,80]" /></hierarchy>"""

    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.example.tvapp/.SearchActivity t1}", "")
        if args[:2] == ("exec-out", "uiautomator"):
            return AdbResult(0, edit_xml, "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    res = toolset.input_text({"text": "live gaming", "expect_package": "com.example.tvapp"})
    assert res["entered"] is True
    assert ("text", ("shell", "input", "text", "live%sgaming"), "emulator-5554") in mock_adb.calls
