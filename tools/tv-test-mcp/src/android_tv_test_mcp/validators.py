"""Strict input validation and anti-injection guards.

ADB executes 'adb shell' arguments through the target device's '/system/bin/sh'
even when the host uses 'subprocess.run(..., shell=False)'. Every value that
reaches an ADB command must therefore pass an allowlist validator here.
"""

from __future__ import annotations

import re
from pathlib import Path


class ValidationError(ValueError):
    """Raised when an input fails strict security or format validation."""


# Standard Android package name: at least two dot-separated identifiers.
_PACKAGE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$")

# Activity name: either relative (.MainActivity), short (MainActivity), or FQCN.
_ACTIVITY_RE = re.compile(r"^(\.?[A-Za-z][A-Za-z0-9_$]*(\.[A-Za-z][A-Za-z0-9_$]*)*)$")

# Device serial: USB serial, emulator-5554, or host:port / IPv4:port / [IPv6]:port.
_DEVICE_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:\-\[\]]{1,128}$")

# Logcat tag: alphanumeric, underscore, dot, hyphen (no spaces or shell chars).
_LOGCAT_TAG_RE = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")

# Allowed logcat priorities.
_LOGCAT_PRIORITIES = frozenset({"V", "D", "I", "W", "E", "F", "S"})

# Safe filename stem/name (no path separators, no leading dots).
_SAFE_FILENAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._\-]{0,119}$")

# Printable safe text for Android 'input text': explicitly excludes all shell
# metacharacters (;&|$()<>\"'\n\r\t*?[]{}~#! and backticks).
_SAFE_INPUT_TEXT_RE = re.compile(r"^[A-Za-z0-9 .,_:@/+\-=]{1,200}$")

# Allowlisted Android TV remote key names mapped to Android KeyEvent names.
ALLOWED_KEYS: dict[str, str] = {
    "UP": "KEYCODE_DPAD_UP",
    "DOWN": "KEYCODE_DPAD_DOWN",
    "LEFT": "KEYCODE_DPAD_LEFT",
    "RIGHT": "KEYCODE_DPAD_RIGHT",
    "CENTER": "KEYCODE_DPAD_CENTER",
    "BACK": "KEYCODE_BACK",
    "HOME": "KEYCODE_HOME",
    "PLAY_PAUSE": "KEYCODE_MEDIA_PLAY_PAUSE",
    "MENU": "KEYCODE_MENU",
    "MEDIA_NEXT": "KEYCODE_MEDIA_NEXT",
    "MEDIA_PREVIOUS": "KEYCODE_MEDIA_PREVIOUS",
    "PAGE_UP": "KEYCODE_PAGE_UP",
    "PAGE_DOWN": "KEYCODE_PAGE_DOWN",
}

# Core Android / vendor system packages that may NEVER be force-stopped even if
# misconfigured in TV_TEST_ALLOWED_PACKAGES.
PROTECTED_SYSTEM_PREFIXES: tuple[str, ...] = (
    "android",
    "com.android.",
    "com.google.android.tvlauncher",
    "com.google.android.gms",
    "com.google.android.gsf",
    "com.google.android.webview",
    "com.amazon.tv.launcher",
    "com.amazon.firehomestarter",
)


def validate_package_name(package: str) -> str:
    if not isinstance(package, str) or not _PACKAGE_RE.fullmatch(package):
        raise ValidationError(
            f"Invalid Android package name: {package!r}. Expected dot-separated identifiers like 'com.example.app'."
        )
    return package


def validate_activity_name(activity: str) -> str:
    if not isinstance(activity, str) or not _ACTIVITY_RE.fullmatch(activity):
        raise ValidationError(
            f"Invalid Android activity name: {activity!r}."
        )
    return activity


def validate_device_serial(serial: str) -> str:
    if not isinstance(serial, str) or not _DEVICE_SERIAL_RE.fullmatch(serial):
        raise ValidationError(
            f"Invalid ADB device serial: {serial!r}."
        )
    if serial.startswith("-"):
        raise ValidationError("ADB device serial cannot start with '-'.")
    return serial


def validate_key_name(key: str) -> tuple[str, str]:
    if not isinstance(key, str):
        raise ValidationError("Key must be a string.")
    normalized = key.strip().upper()
    if normalized not in ALLOWED_KEYS:
        allowed = ", ".join(sorted(ALLOWED_KEYS))
        raise ValidationError(f"Disallowed key {key!r}. Allowed keys: {allowed}.")
    return normalized, ALLOWED_KEYS[normalized]


def validate_logcat_tag(tag: str) -> str:
    if not isinstance(tag, str):
        raise ValidationError("Logcat tag must be a string.")
    # Allow optional ":PRIORITY" suffix such as "MyTag:D"
    if ":" in tag:
        name, prio = tag.rsplit(":", 1)
        if not _LOGCAT_TAG_RE.fullmatch(name) or prio not in _LOGCAT_PRIORITIES:
            raise ValidationError(f"Invalid logcat tag filter: {tag!r}.")
        return f"{name}:{prio}"
    if not _LOGCAT_TAG_RE.fullmatch(tag):
        raise ValidationError(f"Invalid logcat tag: {tag!r}.")
    return f"{tag}:V"


def validate_input_text(text: str) -> str:
    """Validate and encode text for Android 'input text'.

    Rejects all shell metacharacters so device-side '/system/bin/sh' cannot
    interpret anything as command syntax. Spaces are encoded as '%s' per
    Android's 'input text' specification.
    """
    if not isinstance(text, str) or not text:
        raise ValidationError("Text must be a non-empty string.")
    if not _SAFE_INPUT_TEXT_RE.fullmatch(text):
        raise ValidationError(
            "Text contains disallowed or unsafe characters. Allowed: letters, digits, spaces, and .,_:@/+-= (max 200 chars)."
        )
    return text.replace(" ", "%s")


def validate_bounded_int(name: str, value: int, *, minimum: int, maximum: int) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise ValidationError(f"{name} must be an integer.")
    if value < minimum or value > maximum:
        raise ValidationError(f"{name} must be between {minimum} and {maximum}, got {value}.")
    return value


def validate_bounded_float(name: str, value: float | int, *, minimum: float, maximum: float) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValidationError(f"{name} must be a number.")
    fval = float(value)
    if fval < minimum or fval > maximum:
        raise ValidationError(f"{name} must be between {minimum} and {maximum}, got {value}.")
    return fval


def validate_safe_output_path(base_dir: Path, filename: str, *, required_suffix: str) -> Path:
    """Resolve a filename strictly inside base_dir, blocking any path traversal."""
    if not isinstance(filename, str) or not filename.strip():
        raise ValidationError("Filename must be a non-empty string.")
    clean = filename.strip()
    if "/" in clean or "\\" in clean or ".." in clean:
        raise ValidationError(f"Path traversal or directory separators are not allowed in filename: {filename!r}.")
    if not _SAFE_FILENAME_RE.fullmatch(clean):
        raise ValidationError(f"Invalid filename: {filename!r}.")
    if not clean.lower().endswith(required_suffix.lower()):
        clean = f"{clean}{required_suffix}"

    base_resolved = base_dir.resolve()
    target = (base_resolved / clean).resolve()
    try:
        target.relative_to(base_resolved)
    except ValueError as exc:
        raise ValidationError("Resolved output path escapes the configured output directory.") from exc
    return target


def validate_apk_path(apk_path: str, *, allowed_apk_dir: Path | None = None) -> Path:
    """Validate an APK file path before running 'adb install -r'."""
    if not isinstance(apk_path, str) or not apk_path.strip():
        raise ValidationError("apk_path must be a non-empty string.")
    if "\x00" in apk_path:
        raise ValidationError("apk_path contains null bytes.")

    raw_path = Path(apk_path)
    if ".." in raw_path.parts:
        raise ValidationError("Path traversal ('..') is not allowed in apk_path.")

    resolved = raw_path.expanduser().resolve()
    if allowed_apk_dir is not None:
        base_resolved = allowed_apk_dir.resolve()
        try:
            resolved.relative_to(base_resolved)
        except ValueError as exc:
            raise ValidationError(
                f"APK path must be inside configured TV_TEST_APK_DIR ({base_resolved})."
            ) from exc

    if resolved.suffix.lower() != ".apk":
        raise ValidationError("apk_path must point to a .apk file.")
    if not resolved.is_file():
        raise ValidationError(f"APK file does not exist: {resolved}")

    # Verify ZIP/APK magic header (PK\x03\x04)
    with resolved.open("rb") as fh:
        magic = fh.read(4)
    if magic != b"PK\x03\x04":
        raise ValidationError("File does not have a valid APK/ZIP header.")
    return resolved


def validate_force_stop_allowed(package: str, allowed_packages: frozenset[str]) -> str:
    pkg = validate_package_name(package)
    if pkg == "android" or any(pkg.startswith(prefix) for prefix in PROTECTED_SYSTEM_PREFIXES if prefix != "android"):
        raise ValidationError(f"Refusing to force-stop protected system package: {pkg}")
    if not allowed_packages:
        raise ValidationError(
            "force_stop_app is disabled until TV_TEST_ALLOWED_PACKAGES is explicitly configured."
        )
    if pkg not in allowed_packages:
        raise ValidationError(
            f"Package {pkg!r} is not in TV_TEST_ALLOWED_PACKAGES. Refusing to force-stop."
        )
    return pkg
