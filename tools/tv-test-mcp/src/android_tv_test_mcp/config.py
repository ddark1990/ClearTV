"""Configuration loading for android-tv-test-mcp.

All device identifiers, allowlisted packages, and local directories come from
environment variables or CLI arguments so no environment-specific data is ever
hardcoded in source files.
"""

from __future__ import annotations

import os
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable

from .validators import validate_device_serial, validate_package_name


@dataclass(frozen=True)
class ServerConfig:
    """Runtime configuration for the Android TV testing MCP server."""

    adb_path: str = "adb"
    default_device: str | None = None
    allowed_packages: frozenset[str] = field(default_factory=frozenset)
    output_dir: Path = field(default_factory=lambda: Path(tempfile.gettempdir()) / "android-tv-test-mcp")
    apk_dir: Path | None = None
    default_timeout_s: float = 15.0

    @property
    def screenshot_dir(self) -> Path:
        return self.output_dir / "screenshots"

    @property
    def log_dir(self) -> Path:
        return self.output_dir / "logs"

    @classmethod
    def from_env(
        cls,
        *,
        adb_path: str | None = None,
        device: str | None = None,
        allowed_packages: Iterable[str] | None = None,
        output_dir: str | Path | None = None,
        apk_dir: str | Path | None = None,
    ) -> "ServerConfig":
        """Build configuration from CLI overrides and TV_TEST_* env vars."""
        resolved_adb = adb_path or os.environ.get("TV_TEST_ADB_PATH", "adb").strip() or "adb"

        raw_device = device if device is not None else os.environ.get("TV_TEST_DEVICE", "").strip()
        resolved_device = validate_device_serial(raw_device) if raw_device else None

        if allowed_packages is not None:
            pkg_items = [p.strip() for p in allowed_packages if p.strip()]
        else:
            raw_pkgs = os.environ.get("TV_TEST_ALLOWED_PACKAGES", "")
            pkg_items = [p.strip() for p in raw_pkgs.split(",") if p.strip()]

        validated_pkgs = frozenset(validate_package_name(p) for p in pkg_items)

        raw_out = output_dir or os.environ.get("TV_TEST_OUTPUT_DIR", "").strip()
        resolved_out = (
            Path(raw_out).expanduser().resolve()
            if raw_out
            else (Path(tempfile.gettempdir()) / "android-tv-test-mcp").resolve()
        )

        raw_apk_dir = apk_dir or os.environ.get("TV_TEST_APK_DIR", "").strip()
        resolved_apk_dir = Path(raw_apk_dir).expanduser().resolve() if raw_apk_dir else None

        return cls(
            adb_path=resolved_adb,
            default_device=resolved_device,
            allowed_packages=validated_pkgs,
            output_dir=resolved_out,
            apk_dir=resolved_apk_dir,
        )
