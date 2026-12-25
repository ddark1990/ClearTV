#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
javac -d "$out" --release 8 -Xlint:-options \
  "$root/app/src/main/java/com/goomero/cleartv/tv/TwitchHls.java" \
  "$root/app/src/main/java/com/goomero/cleartv/tv/TwitchData.java" \
  "$root/app/src/main/java/com/goomero/cleartv/tv/TwitchIrc.java" \
  "$root/app/src/main/java/com/goomero/cleartv/tv/TwitchEmotes.java" \
  "$root/tools/twitchtest/TwitchHlsTest.java" \
  "$root/tools/twitchtest/TwitchLoggedInTest.java"
java -Xmx128m -cp "$out" com.goomero.cleartv.tv.TwitchHlsTest
java -Xmx128m -cp "$out" com.goomero.cleartv.tv.TwitchLoggedInTest
