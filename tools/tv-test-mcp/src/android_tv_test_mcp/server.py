"""Zero-dependency MCP stdio JSON-RPC 2.0 server."""

from __future__ import annotations

import json
import sys
from typing import Any, TextIO

from . import __version__
from .adb import AdbError
from .tools import AndroidTvTestToolset
from .validators import ValidationError

SUPPORTED_PROTOCOL_VERSION = "2024-11-05"


class McpStdioServer:
    """Handles MCP JSON-RPC 2.0 messages over newline-delimited stdio."""

    def __init__(
        self,
        toolset: AndroidTvTestToolset,
        *,
        server_name: str = "android-tv-test-mcp",
        server_version: str = __version__,
    ) -> None:
        self.toolset = toolset
        self.server_name = server_name
        self.server_version = server_version
        self._initialized = False

    def handle_message(self, raw_line: str) -> dict[str, Any] | None:
        """Process one JSON-RPC message line; return response dict or None for notifications."""
        try:
            msg = json.loads(raw_line)
        except json.JSONDecodeError as exc:
            return self._error_response(None, -32700, f"Parse error: {exc}")

        if not isinstance(msg, dict) or msg.get("jsonrpc") != "2.0" or "method" not in msg:
            req_id = msg.get("id") if isinstance(msg, dict) else None
            return self._error_response(req_id, -32600, "Invalid Request")

        req_id = msg.get("id")
        method = msg.get("method")
        params = msg.get("params") or {}
        is_notification = "id" not in msg

        if method == "notifications/initialized":
            self._initialized = True
            return None

        if method == "notifications/cancelled":
            return None

        if method == "initialize":
            client_version = params.get("protocolVersion") if isinstance(params, dict) else None
            protocol_version = (
                client_version
                if isinstance(client_version, str) and client_version
                else SUPPORTED_PROTOCOL_VERSION
            )
            self._initialized = True
            result = {
                "protocolVersion": protocol_version,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {
                    "name": self.server_name,
                    "version": self.server_version,
                },
            }
            return None if is_notification else self._ok_response(req_id, result)

        if method == "ping":
            return None if is_notification else self._ok_response(req_id, {})

        if method == "tools/list":
            result = {"tools": self.toolset.list_tools()}
            return None if is_notification else self._ok_response(req_id, result)

        if method == "tools/call":
            if not isinstance(params, dict) or not isinstance(params.get("name"), str):
                return None if is_notification else self._error_response(req_id, -32602, "Invalid params: missing tool name")
            tool_name = params["name"]
            arguments = params.get("arguments", {})
            if arguments is None:
                arguments = {}
            if not isinstance(arguments, dict):
                return None if is_notification else self._error_response(req_id, -32602, "Invalid params: arguments must be an object")

            try:
                payload = self.toolset.call_tool(tool_name, arguments)
                result = {
                    "content": [{"type": "text", "text": json.dumps(payload, indent=2)}],
                    "isError": False,
                }
            except KeyError:
                return None if is_notification else self._error_response(req_id, -32602, f"Unknown tool: {tool_name}")
            except (ValidationError, AdbError, ValueError) as exc:
                result = {
                    "content": [
                        {
                            "type": "text",
                            "text": json.dumps({"error": str(exc), "error_type": type(exc).__name__}),
                        }
                    ],
                    "isError": True,
                }
            except Exception as exc:  # pragma: no cover - defensive catch-all
                result = {
                    "content": [
                        {
                            "type": "text",
                            "text": json.dumps({"error": f"Internal tool error: {exc}", "error_type": type(exc).__name__}),
                        }
                    ],
                    "isError": True,
                }
            return None if is_notification else self._ok_response(req_id, result)

        if is_notification:
            return None
        return self._error_response(req_id, -32601, f"Method not found: {method}")

    def run_stdio(self, stdin: TextIO | None = None, stdout: TextIO | None = None) -> None:
        in_stream = stdin or sys.stdin
        out_stream = stdout or sys.stdout
        for raw_line in in_stream:
            stripped = raw_line.strip()
            if not stripped:
                continue
            response = self.handle_message(stripped)
            if response is not None:
                out_stream.write(json.dumps(response, separators=(",", ":")) + "\n")
                out_stream.flush()

    @staticmethod
    def _ok_response(req_id: Any, result: dict[str, Any]) -> dict[str, Any]:
        return {"jsonrpc": "2.0", "id": req_id, "result": result}

    @staticmethod
    def _error_response(req_id: Any, code: int, message: str) -> dict[str, Any]:
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}}
