# Android TV / ClearTV Testing MCP — Full Gap Analysis

This document audits every failure mode an AI agent encounters when driving Android TV, Google TV, and Fire TV apps over raw ADB, and maps each gap to concrete MCP tools and guardrails.

---

## 1. Failure-Mode Audit & Tool Coverage Matrix

| # | Real-World Failure Mode | Why Raw ADB Fails | MCP Tool / Guardrail That Closes the Gap |
|---|---|---|---|
| 1 | **Blind multi-key drift & accidental app exit** (e.g., chaining `BACK` keys exits the sub-screen and clicks the wrong service tile) | `input keyevent` gives no feedback on focus or foreground activity; chained keys execute even after the screen changes | `press_key` sends **one** key at a time, enforces `expect_package` / `expect_activity` **before** pressing, and returns the updated focused element + `package_changed` flag. |
| 2 | **Clicking the wrong tile / row** (e.g., cursor starts on Continue Watching instead of Services row) | `DPAD_CENTER` clicks whatever happens to be focused | `click_focused` verifies that the currently focused element matches `expected_label` (and optional `expect_package` / `expected_resource_id`) **before** pressing `DPAD_CENTER`; aborts and reports actual focus on mismatch. |
| 3 | **Navigating complex D-pad grids reliably** | Agents guess key counts ("press RIGHT 3 times") which breaks when row lengths or initial focus change | `navigate_to` steers step-by-step using live bounding-box geometry, verifies foreground package and focus after **every** step, tries the alternate axis at row edges, and aborts on package drift, stuck focus, or oscillation. |
| 4 | **Leanback container focus ambiguity** | Android TV cards frequently focus a parent `FrameLayout` whose own `text` and `content-desc` are empty while child `TextView`s hold the title | `parse_ui_hierarchy` derives `label` from descendant text/content-desc whenever a focused/focusable container has no direct label. |
| 5 | **`uiautomator` transient idle failures during video playback or animations** | `uiautomator dump` intermittently errors with `could not get idle state` while frames are animating | `get_screen_state` retries once on idle errors and still returns foreground package/activity + `ui_dump_error` so the agent can fall back to `capture_screenshot` or `get_playback_state`. |
| 6 | **Timing flakes from blind sleeps** | Fixed `sleep 5` is either too slow or races slow TV hardware / network loads | `wait_for_element` (present or gone) and `wait_for_activity` poll cleanly with bounded timeouts (0.5–30s). |
| 7 | **Not knowing if video is actually playing vs frozen/buffering/silent** | A screenshot looks identical whether a video is playing, paused, or stuck buffering | `get_playback_state` combines `dumpsys media_session` (state code, active package, position, speed) and `dumpsys audio` (active audio players). |
| 8 | **Small vendor logcat ring buffers (~10–20s on budget TVs)** | By the time a playback test finishes, `logcat -d` has already evicted earlier logs | `stream_logs_window` captures live tag-filtered `logcat -T 1` for a bounded 1–60s window (optionally saving to disk) **without** ever calling `logcat -c`. |
| 9 | **Missing silent crashes / ANRs during automated runs** | Background crashes or ANRs may restart an activity before the agent notices | `check_crashes` scans recent logcat for `FATAL EXCEPTION`, `ANR in`, and native `Fatal signal` events for the target package. |
| 10 | **Low-RAM TV OOM / memory pressure** | 1.5–2 GB TV sticks/TVs kill WebViews or ExoPlayer silently under memory pressure | `get_memory_stats` reports system `MemTotal` / `MemAvailable` from `/proc/meminfo` and optional app PSS/RSS from `dumpsys meminfo`. |
| 11 | **Host AND device shell injection via ADB** | Even with `subprocess.run(..., shell=False)`, `adb shell` concatenates args and evaluates them in the device's `/system/bin/sh` | Zero arbitrary `adb shell` tool; every argument is strictly regex/allowlist validated (`validators.py`), and `input_text` rejects all shell metacharacters. |
| 12 | **Destructive ADB accidents** | A stray `adb uninstall` wipes user logins; `pm disable` or `settings put` can break TV launchers; `logcat -c` destroys diagnostic evidence | Defense-in-depth `assert_safe_adb_args` blocks `uninstall`, `pm disable`, `pm clear`, `settings put`, `logcat -c`, `reboot`, `rm`, `su`. `install_apk` only ever runs `install -r`. `force_stop_app` requires explicit `TV_TEST_ALLOWED_PACKAGES` and blocks system packages. |
| 13 | **Path traversal in file I/O** | Crafted screenshot/log filenames or APK paths like `../../etc/...` | `validate_safe_output_path` confines screenshots and logs inside `TV_TEST_OUTPUT_DIR`; `validate_apk_path` rejects `..`, enforces `.apk` + ZIP magic header, and optionally confines to `TV_TEST_APK_DIR`. |
| 14 | **Accidental leakage of LAN IPs / personal paths in public repos** | Hardcoded device IPs or local user paths committed to git | All config comes from `TV_TEST_*` environment variables or CLI flags; zero hardcoded IPs, serials, names, or machine paths. |

---

## 2. Complete Tool Inventory (19 Tools)

### UI & Focus Inspection (3)
1. `get_screen_state` — Foreground package/activity, screen awake state, focused element (with derived Leanback label), and compact focusable element list.
2. `find_elements` — Search live UI tree by `text`, `content_desc`, or `resource_id`.
3. `capture_screenshot` — Capture PNG via `exec-out screencap -p` to the sandboxed screenshot directory; returns path, size, pixel dimensions, and SHA-256.

### Focus-Aware Safe Navigation (4)
4. `press_key` — Single allowlisted remote key with optional `expect_package` / `expect_activity` pre-check and post-press focus report.
5. `click_focused` — Sends `DPAD_CENTER` **only** if current focus matches `expected_label` (and optional `expect_package` / `expected_resource_id`); otherwise aborts with actual focus.
6. `navigate_to` — Bounding-box-guided step-by-step D-pad navigation with per-step package and focus verification, edge-axis fallback, and stuck/oscillation abort.
7. `input_text` — Strict allowlist-validated text entry into a focused editable field (no shell metacharacters).

### Synchronization (2)
8. `wait_for_element` — Poll UI hierarchy until an element appears or disappears (`state="present"|"gone"`).
9. `wait_for_activity` — Poll foreground activity until target package/activity is resumed.

### Playback, Health & Diagnostics (5)
10. `get_playback_state` — Combines `dumpsys media_session` + `dumpsys audio`.
11. `read_logs` — Bounded `logcat -d` with validated tag filters (never `-c`).
12. `stream_logs_window` — Bounded live `logcat -T 1` capture (1–60s) with optional file save.
13. `get_memory_stats` — System `/proc/meminfo` + optional app `dumpsys meminfo`.
14. `check_crashes` — Scans recent logcat for `FATAL EXCEPTION`, `ANR in`, and native crashes.

### Device & App Lifecycle (5)
15. `list_devices` — Structured `adb devices -l`.
16. `get_device_info` — Model, manufacturer, Android version, SDK, ABI, RAM, WebView package/version, display resolution.
17. `launch_app` — Launch by validated package (+ optional exported activity) via `am start` or Leanback/standard launcher fallback.
18. `install_apk` — Strictly `adb install -r` only, with `.apk` + ZIP header verification and post-install version reporting.
19. `force_stop_app` — `am force-stop` strictly gated by `TV_TEST_ALLOWED_PACKAGES` and protected system-package exclusions.

---

## 3. Known Limitations & Future Extensions (Out of Scope for v0.1)

- **Canvas / WebView internal DOM elements:** Android `uiautomator` exposes native views and Android Accessibility nodes for WebViews, but opaque WebGL/canvas or DRM-protected `SurfaceView` video frames do not expose internal DOM trees. Agents should combine `get_screen_state` with `get_playback_state`, `read_logs`, and `capture_screenshot` when testing WebView/video players.
- **DRM-protected screenshots:** Android's `FLAG_SECURE` or Widevine L1 video layers render black in `screencap` by OS design; use `get_playback_state` and `stream_logs_window` to verify playback on DRM streams.
- **Multi-step scroll discovery:** `navigate_to` navigates to elements currently visible in the UI hierarchy. Scrolling off-screen lists can be composed by alternating `press_key(DOWN/RIGHT)` with `find_elements` or `wait_for_element`.
