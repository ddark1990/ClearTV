"""Safe ADB subprocess wrapper with defense-in-depth command guards.

All ADB invocations run with 'shell=False' and pass through a safety gate
that makes destructive commands ('uninstall', 'pm disable', 'pm clear',
'settings put', 'logcat -c', 'reboot', etc.) impossible to execute.
"""

from __future__ import annotations

import queue
import subprocess
import threading
import time
from dataclasses import dataclass
from typing import Protocol, Sequence

from .validators import ValidationError, validate_device_serial


class AdbError(RuntimeError):
    """Raised when an ADB command fails or times out."""


@dataclass(frozen=True)
class AdbResult:
    returncode: int
    stdout: str
    stderr: str


@dataclass(frozen=True)
class AdbBytesResult:
    returncode: int
    stdout: bytes
    stderr: str


class AdbRunner(Protocol):
    """Protocol for executing validated ADB commands (mockable in tests)."""

    def run_text(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        timeout_s: float = 15.0,
    ) -> AdbResult: ...

    def run_bytes(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        timeout_s: float = 15.0,
    ) -> AdbBytesResult: ...

    def stream_lines(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        duration_s: float = 10.0,
        max_lines: int = 500,
    ) -> tuple[list[str], bool]: ...


_FORBIDDEN_TOP_LEVEL = frozenset({
    "uninstall",
    "reboot",
    "root",
    "unroot",
    "remount",
    "sideload",
    "disable-verity",
    "enable-verity",
    "push",
    "sync",
    "backup",
    "restore",
})

_FORBIDDEN_SHELL_TOKENS = frozenset({
    "uninstall",
    "reboot",
    "su",
    "rm",
    "dd",
    "mkfs",
    "setprop",
    "svc",
})

_FORBIDDEN_SHELL_SEQUENCES: tuple[tuple[str, ...], ...] = (
    ("pm", "disable"),
    ("pm", "disable-user"),
    ("pm", "uninstall"),
    ("pm", "clear"),
    ("pm", "hide"),
    ("settings", "put"),
    ("settings", "delete"),
    ("logcat", "-c"),
    ("logcat", "--clear"),
    ("adb", "uninstall"),
)


def assert_safe_adb_args(args: Sequence[str]) -> None:
    """Defense-in-depth verifier that blocks destructive ADB operations."""
    if not args:
        raise ValidationError("ADB arguments cannot be empty.")

    tokens = [str(a) for a in args]
    top = tokens[0].lower()

    if top in _FORBIDDEN_TOP_LEVEL:
        raise ValidationError(f"Destructive ADB command is forbidden: {top!r}")

    if top == "install":
        if len(tokens) != 3 or tokens[1] != "-r":
            raise ValidationError("Only 'adb install -r <apk_path>' is permitted.")
        return

    if top == "logcat":
        for tok in tokens[1:]:
            if tok in ("-c", "--clear") or (tok.startswith("-") and not tok.startswith("--") and "c" in tok[1:]):
                raise ValidationError("Clearing logcat ('logcat -c') is strictly forbidden.")
        return

    if top in ("shell", "exec-out"):
        sub = [t.lower() for t in tokens[1:]]
        for tok in sub:
            if tok in _FORBIDDEN_SHELL_TOKENS:
                raise ValidationError(f"Forbidden shell token in ADB command: {tok!r}")
        for seq in _FORBIDDEN_SHELL_SEQUENCES:
            seq_len = len(seq)
            for idx in range(len(sub) - seq_len + 1):
                if tuple(sub[idx : idx + seq_len]) == seq:
                    raise ValidationError(f"Forbidden ADB shell command sequence: {' '.join(seq)!r}")
        if sub and sub[0] == "logcat":
            for tok in sub[1:]:
                if tok in ("-c", "--clear") or (tok.startswith("-") and not tok.startswith("--") and "c" in tok[1:]):
                    raise ValidationError("Clearing logcat ('logcat -c') is strictly forbidden.")


class SubprocessAdbRunner:
    """Real ADB runner using 'subprocess.run(..., shell=False)'."""

    def __init__(self, adb_path: str = "adb", default_device: str | None = None) -> None:
        self.adb_path = adb_path
        self.default_device = validate_device_serial(default_device) if default_device else None

    def _build_argv(self, args: Sequence[str], *, device: str | None = None) -> list[str]:
        assert_safe_adb_args(args)
        argv = [self.adb_path]
        if args[0] != "devices":
            target = device or self.default_device
            if not target:
                raise AdbError(
                    "No target device specified. Pass 'device' or set TV_TEST_DEVICE."
                )
            argv.extend(["-s", validate_device_serial(target)])
        argv.extend(args)
        return argv

    def run_text(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        timeout_s: float = 15.0,
    ) -> AdbResult:
        argv = self._build_argv(args, device=device)
        try:
            proc = subprocess.run(
                argv,
                shell=False,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=timeout_s,
                check=False,
            )
        except FileNotFoundError as exc:
            raise AdbError(f"ADB binary not found at {self.adb_path!r}.") from exc
        except subprocess.TimeoutExpired as exc:
            raise AdbError(f"ADB command timed out after {timeout_s:.1f}s.") from exc
        return AdbResult(returncode=proc.returncode, stdout=proc.stdout, stderr=proc.stderr)

    def run_bytes(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        timeout_s: float = 15.0,
    ) -> AdbBytesResult:
        argv = self._build_argv(args, device=device)
        try:
            proc = subprocess.run(
                argv,
                shell=False,
                capture_output=True,
                timeout=timeout_s,
                check=False,
            )
        except FileNotFoundError as exc:
            raise AdbError(f"ADB binary not found at {self.adb_path!r}.") from exc
        except subprocess.TimeoutExpired as exc:
            raise AdbError(f"ADB command timed out after {timeout_s:.1f}s.") from exc
        return AdbBytesResult(
            returncode=proc.returncode,
            stdout=proc.stdout,
            stderr=proc.stderr.decode("utf-8", errors="replace"),
        )

    def stream_lines(
        self,
        args: Sequence[str],
        *,
        device: str | None = None,
        duration_s: float = 10.0,
        max_lines: int = 500,
    ) -> tuple[list[str], bool]:
        """Cross-platform bounded stdout line streamer (works on Linux, macOS, Windows)."""
        argv = self._build_argv(args, device=device)
        lines: list[str] = []
        truncated = False
        deadline = time.monotonic() + duration_s

        try:
            proc = subprocess.Popen(
                argv,
                shell=False,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
        except FileNotFoundError as exc:
            raise AdbError(f"ADB binary not found at {self.adb_path!r}.") from exc

        line_queue: queue.Queue[str | None] = queue.Queue()

        def _reader() -> None:
            assert proc.stdout is not None
            try:
                for raw in proc.stdout:
                    line_queue.put(raw.rstrip("\r\n"))
            finally:
                line_queue.put(None)

        thread = threading.Thread(target=_reader, daemon=True)
        thread.start()

        try:
            while time.monotonic() < deadline:
                remaining = max(0.05, deadline - time.monotonic())
                try:
                    item = line_queue.get(timeout=min(0.25, remaining))
                except queue.Empty:
                    if proc.poll() is not None:
                        break
                    continue
                if item is None:
                    break
                if len(lines) < max_lines:
                    lines.append(item)
                else:
                    truncated = True
                    break
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=2.0)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=2.0)
            thread.join(timeout=1.0)

        return lines, truncated
