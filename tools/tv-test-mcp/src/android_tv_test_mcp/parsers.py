"""Pure parsers for Android TV UI dumps, dumpsys outputs, logcat, and PNG headers."""

from __future__ import annotations

import re
import struct
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from typing import Any


_BOUNDS_RE = re.compile(r"^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$")


@dataclass(frozen=True)
class Bounds:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def width(self) -> int:
        return max(0, self.right - self.left)

    @property
    def height(self) -> int:
        return max(0, self.bottom - self.top)

    @property
    def center_x(self) -> int:
        return (self.left + self.right) // 2

    @property
    def center_y(self) -> int:
        return (self.top + self.bottom) // 2

    @property
    def is_visible(self) -> bool:
        return self.width > 0 and self.height > 0

    def to_dict(self) -> dict[str, int]:
        return {
            "left": self.left,
            "top": self.top,
            "right": self.right,
            "bottom": self.bottom,
            "center_x": self.center_x,
            "center_y": self.center_y,
        }


def parse_bounds(raw: str) -> Bounds | None:
    if not raw:
        return None
    m = _BOUNDS_RE.match(raw.strip())
    if not m:
        return None
    return Bounds(
        left=int(m.group(1)),
        top=int(m.group(2)),
        right=int(m.group(3)),
        bottom=int(m.group(4)),
    )


@dataclass(frozen=True)
class UiElement:
    text: str
    content_desc: str
    resource_id: str
    class_name: str
    package: str
    bounds: Bounds | None
    focused: bool
    focusable: bool
    clickable: bool
    enabled: bool
    selected: bool
    derived_label: str = ""

    @property
    def label(self) -> str:
        """Best human-readable label (prefers text, then content_desc, then child text)."""
        return self.text or self.content_desc or self.derived_label

    def matches(
        self,
        *,
        text: str | None = None,
        content_desc: str | None = None,
        resource_id: str | None = None,
        label: str | None = None,
    ) -> bool:
        if text is not None:
            needle = text.lower()
            if needle not in self.text.lower() and needle not in self.derived_label.lower():
                return False
        if content_desc is not None:
            if content_desc.lower() not in self.content_desc.lower():
                return False
        if resource_id is not None:
            if resource_id.lower() not in self.resource_id.lower():
                return False
        if label is not None:
            needle = label.lower()
            haystacks = (self.text.lower(), self.content_desc.lower(), self.derived_label.lower())
            if not any(needle in h for h in haystacks):
                return False
        return True

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "label": self.label,
            "text": self.text,
            "content_desc": self.content_desc,
            "resource_id": self.resource_id,
            "class": self.class_name,
            "package": self.package,
            "focused": self.focused,
            "focusable": self.focusable,
            "clickable": self.clickable,
            "enabled": self.enabled,
            "selected": self.selected,
            "bounds": self.bounds.to_dict() if self.bounds else None,
        }
        if self.derived_label and not self.text and not self.content_desc:
            out["derived_label"] = self.derived_label
        return out


@dataclass(frozen=True)
class UiTree:
    elements: list[UiElement]
    focused: UiElement | None
    focusable: list[UiElement]
    parse_error: str | None = None


def _collect_descendant_labels(node: ET.Element, limit: int = 3) -> str:
    """Gather child text/content-desc for Leanback card containers whose focus is on a wrapper ViewGroup."""
    parts: list[str] = []
    for child in node.iter():
        if child is node:
            continue
        t = (child.attrib.get("text") or "").strip()
        cd = (child.attrib.get("content-desc") or "").strip()
        val = t or cd
        if val and val not in parts:
            parts.append(val)
            if len(parts) >= limit:
                break
    return " · ".join(parts)



def _with_derived_label(elem: UiElement, label: str) -> UiElement:
    return UiElement(
        text=elem.text,
        content_desc=elem.content_desc,
        resource_id=elem.resource_id,
        class_name=elem.class_name,
        package=elem.package,
        bounds=elem.bounds,
        focused=elem.focused,
        focusable=elem.focusable,
        clickable=elem.clickable,
        enabled=elem.enabled,
        selected=elem.selected,
        derived_label=label,
    )


def _canvas_shelf_header_label(node: ET.Element | None, parent_of: dict[int, ET.Element]) -> str:
    """Recover the focused card title for a canvas-drawn shelf.

    Some TV apps (ClearTV's ShelfView) draw rows on a single focusable View and put
    no text or content-desc on it, and no child nodes. The focused item's title is
    the detail header directly above that shelf: a vertical LinearLayout whose
    children are a breadcrumb TextView, then the title TextView, then metadata,
    and later a FrameLayout wrapping the shelf View.

    Only applied when that exact structure is present, so other unlabeled views
    are left unlabeled.
    """
    if node is None:
        return ""
    if (node.attrib.get("class") or "") != "android.view.View":
        return ""
    if list(node):
        return ""
    bounds = parse_bounds(node.attrib.get("bounds", ""))
    if bounds is None or bounds.width < 400 or bounds.height < 200:
        return ""

    frame = parent_of.get(id(node))
    if frame is None or (frame.attrib.get("class") or "") != "android.widget.FrameLayout":
        return ""
    column = parent_of.get(id(frame))
    if column is None or (column.attrib.get("class") or "") != "android.widget.LinearLayout":
        return ""

    children = [c for c in list(column) if c.tag == "node"]
    try:
        frame_index = children.index(frame)
    except ValueError:
        return ""
    if frame_index < 2:
        return ""

    preceding_text: list[str] = []
    for sib in children[:frame_index]:
        if (sib.attrib.get("class") or "") != "android.widget.TextView":
            continue
        if sib.attrib.get("focusable") == "true":
            continue
        text = (sib.attrib.get("text") or "").strip()
        if text:
            preceding_text.append(text)
    # children order is crumb, title, meta, description. Need the title, which is
    # the second non-empty header TextView when a breadcrumb precedes it.
    if len(preceding_text) >= 2:
        return preceding_text[1]
    return ""


def parse_ui_hierarchy(raw_xml: str) -> UiTree:
    """Parse 'uiautomator dump' XML safely into a structured UiTree."""
    if not raw_xml or not raw_xml.strip():
        return UiTree(elements=[], focused=None, focusable=[], parse_error="Empty UI hierarchy dump.")

    # Reject DTD / entity declarations as defense-in-depth against XML entity expansion.
    upper_head = raw_xml[:1024].upper()
    if "<!DOCTYPE" in upper_head or "<!ENTITY" in upper_head:
        return UiTree(
            elements=[],
            focused=None,
            focusable=[],
            parse_error="Rejected UI XML containing DTD/ENTITY declaration.",
        )

    start = raw_xml.find("<hierarchy")
    end = raw_xml.rfind("</hierarchy>")
    if start == -1 or end == -1:
        return UiTree(
            elements=[],
            focused=None,
            focusable=[],
            parse_error="UI dump did not contain a valid <hierarchy> root element.",
        )

    xml_slice = raw_xml[start : end + len("</hierarchy>")]
    try:
        root = ET.fromstring(xml_slice)
    except ET.ParseError as exc:
        return UiTree(
            elements=[],
            focused=None,
            focusable=[],
            parse_error=f"Malformed UI hierarchy XML: {exc}",
        )

    elements: list[UiElement] = []
    focused_candidates: list[UiElement] = []
    focusable: list[UiElement] = []
    parent_of: dict[int, ET.Element] = {}
    node_of_elem: dict[int, ET.Element] = {}
    for parent in root.iter():
        for child in list(parent):
            parent_of[id(child)] = parent

    for node in root.iter("node"):
        attrib = node.attrib
        text = (attrib.get("text") or "").strip()
        content_desc = (attrib.get("content-desc") or "").strip()
        resource_id = (attrib.get("resource-id") or "").strip()
        class_name = (attrib.get("class") or "").strip()
        package = (attrib.get("package") or "").strip()
        bounds = parse_bounds(attrib.get("bounds", ""))
        focused = attrib.get("focused") == "true"
        is_focusable = attrib.get("focusable") == "true"
        clickable = attrib.get("clickable") == "true"
        enabled = attrib.get("enabled", "true") == "true"
        selected = attrib.get("selected") == "true"

        derived_label = ""
        if not text and not content_desc and (focused or is_focusable):
            derived_label = _collect_descendant_labels(node)

        elem = UiElement(
            text=text,
            content_desc=content_desc,
            resource_id=resource_id,
            class_name=class_name,
            package=package,
            bounds=bounds,
            focused=focused,
            focusable=is_focusable,
            clickable=clickable,
            enabled=enabled,
            selected=selected,
            derived_label=derived_label,
        )
        elements.append(elem)
        node_of_elem[id(elem)] = node
        if focused:
            focused_candidates.append(elem)
        if is_focusable and bounds is not None and bounds.is_visible:
            focusable.append(elem)

    # Prefer the deepest (last in pre-order traversal) focused element that has visible bounds.
    focused_elem: UiElement | None = None
    for cand in reversed(focused_candidates):
        if cand.bounds is not None and cand.bounds.is_visible:
            focused_elem = cand
            break
    if focused_elem is None and focused_candidates:
        focused_elem = focused_candidates[-1]

    if focused_elem is not None and not focused_elem.label:
        header = _canvas_shelf_header_label(node_of_elem.get(id(focused_elem)), parent_of)
        if header:
            original = focused_elem
            focused_elem = _with_derived_label(original, header)
            elements = [focused_elem if e is original else e for e in elements]
            focusable = [focused_elem if e is original else e for e in focusable]

    return UiTree(elements=elements, focused=focused_elem, focusable=focusable, parse_error=None)


_RESUMED_RE = re.compile(
    r"(?:topResumedActivity|mResumedActivity|ResumedActivity)[^\n]*?\s([A-Za-z][A-Za-z0-9_.]*)/([A-Za-z0-9_.$]+)"
)
_CURRENT_FOCUS_RE = re.compile(
    r"(?:mCurrentFocus|mFocusedApp)=[^\n]*?\s([A-Za-z][A-Za-z0-9_.]*)/([A-Za-z0-9_.$]+)"
)


def parse_foreground_activity(dumpsys_output: str) -> dict[str, str | None]:
    """Extract foreground package and activity from dumpsys activity/window output."""
    if not dumpsys_output:
        return {"package": None, "activity": None, "component": None}

    for pattern in (_RESUMED_RE, _CURRENT_FOCUS_RE):
        m = pattern.search(dumpsys_output)
        if m:
            pkg, act = m.group(1), m.group(2)
            full_act = f"{pkg}{act}" if act.startswith(".") else act
            return {
                "package": pkg,
                "activity": full_act,
                "component": f"{pkg}/{act}",
            }

    return {"package": None, "activity": None, "component": None}


def parse_screen_awake(dumpsys_power: str) -> bool | None:
    if not dumpsys_power:
        return None
    m = re.search(r"mWakefulness=(\w+)", dumpsys_power)
    if m:
        return m.group(1).lower() == "awake"
    m = re.search(r"Display Power:\s*state=(\w+)", dumpsys_power)
    if m:
        return m.group(1).upper() == "ON"
    m = re.search(r"mInteractive=(true|false)", dumpsys_power, re.IGNORECASE)
    if m:
        return m.group(1).lower() == "true"
    return None


_PLAYBACK_STATE_NAMES: dict[int, str] = {
    0: "none",
    1: "stopped",
    2: "paused",
    3: "playing",
    4: "fast_forwarding",
    5: "rewinding",
    6: "buffering",
    7: "error",
    8: "connecting",
    9: "skipping_to_previous",
    10: "skipping_to_next",
    11: "skipping_to_queue_item",
}


def parse_playback_state(media_session_out: str, audio_out: str) -> dict[str, Any]:
    """Parse dumpsys media_session + dumpsys audio into a structured playback summary."""
    sessions: list[dict[str, Any]] = []
    current: dict[str, Any] | None = None

    for raw_line in (media_session_out or "").splitlines():
        line = raw_line.strip()
        pkg_match = re.match(r"^([A-Za-z][A-Za-z0-9_.]*)/[^\s]+\s+\(userId=", line)
        if pkg_match:
            if current is not None:
                sessions.append(current)
            current = {
                "package": pkg_match.group(1),
                "active": False,
                "state": "none",
                "position_ms": None,
                "speed": None,
            }
            continue
        if current is None:
            continue

        if "package=" in line and not current.get("package"):
            pm = re.search(r"package=([A-Za-z][A-Za-z0-9_.]*)", line)
            if pm:
                current["package"] = pm.group(1)

        if "active=true" in line:
            current["active"] = True

        if "PlaybackState" in line:
            sm = re.search(r"state=(?:[A-Z_]+\()?(\d+)\)?", line)
            if sm:
                code = int(sm.group(1))
                current["state"] = _PLAYBACK_STATE_NAMES.get(code, f"unknown({code})")
            else:
                sm_name = re.search(r"state=([A-Z_]+)", line)
                if sm_name:
                    current["state"] = sm_name.group(1).lower()
            pos_m = re.search(r"position=(-?\d+)", line)
            if pos_m:
                current["position_ms"] = int(pos_m.group(1))
            spd_m = re.search(r"speed=([0-9.]+)", line)
            if spd_m:
                current["speed"] = float(spd_m.group(1))

    if current is not None:
        sessions.append(current)

    chosen: dict[str, Any] | None = None
    for pred in (
        lambda s: s["active"] and s["state"] in ("playing", "buffering"),
        lambda s: s["active"],
        lambda s: s["state"] != "none",
    ):
        for s in sessions:
            if pred(s):
                chosen = s
                break
        if chosen is not None:
            break

    active_audio_players = 0
    for line in (audio_out or "").splitlines():
        if "AudioPlaybackConfiguration" in line and "state:started" in line:
            active_audio_players += 1
        elif "isActive:true" in line:
            active_audio_players += 1

    audio_active = active_audio_players > 0 or bool(
        re.search(r"Music:\s*Muted:\s*false", audio_out or "", re.IGNORECASE)
        and re.search(r"state:started", audio_out or "")
    )

    return {
        "state": chosen["state"] if chosen else "none",
        "active_session_package": chosen["package"] if chosen else None,
        "position_ms": chosen["position_ms"] if chosen else None,
        "speed": chosen["speed"] if chosen else None,
        "audio_active": audio_active,
        "active_audio_players": active_audio_players,
        "sessions_count": len(sessions),
        "sessions": sessions[:10],
    }


def parse_proc_meminfo(proc_meminfo: str) -> dict[str, int | float | None]:
    """Parse /proc/meminfo into KB and MB values."""
    values_kb: dict[str, int] = {}
    for line in (proc_meminfo or "").splitlines():
        m = re.match(r"^(\w+):\s+(\d+)\s+kB", line.strip())
        if m:
            values_kb[m.group(1)] = int(m.group(2))

    def _mb(key: str) -> float | None:
        return round(values_kb[key] / 1024.0, 1) if key in values_kb else None

    return {
        "mem_total_kb": values_kb.get("MemTotal"),
        "mem_available_kb": values_kb.get("MemAvailable"),
        "mem_free_kb": values_kb.get("MemFree"),
        "swap_total_kb": values_kb.get("SwapTotal"),
        "swap_free_kb": values_kb.get("SwapFree"),
        "mem_total_mb": _mb("MemTotal"),
        "mem_available_mb": _mb("MemAvailable"),
        "mem_free_mb": _mb("MemFree"),
    }


def parse_app_meminfo(dumpsys_meminfo: str) -> dict[str, int | float | None]:
    """Parse 'dumpsys meminfo <package>' TOTAL PSS and TOTAL RSS."""
    total_pss_kb: int | None = None
    total_rss_kb: int | None = None

    m_summary = re.search(r"TOTAL PSS:\s+(\d+)\s+TOTAL RSS:\s+(\d+)", dumpsys_meminfo or "")
    if m_summary:
        total_pss_kb = int(m_summary.group(1))
        total_rss_kb = int(m_summary.group(2))
    else:
        for line in (dumpsys_meminfo or "").splitlines():
            m_row = re.match(r"^\s*TOTAL\s+(\d+)\s+\d+\s+\d+\s+\d+\s+\d+\s+\d+\s+\d+\s+(\d+)", line)
            if m_row:
                total_pss_kb = int(m_row.group(1))
                total_rss_kb = int(m_row.group(2))
                break
            m_simple = re.match(r"^\s*TOTAL\s+(\d+)\b", line)
            if m_simple and total_pss_kb is None:
                total_pss_kb = int(m_simple.group(1))

    return {
        "total_pss_kb": total_pss_kb,
        "total_rss_kb": total_rss_kb,
        "total_pss_mb": round(total_pss_kb / 1024.0, 1) if total_pss_kb is not None else None,
        "total_rss_mb": round(total_rss_kb / 1024.0, 1) if total_rss_kb is not None else None,
    }


_CRASH_MARKERS = (
    ("fatal_exception", re.compile(r"FATAL EXCEPTION:")),
    ("anr", re.compile(r"ANR in\s+")),
    ("native_crash", re.compile(r"Fatal signal\s+\d+\s+\(SIG")),
)


def parse_crashes(logcat_text: str, *, package: str | None = None, max_events: int = 20) -> list[dict[str, Any]]:
    """Scan logcat text for FATAL EXCEPTION, ANR, and native crash events."""
    lines = (logcat_text or "").splitlines()
    events: list[dict[str, Any]] = []
    idx = 0

    while idx < len(lines) and len(events) < max_events:
        line = lines[idx]
        matched_kind: str | None = None
        for kind, rx in _CRASH_MARKERS:
            if rx.search(line):
                matched_kind = kind
                break

        if matched_kind is None:
            idx += 1
            continue

        snippet = lines[idx : min(len(lines), idx + 12)]
        joined = "\n".join(snippet)
        if package and package not in joined:
            idx += 1
            continue

        events.append({
            "kind": matched_kind,
            "summary": line.strip(),
            "excerpt": snippet,
        })
        idx += 1

    return events


def parse_devices_list(adb_devices_out: str) -> list[dict[str, str | None]]:
    """Parse 'adb devices -l' output."""
    devices: list[dict[str, str | None]] = []
    for raw_line in (adb_devices_out or "").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("List of devices") or line.startswith("*"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        meta: dict[str, str] = {}
        for tok in parts[2:]:
            if ":" in tok:
                k, v = tok.split(":", 1)
                meta[k] = v
        devices.append({
            "serial": serial,
            "state": state,
            "model": meta.get("model"),
            "product": meta.get("product"),
            "device": meta.get("device"),
            "transport_id": meta.get("transport_id"),
        })
    return devices


def parse_package_version(dumpsys_package_out: str) -> dict[str, str | int | None]:
    vc_match = re.search(r"versionCode=(\d+)", dumpsys_package_out or "")
    vn_match = re.search(r"versionName=([^\s]+)", dumpsys_package_out or "")
    return {
        "version_code": int(vc_match.group(1)) if vc_match else None,
        "version_name": vn_match.group(1) if vn_match else None,
    }


def parse_webview_info(dumpsys_webview: str) -> dict[str, str | None]:
    m = re.search(r"Current WebView package\s*\(name,\s*version\):\s*\(([^,]+),\s*([^)]+)\)", dumpsys_webview or "")
    if m:
        return {"package": m.group(1).strip(), "version": m.group(2).strip()}
    return {"package": None, "version": None}


def parse_png_dimensions(png_bytes: bytes) -> tuple[int, int]:
    """Read (width, height) from a PNG IHDR chunk without requiring Pillow."""
    if len(png_bytes) < 24 or png_bytes[:8] != b"\x89PNG\r\n\x1a\n" or png_bytes[12:16] != b"IHDR":
        raise ValueError("Captured bytes are not a valid PNG image.")
    width, height = struct.unpack(">II", png_bytes[16:24])
    return int(width), int(height)
