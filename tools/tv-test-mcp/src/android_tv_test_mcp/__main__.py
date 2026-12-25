"""CLI entry point for the Android TV testing MCP stdio server."""

from __future__ import annotations

import argparse
import sys

from .adb import SubprocessAdbRunner
from .config import ServerConfig
from .server import McpStdioServer
from .tools import AndroidTvTestToolset


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="android-tv-test-mcp",
        description="Secure, focus-aware Android TV testing MCP server (stdio only).",
    )
    parser.add_argument("--adb-path", default=None, help="Path to adb binary (or TV_TEST_ADB_PATH).")
    parser.add_argument("--device", default=None, help="Default ADB device serial (or TV_TEST_DEVICE).")
    parser.add_argument(
        "--allowed-packages",
        default=None,
        help="Comma-separated packages allowed for force_stop_app (or TV_TEST_ALLOWED_PACKAGES).",
    )
    parser.add_argument(
        "--output-dir",
        default=None,
        help="Base directory for screenshots and saved log windows (or TV_TEST_OUTPUT_DIR).",
    )
    parser.add_argument(
        "--apk-dir",
        default=None,
        help="Optional directory restricting install_apk paths (or TV_TEST_APK_DIR).",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    allowed_pkgs = (
        [p.strip() for p in args.allowed_packages.split(",") if p.strip()]
        if args.allowed_packages is not None
        else None
    )
    config = ServerConfig.from_env(
        adb_path=args.adb_path,
        device=args.device,
        allowed_packages=allowed_pkgs,
        output_dir=args.output_dir,
        apk_dir=args.apk_dir,
    )
    adb = SubprocessAdbRunner(adb_path=config.adb_path, default_device=config.default_device)
    toolset = AndroidTvTestToolset(config=config, adb=adb)
    server = McpStdioServer(toolset)
    server.run_stdio()
    return 0


if __name__ == "__main__":
    sys.exit(main())
