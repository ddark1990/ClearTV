# android-tv-test-mcp

A secure, zero-dependency, focus-aware **Model Context Protocol (MCP)** stdio server for automated testing of Android TV, Google TV, and Fire TV apps over standard ADB.

## Why This Exists

Driving Android TV apps with raw `adb shell input keyevent` commands is brittle:
- Chained key presses can accidentally exit an app or click the wrong row.
- Budget TVs often have tiny (~15 s) logcat ring buffers.
- `adb shell` passes arguments to the device's `/system/bin/sh`, creating shell-injection risks if inputs aren't validated.

`android-tv-test-mcp` wraps ADB in **19 focus-aware, strictly validated MCP tools** over stdio with zero runtime dependencies (Python 3.10+ standard library only) and zero debug backdoors in the app under test.

## Security Model

- **Stdio-only transport:** No open network sockets or HTTP listeners.
- **No arbitrary shell tool:** Every ADB call uses a fixed command template with `subprocess.run(..., shell=False)`.
- **Host & device injection defense:** Package names, activity names, device serials, keycodes, logcat tags, and `input_text` strings are strictly allowlist-validated before reaching ADB.
- **Destructive commands impossible:** A defense-in-depth gate (`assert_safe_adb_args`) blocks `uninstall`, `pm disable`, `pm clear`, `settings put`, `logcat -c`, `reboot`, `rm`, `su`, etc.
  - `install_apk` runs `adb install -r` **only** (never uninstalls).
  - `force_stop_app` is disabled by default and only allows packages explicitly listed in `TV_TEST_ALLOWED_PACKAGES` (and never system packages).
- **Path sandboxing:** Screenshots and saved logs are confined inside `TV_TEST_OUTPUT_DIR`; `install_apk` rejects `..` traversal, verifies `.apk` + ZIP magic bytes, and can be confined to `TV_TEST_APK_DIR`.
- **Public-repo clean:** Zero hardcoded IPs, device serials, credentials, or user paths.

## Configuration

Configure via environment variables or CLI flags:

| Env Var | CLI Flag | Description |
|---|---|---|
| `TV_TEST_DEVICE` | `--device` | Default ADB target serial (e.g. `emulator-5554` or `192.0.2.10:5555`) |
| `TV_TEST_ALLOWED_PACKAGES` | `--allowed-packages` | Comma-separated packages permitted for `force_stop_app` (e.g. `com.example.tvapp`) |
| `TV_TEST_ADB_PATH` | `--adb-path` | Path to `adb` executable (default: `adb`) |
| `TV_TEST_OUTPUT_DIR` | `--output-dir` | Sandboxed base dir for screenshots and saved log windows |
| `TV_TEST_APK_DIR` | `--apk-dir` | Optional directory restricting `install_apk` file paths |

## Example MCP Client Configuration

```json
{
  "mcpServers": {
    "android-tv-test": {
      "command": "python3",
      "args": ["-m", "android_tv_test_mcp"],
      "env": {
        "PYTHONPATH": "/path/to/cleartv-test-mcp/src",
        "TV_TEST_DEVICE": "192.0.2.10:5555",
        "TV_TEST_ALLOWED_PACKAGES": "com.example.tvapp",
        "TV_TEST_ADB_PATH": "adb"
      }
    }
  }
}
```

## Running Tests

```bash
pytest -v
```

See [GAP_ANALYSIS.md](GAP_ANALYSIS.md) for the full failure-mode audit and complete 19-tool inventory.
