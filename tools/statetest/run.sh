#!/usr/bin/env bash
# JVM checks for the explicit state models (no Android).
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
javac -d "$out" --release 8 -Xlint:-options "$root"/app/src/main/java/com/goomero/cleartv/state/*.java "$root"/tools/statetest/*.java
java -Xmx128m -cp "$out" com.goomero.cleartv.state.StateTest
