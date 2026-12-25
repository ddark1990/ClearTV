"""End-to-end MCP stdio JSON-RPC 2.0 protocol tests."""

from __future__ import annotations

import io
import json
import os
import subprocess
import sys
from pathlib import Path

from android_tv_test_mcp.adb import AdbResult
from android_tv_test_mcp.server import McpStdioServer
from android_tv_test_mcp.tools import AndroidTvTestToolset
from tests.conftest import MockAdbRunner, SAMPLE_UI_XML

EXPECTED_TOOLS = {
    "get_screen_state",
    "find_elements",
    "capture_screenshot",
    "press_key",
    "click_focused",
    "navigate_to",
    "input_text",
    "wait_for_element",
    "wait_for_activity",
    "get_playback_state",
    "read_logs",
    "stream_logs_window",
    "get_memory_stats",
    "check_crashes",
    "list_devices",
    "get_device_info",
    "launch_app",
    "install_apk",
    "force_stop_app",
}


def test_stdio_handshake_list_and_call(toolset: AndroidTvTestToolset, mock_adb: MockAdbRunner) -> None:
    def handler(args: tuple[str, ...], device: str | None) -> AdbResult:
        if args[:3] == ("shell", "dumpsys", "activity"):
            return AdbResult(0, "mResumedActivity: ActivityRecord{1 u0 com.example.tvapp/.MainActivity t1}", "")
        if args[:3] == ("shell", "dumpsys", "power"):
            return AdbResult(0, "mWakefulness=Awake", "")
        if args[:2] == ("exec-out", "uiautomator"):
            return AdbResult(0, SAMPLE_UI_XML, "")
        return AdbResult(0, "", "")

    mock_adb.text_handler = handler
    server = McpStdioServer(toolset)

    requests = [
        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
        {"jsonrpc": "2.0", "method": "notifications/initialized"},
        {"jsonrpc": "2.0", "id": 2, "method": "ping"},
        {"jsonrpc": "2.0", "id": 3, "method": "tools/list"},
        {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "get_screen_state", "arguments": {}}},
        {
            "jsonrpc": "2.0",
            "id": 5,
            "method": "tools/call",
            "params": {"name": "press_key", "arguments": {"key": "POWER"}},
        },
        {"jsonrpc": "2.0", "id": 6, "method": "unknown/method"},
    ]

    stdin = io.StringIO("\n".join(json.dumps(r) for r in requests) + "\n")
    stdout = io.StringIO()
    server.run_stdio(stdin=stdin, stdout=stdout)

    responses = [json.loads(line) for line in stdout.getvalue().splitlines() if line.strip()]
    # Notification produces no response -> 6 responses total.
    assert len(responses) == 6

    # 1. initialize
    assert responses[0]["id"] == 1
    assert responses[0]["result"]["serverInfo"]["name"] == "android-tv-test-mcp"
    assert "tools" in responses[0]["result"]["capabilities"]

    # 2. ping
    assert responses[1] == {"jsonrpc": "2.0", "id": 2, "result": {}}

    # 3. tools/list
    listed_names = {t["name"] for t in responses[2]["result"]["tools"]}
    assert listed_names == EXPECTED_TOOLS

    # 4. tools/call get_screen_state
    call_res = responses[3]["result"]
    assert call_res["isError"] is False
    body = json.loads(call_res["content"][0]["text"])
    assert body["foreground"]["package"] == "com.example.tvapp"
    assert body["focused"]["label"] == "YouTube"

    # 5. tools/call validation failure returns isError: true
    err_res = responses[4]["result"]
    assert err_res["isError"] is True
    assert "Disallowed key" in err_res["content"][0]["text"]

    # 6. unknown method -> -32601
    assert responses[5]["error"]["code"] == -32601


def test_real_subprocess_cli_stdio_handshake() -> None:
    """Spawn 'python3 -m android_tv_test_mcp' as a real stdio process and verify initialize + tools/list."""
    repo_root = Path(__file__).resolve().parents[1]
    env = dict(os.environ)
    env["PYTHONPATH"] = str(repo_root / "src")

    payload = (
        json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}})
        + "\n"
        + json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
        + "\n"
    )
    proc = subprocess.run(
        [sys.executable, "-m", "android_tv_test_mcp"],
        input=payload,
        text=True,
        capture_output=True,
        env=env,
        timeout=10,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr
    lines = [json.loads(line) for line in proc.stdout.splitlines() if line.strip()]
    assert len(lines) == 2
    assert lines[0]["result"]["serverInfo"]["name"] == "android-tv-test-mcp"
    assert {t["name"] for t in lines[1]["result"]["tools"]} == EXPECTED_TOOLS
