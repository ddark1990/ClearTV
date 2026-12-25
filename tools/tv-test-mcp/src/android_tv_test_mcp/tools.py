"""All 19 Android TV testing MCP tools, JSON schemas, and focus-aware navigation engine."""

from __future__ import annotations

import hashlib
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Callable

from .adb import AdbError, AdbRunner
from .config import ServerConfig
from .parsers import (
    UiElement,
    UiTree,
    parse_app_meminfo,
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
from .validators import (
    ALLOWED_KEYS,
    ValidationError,
    validate_activity_name,
    validate_apk_path,
    validate_bounded_float,
    validate_bounded_int,
    validate_device_serial,
    validate_force_stop_allowed,
    validate_input_text,
    validate_key_name,
    validate_logcat_tag,
    validate_package_name,
    validate_safe_output_path,
)


@dataclass(frozen=True)
class ToolSpec:
    name: str
    description: str
    input_schema: dict[str, Any]
    handler: Callable[[dict[str, Any]], dict[str, Any]]


def _is_editable_element(elem: UiElement | None) -> bool:
    if elem is None:
        return False
    cls = elem.class_name.lower()
    return "edittext" in cls or "search" in cls or "autocompletetextview" in cls


class AndroidTvTestToolset:
    """Implements all focus-aware inspection, navigation, sync, diagnostics, and lifecycle tools."""

    def __init__(
        self,
        config: ServerConfig,
        adb: AdbRunner,
        *,
        sleep_fn: Callable[[float], None] = time.sleep,
        monotonic_fn: Callable[[], float] = time.monotonic,
    ) -> None:
        self.config = config
        self.adb = adb
        self._sleep = sleep_fn
        self._monotonic = monotonic_fn
        self._specs: dict[str, ToolSpec] = {spec.name: spec for spec in self._build_specs()}

    def list_tools(self) -> list[dict[str, Any]]:
        return [
            {
                "name": spec.name,
                "description": spec.description,
                "inputSchema": spec.input_schema,
            }
            for spec in self._specs.values()
        ]

    def call_tool(self, name: str, arguments: dict[str, Any] | None) -> dict[str, Any]:
        spec = self._specs.get(name)
        if spec is None:
            raise KeyError(f"Unknown tool: {name}")
        args = arguments if isinstance(arguments, dict) else {}
        return spec.handler(args)

    # ------------------------------------------------------------------
    # Internal helpers
    # ------------------------------------------------------------------

    def _device(self, args: dict[str, Any]) -> str | None:
        raw = args.get("device")
        if raw is None or raw == "":
            return self.config.default_device
        return validate_device_serial(raw)

    def _get_foreground(self, device: str | None) -> dict[str, str | None]:
        res = self.adb.run_text(["shell", "dumpsys", "activity", "activities"], device=device)
        fg = parse_foreground_activity(res.stdout)
        if fg["package"] is None:
            win_res = self.adb.run_text(["shell", "dumpsys", "window", "windows"], device=device)
            fg = parse_foreground_activity(win_res.stdout)
        return fg

    def _get_awake(self, device: str | None) -> bool | None:
        res = self.adb.run_text(["shell", "dumpsys", "power"], device=device)
        return parse_screen_awake(res.stdout)

    def _dump_ui_tree(self, device: str | None) -> UiTree:
        # Retry once on transient uiautomator idle-state errors during animations/video playback.
        last_tree: UiTree | None = None
        for attempt in range(2):
            res = self.adb.run_text(["exec-out", "uiautomator", "dump", "/dev/tty"], device=device)
            tree = parse_ui_hierarchy(res.stdout)
            if tree.parse_error is None:
                return tree
            last_tree = tree
            if attempt == 0 and "idle" in (res.stdout + res.stderr).lower():
                self._sleep(0.25)
                continue
            break
        assert last_tree is not None
        return last_tree

    def _screen_snapshot(self, device: str | None, *, max_focusable: int = 40) -> dict[str, Any]:
        fg = self._get_foreground(device)
        awake = self._get_awake(device)
        tree = self._dump_ui_tree(device)
        focusable_list = [
            {
                "label": el.label,
                "resource_id": el.resource_id,
                "class": el.class_name,
                "focused": el.focused,
                "bounds": el.bounds.to_dict() if el.bounds else None,
            }
            for el in tree.focusable[:max_focusable]
        ]
        result: dict[str, Any] = {
            "foreground": fg,
            "screen_awake": awake,
            "focused": tree.focused.to_dict() if tree.focused else None,
            "focusable_count": len(tree.focusable),
            "focusable_elements": focusable_list,
        }
        if tree.parse_error:
            result["ui_dump_error"] = tree.parse_error
        return result

    # ------------------------------------------------------------------
    # 1. UI & Focus Inspection
    # ------------------------------------------------------------------

    def get_screen_state(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        max_focusable = validate_bounded_int(
            "max_focusable", args.get("max_focusable", 40), minimum=1, maximum=200
        )
        return self._screen_snapshot(device, max_focusable=max_focusable)

    def find_elements(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        text = args.get("text")
        content_desc = args.get("content_desc")
        resource_id = args.get("resource_id")
        if text is None and content_desc is None and resource_id is None:
            raise ValidationError("Provide at least one of 'text', 'content_desc', or 'resource_id'.")
        focusable_only = bool(args.get("focusable_only", False))
        limit = validate_bounded_int("limit", args.get("limit", 25), minimum=1, maximum=100)

        tree = self._dump_ui_tree(device)
        if tree.parse_error:
            return {"matches": [], "count": 0, "ui_dump_error": tree.parse_error}

        pool = tree.focusable if focusable_only else tree.elements
        matches = [
            el.to_dict()
            for el in pool
            if el.matches(text=text, content_desc=content_desc, resource_id=resource_id)
        ]
        return {
            "count": len(matches),
            "matches": matches[:limit],
            "truncated": len(matches) > limit,
        }

    def capture_screenshot(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        filename = args.get("filename")
        if not filename:
            stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
            filename = f"tv-screen-{stamp}.png"

        target_path = validate_safe_output_path(
            self.config.screenshot_dir, filename, required_suffix=".png"
        )
        res = self.adb.run_bytes(["exec-out", "screencap", "-p"], device=device, timeout_s=20.0)
        if res.returncode != 0 or not res.stdout:
            raise AdbError(f"screencap failed (exit {res.returncode}): {res.stderr.strip()}")

        width, height = parse_png_dimensions(res.stdout)
        target_path.parent.mkdir(parents=True, exist_ok=True)
        target_path.write_bytes(res.stdout)

        return {
            "path": str(target_path),
            "bytes": len(res.stdout),
            "width": width,
            "height": height,
            "sha256": hashlib.sha256(res.stdout).hexdigest(),
        }

    # ------------------------------------------------------------------
    # 2. Focus-Aware Safe Navigation
    # ------------------------------------------------------------------

    def press_key(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        key_name, keycode = validate_key_name(args.get("key", ""))
        expect_pkg = validate_package_name(args["expect_package"]) if args.get("expect_package") else None
        expect_act = validate_activity_name(args["expect_activity"]) if args.get("expect_activity") else None
        settle_ms = validate_bounded_int("settle_ms", args.get("settle_ms", 150), minimum=0, maximum=2000)

        before_fg = self._get_foreground(device)
        if expect_pkg and before_fg["package"] != expect_pkg:
            return {
                "pressed": False,
                "aborted": True,
                "reason": "package_mismatch",
                "expected_package": expect_pkg,
                "actual_package": before_fg["package"],
                "foreground": before_fg,
            }
        if expect_act and (not before_fg["activity"] or expect_act not in before_fg["activity"]):
            return {
                "pressed": False,
                "aborted": True,
                "reason": "activity_mismatch",
                "expected_activity": expect_act,
                "actual_activity": before_fg["activity"],
                "foreground": before_fg,
            }

        res = self.adb.run_text(["shell", "input", "keyevent", keycode], device=device)
        if res.returncode != 0:
            raise AdbError(f"input keyevent {keycode} failed: {res.stderr.strip()}")

        if settle_ms > 0:
            self._sleep(settle_ms / 1000.0)

        after_fg = self._get_foreground(device)
        tree = self._dump_ui_tree(device)
        out: dict[str, Any] = {
            "pressed": True,
            "aborted": False,
            "key": key_name,
            "keycode": keycode,
            "foreground_before": before_fg,
            "foreground": after_fg,
            "package_changed": before_fg["package"] != after_fg["package"],
            "focused": tree.focused.to_dict() if tree.focused else None,
        }
        if tree.parse_error:
            out["ui_dump_error"] = tree.parse_error
        return out

    def click_focused(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        expected_label = args.get("expected_label")
        if not isinstance(expected_label, str) or not expected_label.strip():
            raise ValidationError("expected_label must be a non-empty string.")
        expect_pkg = validate_package_name(args["expect_package"]) if args.get("expect_package") else None
        expect_res_id = args.get("expected_resource_id")
        settle_ms = validate_bounded_int("settle_ms", args.get("settle_ms", 250), minimum=0, maximum=2000)

        fg = self._get_foreground(device)
        if expect_pkg and fg["package"] != expect_pkg:
            return {
                "clicked": False,
                "aborted": True,
                "reason": "package_mismatch",
                "expected_package": expect_pkg,
                "actual_package": fg["package"],
                "foreground": fg,
            }

        tree = self._dump_ui_tree(device)
        if tree.parse_error or tree.focused is None:
            return {
                "clicked": False,
                "aborted": True,
                "reason": "no_focused_element",
                "ui_dump_error": tree.parse_error,
                "foreground": fg,
                "focused": None,
            }

        focused = tree.focused
        label_ok = focused.matches(label=expected_label)
        res_ok = True if not expect_res_id else focused.matches(resource_id=str(expect_res_id))
        if not label_ok or not res_ok:
            return {
                "clicked": False,
                "aborted": True,
                "reason": "focus_mismatch",
                "expected_label": expected_label,
                "expected_resource_id": expect_res_id,
                "actual_focused": focused.to_dict(),
                "foreground": fg,
            }

        res = self.adb.run_text(["shell", "input", "keyevent", "KEYCODE_DPAD_CENTER"], device=device)
        if res.returncode != 0:
            raise AdbError(f"input keyevent KEYCODE_DPAD_CENTER failed: {res.stderr.strip()}")

        if settle_ms > 0:
            self._sleep(settle_ms / 1000.0)

        after_fg = self._get_foreground(device)
        after_tree = self._dump_ui_tree(device)
        return {
            "clicked": True,
            "aborted": False,
            "clicked_element": focused.to_dict(),
            "foreground_before": fg,
            "foreground": after_fg,
            "package_changed": fg["package"] != after_fg["package"],
            "focused_after": after_tree.focused.to_dict() if after_tree.focused else None,
        }

    def navigate_to(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        text = args.get("text")
        content_desc = args.get("content_desc")
        resource_id = args.get("resource_id")
        if text is None and content_desc is None and resource_id is None:
            raise ValidationError("Provide at least one of 'text', 'content_desc', or 'resource_id'.")

        expect_pkg = validate_package_name(args["expect_package"]) if args.get("expect_package") else None
        max_steps = validate_bounded_int("max_steps", args.get("max_steps", 12), minimum=1, maximum=25)
        step_delay_ms = validate_bounded_int("step_delay_ms", args.get("step_delay_ms", 150), minimum=0, maximum=1000)
        click_when_reached = bool(args.get("click_when_reached", False))

        initial_fg = self._get_foreground(device)
        locked_pkg = expect_pkg or initial_fg["package"]
        if expect_pkg and initial_fg["package"] != expect_pkg:
            return {
                "reached": False,
                "aborted": True,
                "reason": "package_mismatch",
                "expected_package": expect_pkg,
                "actual_package": initial_fg["package"],
                "steps_taken": 0,
                "history": [],
                "foreground": initial_fg,
            }

        history: list[dict[str, Any]] = []
        last_sig: tuple[Any, ...] | None = None
        prev_sig: tuple[Any, ...] | None = None
        tried_alternate_at_sig: tuple[Any, ...] | None = None

        for step in range(max_steps + 1):
            fg = self._get_foreground(device)
            if locked_pkg and fg["package"] != locked_pkg:
                return {
                    "reached": False,
                    "aborted": True,
                    "reason": "package_changed",
                    "expected_package": locked_pkg,
                    "actual_package": fg["package"],
                    "steps_taken": len(history),
                    "history": history,
                    "foreground": fg,
                }

            tree = self._dump_ui_tree(device)
            if tree.parse_error:
                return {
                    "reached": False,
                    "aborted": True,
                    "reason": "ui_dump_error",
                    "ui_dump_error": tree.parse_error,
                    "steps_taken": len(history),
                    "history": history,
                    "foreground": fg,
                }

            focused = tree.focused
            if focused is not None and focused.matches(
                text=text, content_desc=content_desc, resource_id=resource_id
            ):
                result: dict[str, Any] = {
                    "reached": True,
                    "aborted": False,
                    "steps_taken": len(history),
                    "history": history,
                    "focused": focused.to_dict(),
                    "foreground": fg,
                    "clicked": False,
                }
                if click_when_reached:
                    res = self.adb.run_text(["shell", "input", "keyevent", "KEYCODE_DPAD_CENTER"], device=device)
                    if res.returncode != 0:
                        raise AdbError(f"DPAD_CENTER failed: {res.stderr.strip()}")
                    if step_delay_ms > 0:
                        self._sleep(step_delay_ms / 1000.0)
                    result["clicked"] = True
                    result["foreground_after_click"] = self._get_foreground(device)
                return result

            if step == max_steps:
                return {
                    "reached": False,
                    "aborted": True,
                    "reason": "max_steps_reached",
                    "steps_taken": len(history),
                    "history": history,
                    "focused": focused.to_dict() if focused else None,
                    "foreground": fg,
                }

            if focused is None or focused.bounds is None:
                return {
                    "reached": False,
                    "aborted": True,
                    "reason": "no_focused_element",
                    "steps_taken": len(history),
                    "history": history,
                    "foreground": fg,
                }

            # Locate target among focusable elements first, then all elements with bounds.
            target = next(
                (
                    el
                    for el in tree.focusable
                    if el.bounds is not None
                    and el.matches(text=text, content_desc=content_desc, resource_id=resource_id)
                ),
                None,
            )
            if target is None:
                target = next(
                    (
                        el
                        for el in tree.elements
                        if el.bounds is not None
                        and el.bounds.is_visible
                        and el.matches(text=text, content_desc=content_desc, resource_id=resource_id)
                    ),
                    None,
                )
            if target is None or target.bounds is None:
                return {
                    "reached": False,
                    "aborted": True,
                    "reason": "target_not_found",
                    "steps_taken": len(history),
                    "history": history,
                    "focused": focused.to_dict(),
                    "foreground": fg,
                }

            sig = (focused.resource_id, focused.label, focused.bounds)
            dx = target.bounds.center_x - focused.bounds.center_x
            dy = target.bounds.center_y - focused.bounds.center_y

            horiz_key = "RIGHT" if dx > 0 else ("LEFT" if dx < 0 else None)
            vert_key = "DOWN" if dy > 0 else ("UP" if dy < 0 else None)

            if abs(dx) >= abs(dy):
                primary_key, secondary_key = horiz_key, vert_key
            else:
                primary_key, secondary_key = vert_key, horiz_key

            chosen_key = primary_key or secondary_key

            # Stuck & oscillation detection
            if last_sig is not None and sig == last_sig:
                if secondary_key and tried_alternate_at_sig != sig:
                    chosen_key = secondary_key
                    tried_alternate_at_sig = sig
                else:
                    return {
                        "reached": False,
                        "aborted": True,
                        "reason": "stuck",
                        "steps_taken": len(history),
                        "history": history,
                        "focused": focused.to_dict(),
                        "target": target.to_dict(),
                        "foreground": fg,
                    }
            elif prev_sig is not None and sig == prev_sig and len(history) >= 2:
                return {
                    "reached": False,
                    "aborted": True,
                    "reason": "oscillating",
                    "steps_taken": len(history),
                    "history": history,
                    "focused": focused.to_dict(),
                    "target": target.to_dict(),
                    "foreground": fg,
                }
            else:
                prev_sig = last_sig
                last_sig = sig
                tried_alternate_at_sig = None

            if chosen_key is None:
                return {
                    "reached": False,
                    "aborted": True,
                    "reason": "zero_delta_not_matched",
                    "steps_taken": len(history),
                    "history": history,
                    "focused": focused.to_dict(),
                    "target": target.to_dict(),
                    "foreground": fg,
                }

            _, keycode = validate_key_name(chosen_key)
            res = self.adb.run_text(["shell", "input", "keyevent", keycode], device=device)
            if res.returncode != 0:
                raise AdbError(f"input keyevent {keycode} failed: {res.stderr.strip()}")

            history.append({
                "step": len(history) + 1,
                "key": chosen_key,
                "from_label": focused.label,
                "dx": dx,
                "dy": dy,
            })

            if step_delay_ms > 0:
                self._sleep(step_delay_ms / 1000.0)

        return {
            "reached": False,
            "aborted": True,
            "reason": "max_steps_reached",
            "steps_taken": len(history),
            "history": history,
        }

    def input_text(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        raw_text = args.get("text", "")
        encoded = validate_input_text(raw_text)
        expect_pkg = validate_package_name(args["expect_package"]) if args.get("expect_package") else None
        require_editable = bool(args.get("require_editable", True))

        fg = self._get_foreground(device)
        if expect_pkg and fg["package"] != expect_pkg:
            return {
                "entered": False,
                "aborted": True,
                "reason": "package_mismatch",
                "expected_package": expect_pkg,
                "actual_package": fg["package"],
                "foreground": fg,
            }

        if require_editable:
            tree = self._dump_ui_tree(device)
            if not _is_editable_element(tree.focused):
                return {
                    "entered": False,
                    "aborted": True,
                    "reason": "focused_element_not_editable",
                    "focused": tree.focused.to_dict() if tree.focused else None,
                    "foreground": fg,
                }

        res = self.adb.run_text(["shell", "input", "text", encoded], device=device)
        if res.returncode != 0:
            raise AdbError(f"input text failed: {res.stderr.strip()}")

        return {
            "entered": True,
            "aborted": False,
            "length": len(raw_text),
            "foreground": fg,
        }

    # ------------------------------------------------------------------
    # 3. Synchronization
    # ------------------------------------------------------------------

    def wait_for_element(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        text = args.get("text")
        content_desc = args.get("content_desc")
        resource_id = args.get("resource_id")
        if text is None and content_desc is None and resource_id is None:
            raise ValidationError("Provide at least one of 'text', 'content_desc', or 'resource_id'.")

        state = str(args.get("state", "present")).lower()
        if state not in ("present", "gone"):
            raise ValidationError("state must be 'present' or 'gone'.")

        timeout_s = validate_bounded_float("timeout_s", args.get("timeout_s", 10.0), minimum=0.5, maximum=30.0)
        poll_ms = validate_bounded_int("poll_interval_ms", args.get("poll_interval_ms", 500), minimum=100, maximum=2000)

        start = self._monotonic()
        deadline = start + timeout_s
        polls = 0

        while True:
            polls += 1
            tree = self._dump_ui_tree(device)
            matched = next(
                (
                    el
                    for el in tree.elements
                    if el.matches(text=text, content_desc=content_desc, resource_id=resource_id)
                ),
                None,
            )
            if state == "present" and matched is not None:
                return {
                    "matched": True,
                    "state": state,
                    "elapsed_s": round(self._monotonic() - start, 2),
                    "polls": polls,
                    "element": matched.to_dict(),
                }
            if state == "gone" and matched is None and tree.parse_error is None:
                return {
                    "matched": True,
                    "state": state,
                    "elapsed_s": round(self._monotonic() - start, 2),
                    "polls": polls,
                    "element": None,
                }
            if self._monotonic() >= deadline:
                return {
                    "matched": False,
                    "timed_out": True,
                    "state": state,
                    "elapsed_s": round(self._monotonic() - start, 2),
                    "polls": polls,
                    "focused": tree.focused.to_dict() if tree.focused else None,
                }
            self._sleep(poll_ms / 1000.0)

    def wait_for_activity(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        package = validate_package_name(args.get("package", ""))
        activity = validate_activity_name(args["activity"]) if args.get("activity") else None
        timeout_s = validate_bounded_float("timeout_s", args.get("timeout_s", 10.0), minimum=0.5, maximum=30.0)
        poll_ms = validate_bounded_int("poll_interval_ms", args.get("poll_interval_ms", 500), minimum=100, maximum=2000)

        start = self._monotonic()
        deadline = start + timeout_s
        polls = 0

        while True:
            polls += 1
            fg = self._get_foreground(device)
            pkg_ok = fg["package"] == package
            act_ok = True if activity is None else (fg["activity"] is not None and activity in fg["activity"])
            if pkg_ok and act_ok:
                return {
                    "matched": True,
                    "elapsed_s": round(self._monotonic() - start, 2),
                    "polls": polls,
                    "foreground": fg,
                }
            if self._monotonic() >= deadline:
                return {
                    "matched": False,
                    "timed_out": True,
                    "elapsed_s": round(self._monotonic() - start, 2),
                    "polls": polls,
                    "foreground": fg,
                }
            self._sleep(poll_ms / 1000.0)

    # ------------------------------------------------------------------
    # 4. Playback, Health & Diagnostics
    # ------------------------------------------------------------------

    def get_playback_state(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        ms_res = self.adb.run_text(["shell", "dumpsys", "media_session"], device=device)
        au_res = self.adb.run_text(["shell", "dumpsys", "audio"], device=device)
        return parse_playback_state(ms_res.stdout, au_res.stdout)

    def read_logs(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        raw_tags = args.get("tags") or []
        if not isinstance(raw_tags, list):
            raise ValidationError("tags must be a list of tag strings.")
        if len(raw_tags) > 20:
            raise ValidationError("At most 20 logcat tags may be specified.")
        tags = [validate_logcat_tag(t) for t in raw_tags]
        max_lines = validate_bounded_int("max_lines", args.get("max_lines", 200), minimum=1, maximum=2000)

        cmd = ["logcat", "-d", "-v", "time", "-t", str(max_lines)]
        if tags:
            cmd.append("-s")
            cmd.extend(tags)

        res = self.adb.run_text(cmd, device=device, timeout_s=20.0)
        lines = res.stdout.splitlines()
        return {
            "line_count": len(lines),
            "tags": tags,
            "lines": lines[-max_lines:],
        }

    def stream_logs_window(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        raw_tags = args.get("tags") or []
        if not isinstance(raw_tags, list):
            raise ValidationError("tags must be a list of tag strings.")
        if len(raw_tags) > 20:
            raise ValidationError("At most 20 logcat tags may be specified.")
        tags = [validate_logcat_tag(t) for t in raw_tags]
        duration_s = validate_bounded_float("duration_s", args.get("duration_s", 10.0), minimum=1.0, maximum=60.0)
        max_lines = validate_bounded_int("max_lines", args.get("max_lines", 500), minimum=1, maximum=5000)
        save_filename = args.get("save_filename")

        save_path = (
            validate_safe_output_path(self.config.log_dir, save_filename, required_suffix=".log")
            if save_filename
            else None
        )

        # -T 1 starts from now without clearing the ring buffer (never uses -c).
        cmd = ["logcat", "-v", "time", "-T", "1"]
        if tags:
            cmd.append("-s")
            cmd.extend(tags)

        lines, truncated = self.adb.stream_lines(
            cmd, device=device, duration_s=duration_s, max_lines=max_lines
        )

        saved_to: str | None = None
        if save_path is not None:
            save_path.parent.mkdir(parents=True, exist_ok=True)
            save_path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")
            saved_to = str(save_path)

        return {
            "duration_s": duration_s,
            "tags": tags,
            "line_count": len(lines),
            "truncated": truncated,
            "saved_path": saved_to,
            "lines": lines,
        }

    def get_memory_stats(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        package = validate_package_name(args["package"]) if args.get("package") is not None else None

        proc_res = self.adb.run_text(["shell", "cat", "/proc/meminfo"], device=device)
        out: dict[str, Any] = {"system": parse_proc_meminfo(proc_res.stdout)}

        if package:
            app_res = self.adb.run_text(["shell", "dumpsys", "meminfo", package], device=device)
            out["app"] = {"package": package, **parse_app_meminfo(app_res.stdout)}

        return out

    def check_crashes(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        package = validate_package_name(args["package"]) if args.get("package") is not None else None
        max_lines = validate_bounded_int("max_lines", args.get("max_lines", 1000), minimum=50, maximum=5000)

        res = self.adb.run_text(["logcat", "-d", "-v", "time", "-t", str(max_lines)], device=device)
        events = parse_crashes(res.stdout, package=package)
        return {
            "package": package,
            "crash_count": len(events),
            "has_crashes": len(events) > 0,
            "events": events,
        }

    # ------------------------------------------------------------------
    # 5. Device & App Lifecycle (strictly safe subset)
    # ------------------------------------------------------------------

    def list_devices(self, args: dict[str, Any]) -> dict[str, Any]:
        res = self.adb.run_text(["devices", "-l"])
        devices = parse_devices_list(res.stdout)
        return {"count": len(devices), "devices": devices}

    def get_device_info(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        props = {
            "model": "ro.product.model",
            "manufacturer": "ro.product.manufacturer",
            "android_version": "ro.build.version.release",
            "sdk": "ro.build.version.sdk",
            "abi": "ro.product.cpu.abi",
        }
        info: dict[str, Any] = {}
        for key, prop in props.items():
            r = self.adb.run_text(["shell", "getprop", prop], device=device)
            info[key] = r.stdout.strip() or None

        mem_res = self.adb.run_text(["shell", "cat", "/proc/meminfo"], device=device)
        mem = parse_proc_meminfo(mem_res.stdout)
        info["mem_total_mb"] = mem["mem_total_mb"]
        info["mem_available_mb"] = mem["mem_available_mb"]

        wv_res = self.adb.run_text(["shell", "dumpsys", "webviewupdate"], device=device)
        info["webview"] = parse_webview_info(wv_res.stdout)

        wm_res = self.adb.run_text(["shell", "wm", "size"], device=device)
        info["resolution"] = wm_res.stdout.strip() or None
        return info

    def launch_app(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        package = validate_package_name(args.get("package", ""))
        activity = validate_activity_name(args["activity"]) if args.get("activity") else None

        if activity:
            component = f"{package}/{activity}"
            res = self.adb.run_text(["shell", "am", "start", "-n", component], device=device)
        else:
            res = self.adb.run_text(
                ["shell", "monkey", "-p", package, "-c", "android.intent.category.LEANBACK_LAUNCHER", "1"],
                device=device,
            )
            if res.returncode != 0 or "No activities found" in (res.stdout + res.stderr):
                res = self.adb.run_text(
                    ["shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1"],
                    device=device,
                )

        if res.returncode != 0:
            raise AdbError(f"launch_app failed (exit {res.returncode}): {(res.stderr or res.stdout).strip()}")

        fg = self._get_foreground(device)
        return {
            "launched": True,
            "package": package,
            "activity": activity,
            "foreground": fg,
        }

    def install_apk(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        apk_path = validate_apk_path(
            args.get("apk_path", ""), allowed_apk_dir=self.config.apk_dir
        )
        package = validate_package_name(args["package"]) if args.get("package") is not None else None

        res = self.adb.run_text(["install", "-r", str(apk_path)], device=device, timeout_s=120.0)
        if res.returncode != 0 or "Failure" in (res.stdout + res.stderr):
            raise AdbError(f"adb install -r failed: {(res.stderr or res.stdout).strip()}")

        version_info: dict[str, Any] = {"version_code": None, "version_name": None}
        if package:
            pkg_res = self.adb.run_text(["shell", "dumpsys", "package", package], device=device)
            version_info = parse_package_version(pkg_res.stdout)

        return {
            "installed": True,
            "apk_path": str(apk_path),
            "package": package,
            "version_code": version_info["version_code"],
            "version_name": version_info["version_name"],
            "output": res.stdout.strip(),
        }

    def force_stop_app(self, args: dict[str, Any]) -> dict[str, Any]:
        device = self._device(args)
        package = validate_force_stop_allowed(
            args.get("package", ""), self.config.allowed_packages
        )
        res = self.adb.run_text(["shell", "am", "force-stop", package], device=device)
        if res.returncode != 0:
            raise AdbError(f"am force-stop failed: {res.stderr.strip()}")
        return {"stopped": True, "package": package}

    # ------------------------------------------------------------------
    # Tool registry & JSON Schemas
    # ------------------------------------------------------------------

    def _build_specs(self) -> list[ToolSpec]:
        dev_prop = {"type": "string", "description": "Optional ADB device serial (defaults to TV_TEST_DEVICE)."}
        return [
            ToolSpec(
                name="get_screen_state",
                description="Return foreground package/activity, screen awake status, currently focused UI element, and visible focusable elements from uiautomator.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "max_focusable": {"type": "integer", "minimum": 1, "maximum": 200, "default": 40},
                    },
                    "additionalProperties": False,
                },
                handler=self.get_screen_state,
            ),
            ToolSpec(
                name="find_elements",
                description="Search the live Android TV UI hierarchy by text, content_desc, or resource_id (case-insensitive substring match).",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "text": {"type": "string"},
                        "content_desc": {"type": "string"},
                        "resource_id": {"type": "string"},
                        "focusable_only": {"type": "boolean", "default": False},
                        "limit": {"type": "integer", "minimum": 1, "maximum": 100, "default": 25},
                    },
                    "additionalProperties": False,
                },
                handler=self.find_elements,
            ),
            ToolSpec(
                name="capture_screenshot",
                description="Capture a PNG screenshot via 'adb exec-out screencap -p' into the configured safe screenshot directory and return path, byte size, and dimensions.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "filename": {"type": "string", "description": "Optional safe filename (no paths or '..')."},
                    },
                    "additionalProperties": False,
                },
                handler=self.capture_screenshot,
            ),
            ToolSpec(
                name="press_key",
                description="Send ONE allowlisted remote key, optionally enforcing expect_package/expect_activity before pressing, and return updated focus and foreground activity.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "key": {"type": "string", "enum": sorted(ALLOWED_KEYS.keys())},
                        "expect_package": {"type": "string"},
                        "expect_activity": {"type": "string"},
                        "settle_ms": {"type": "integer", "minimum": 0, "maximum": 2000, "default": 150},
                    },
                    "required": ["key"],
                    "additionalProperties": False,
                },
                handler=self.press_key,
            ),
            ToolSpec(
                name="click_focused",
                description="Safely press DPAD_CENTER ONLY if the currently focused element matches expected_label (and optional expect_package/expected_resource_id); otherwise abort and report what is actually focused.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "expected_label": {"type": "string"},
                        "expect_package": {"type": "string"},
                        "expected_resource_id": {"type": "string"},
                        "settle_ms": {"type": "integer", "minimum": 0, "maximum": 2000, "default": 250},
                    },
                    "required": ["expected_label"],
                    "additionalProperties": False,
                },
                handler=self.click_focused,
            ),
            ToolSpec(
                name="navigate_to",
                description="Step-by-step focus-verified D-pad navigation toward a visible element using bounding-box geometry. Checks foreground package and focus after every step and aborts on package drift or stuck focus.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "text": {"type": "string"},
                        "content_desc": {"type": "string"},
                        "resource_id": {"type": "string"},
                        "expect_package": {"type": "string"},
                        "max_steps": {"type": "integer", "minimum": 1, "maximum": 25, "default": 12},
                        "step_delay_ms": {"type": "integer", "minimum": 0, "maximum": 1000, "default": 150},
                        "click_when_reached": {"type": "boolean", "default": False},
                    },
                    "additionalProperties": False,
                },
                handler=self.navigate_to,
            ),
            ToolSpec(
                name="input_text",
                description="Safely type validated text into a focused text field (rejects shell metacharacters, optionally enforces expect_package and editable focus).",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "text": {"type": "string"},
                        "expect_package": {"type": "string"},
                        "require_editable": {"type": "boolean", "default": True},
                    },
                    "required": ["text"],
                    "additionalProperties": False,
                },
                handler=self.input_text,
            ),
            ToolSpec(
                name="wait_for_element",
                description="Poll the live UI hierarchy until a matching element appears (or disappears when state='gone') or timeout is reached.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "text": {"type": "string"},
                        "content_desc": {"type": "string"},
                        "resource_id": {"type": "string"},
                        "state": {"type": "string", "enum": ["present", "gone"], "default": "present"},
                        "timeout_s": {"type": "number", "minimum": 0.5, "maximum": 30.0, "default": 10.0},
                        "poll_interval_ms": {"type": "integer", "minimum": 100, "maximum": 2000, "default": 500},
                    },
                    "additionalProperties": False,
                },
                handler=self.wait_for_element,
            ),
            ToolSpec(
                name="wait_for_activity",
                description="Poll foreground activity until the expected package (and optional activity) is resumed or timeout expires.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "package": {"type": "string"},
                        "activity": {"type": "string"},
                        "timeout_s": {"type": "number", "minimum": 0.5, "maximum": 30.0, "default": 10.0},
                        "poll_interval_ms": {"type": "integer", "minimum": 100, "maximum": 2000, "default": 500},
                    },
                    "required": ["package"],
                    "additionalProperties": False,
                },
                handler=self.wait_for_activity,
            ),
            ToolSpec(
                name="get_playback_state",
                description="Inspect dumpsys media_session and dumpsys audio to report playback state (playing/paused/buffering/none), active session package, position, and audio active status.",
                input_schema={
                    "type": "object",
                    "properties": {"device": dev_prop},
                    "additionalProperties": False,
                },
                handler=self.get_playback_state,
            ),
            ToolSpec(
                name="read_logs",
                description="Read recent logcat (-d) filtered by validated tag(s) and bounded line limit. Never clears logcat.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "tags": {"type": "array", "items": {"type": "string"}, "maxItems": 20},
                        "max_lines": {"type": "integer", "minimum": 1, "maximum": 2000, "default": 200},
                    },
                    "additionalProperties": False,
                },
                handler=self.read_logs,
            ),
            ToolSpec(
                name="stream_logs_window",
                description="Capture live logcat filtered by validated tag(s) for a bounded window (1-60s) to work around small vendor ring buffers, optionally saving to the safe log directory.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "tags": {"type": "array", "items": {"type": "string"}, "maxItems": 20},
                        "duration_s": {"type": "number", "minimum": 1.0, "maximum": 60.0, "default": 10.0},
                        "max_lines": {"type": "integer", "minimum": 1, "maximum": 5000, "default": 500},
                        "save_filename": {"type": "string"},
                    },
                    "additionalProperties": False,
                },
                handler=self.stream_logs_window,
            ),
            ToolSpec(
                name="get_memory_stats",
                description="Read system /proc/meminfo (MemAvailable, MemTotal) and optional app PSS/RSS via dumpsys meminfo.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "package": {"type": "string"},
                    },
                    "additionalProperties": False,
                },
                handler=self.get_memory_stats,
            ),
            ToolSpec(
                name="check_crashes",
                description="Scan recent logcat (-d) for FATAL EXCEPTION, ANR, and native crashes, optionally filtered to a target package.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "package": {"type": "string"},
                        "max_lines": {"type": "integer", "minimum": 50, "maximum": 5000, "default": 1000},
                    },
                    "additionalProperties": False,
                },
                handler=self.check_crashes,
            ),
            ToolSpec(
                name="list_devices",
                description="List connected ADB devices and their metadata (serial, state, model, product).",
                input_schema={"type": "object", "properties": {}, "additionalProperties": False},
                handler=self.list_devices,
            ),
            ToolSpec(
                name="get_device_info",
                description="Return target device model, manufacturer, Android version, SDK, ABI, RAM, WebView version, and display resolution.",
                input_schema={
                    "type": "object",
                    "properties": {"device": dev_prop},
                    "additionalProperties": False,
                },
                handler=self.get_device_info,
            ),
            ToolSpec(
                name="launch_app",
                description="Launch an Android TV app by validated package name and optional exported activity.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "package": {"type": "string"},
                        "activity": {"type": "string"},
                    },
                    "required": ["package"],
                    "additionalProperties": False,
                },
                handler=self.launch_app,
            ),
            ToolSpec(
                name="install_apk",
                description="Install an APK using 'adb install -r' ONLY (never uninstalls). Verifies .apk extension and ZIP header, and reports installed versionCode/versionName when package is provided.",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "apk_path": {"type": "string"},
                        "package": {"type": "string"},
                    },
                    "required": ["apk_path"],
                    "additionalProperties": False,
                },
                handler=self.install_apk,
            ),
            ToolSpec(
                name="force_stop_app",
                description="Run 'am force-stop' ONLY for packages explicitly listed in TV_TEST_ALLOWED_PACKAGES (never system packages).",
                input_schema={
                    "type": "object",
                    "properties": {
                        "device": dev_prop,
                        "package": {"type": "string"},
                    },
                    "required": ["package"],
                    "additionalProperties": False,
                },
                handler=self.force_stop_app,
            ),
        ]
