#!/usr/bin/env bash
# End-to-end check on a running emulator or phone: installs the app, serves over HTTP and then
# HTTPS, and talks MCP to it from this computer through adb forward (smoke.mjs).
#
#   ./gradlew :app:assembleMinified && scripts/e2e/run.sh
#
# The minified build is the release build with a test receiver, so this also catches what R8 breaks.
# For the debug build: APK=app/build/outputs/apk/debug/app-debug.apk scripts/e2e/run.sh
#
# Needs adb, node 18+, curl and openssl. ADB and APK override the defaults; HTTP_PORT and
# HTTPS_PORT are the computer's ends of the forwards to the phone's 8080 and 8443.
# On a phone, use one whose test app (io.droidmcp.app.debug) you don't rely on: its token changes.
# The server runs USB only, as with a cable, so the phone's Wi-Fi plays no part.
set -euo pipefail

ADB=${ADB:-adb}
APK=${APK:-app/build/outputs/apk/minified/app-minified.apk}
HTTP_PORT=${HTTP_PORT:-18080}
HTTPS_PORT=${HTTPS_PORT:-18443}
PKG=io.droidmcp.app.debug
HERE=$(cd "$(dirname "$0")" && pwd)
WORK=$(mktemp -d)
# Leaves the phone as it should be, whatever failed: the app asks before risky actions again, and
# may not change files.
cleanup() {
  "$ADB" shell am broadcast -n "$PKG/io.droidmcp.app.debug.E2eReceiver" --ez done true
  MSYS_NO_PATHCONV=1 "$ADB" shell rm -f "/sdcard/Download/droid-mcp-e2e.png" "/sdcard/Download/droid-mcp-e2e-other-app.txt"
  "$ADB" forward --remove "tcp:$HTTP_PORT"
  "$ADB" forward --remove "tcp:$HTTPS_PORT"
  rm -rf "$WORK"
}
# What happened on the phone, when a check fails: crashes, kills and the app's own lines.
report() {
  echo "== the phone's log"
  "$ADB" logcat -d -b main,system,crash,events | tr -d '\r' \
    | grep -iE "droidmcp|AndroidRuntime|am_(crash|anr|kill|proc_died)|lowmemorykiller|adbd|F DEBUG" | tail -n 150 | cut -c1-300
}
trap '[ $? = 0 ] || report >&2 || true; cleanup >/dev/null 2>&1 || true' EXIT
TOKEN=$(openssl rand -hex 24)
# adb.exe needs a Windows path when this runs in Git Bash.
native() { if command -v cygpath >/dev/null; then cygpath -m "$1"; else printf '%s' "$1"; fi; }

"$ADB" wait-for-device
"$ADB" install -r -g "$APK"
# A picture with text in it, for the ML Kit tools. Inside the shared folder every Android can read.
# Only the name goes in the variable: Git Bash would rewrite a path.
export E2E_PICTURE=droid-mcp-e2e.png
MSYS_NO_PATHCONV=1 "$ADB" push "$(native "$HERE/text.png")" "/sdcard/Download/$E2E_PICTURE" >/dev/null
# A document another app (adb) saved: Android 11+ shows it only with "All files" access.
export E2E_DOCUMENT=droid-mcp-e2e-other-app.txt
printf 'saved by another app' >"$WORK/document.txt"
MSYS_NO_PATHCONV=1 "$ADB" push "$(native "$WORK/document.txt")" "/sdcard/Download/$E2E_DOCUMENT" >/dev/null
"$ADB" shell appops set --uid "$PKG" MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 || true # not on Android 9
# Android starts the server's foreground service only while the app is in front.
"$ADB" shell am start -W -n "$PKG/io.droidmcp.app.MainActivity" >/dev/null

# Sets the token and scheme, allows file changes without asking, and restarts the server (test
# builds only; see E2eReceiver).
serve() {
  "$ADB" shell am broadcast -n "$PKG/io.droidmcp.app.debug.E2eReceiver" \
    --es token "$TOKEN" --ez tls "$1" --ez unattended true >/dev/null
}

# Shares a link to the app, as the Share button of a browser does; smoke.mjs fetches and deletes it.
export E2E_SHARED=https://example.com/droid-mcp-e2e
share() {
  "$ADB" shell am start -n "$PKG/io.droidmcp.app.ShareActivity" -a android.intent.action.SEND \
    -t text/plain --es android.intent.extra.TEXT "$E2E_SHARED" --es android.intent.extra.SUBJECT e2e >/dev/null
}

# Waits until the server answers on $1 without a token (401), i.e. it's up with that scheme.
await_server() {
  for _ in $(seq 1 60); do
    code=$(curl -sk -o /dev/null -w '%{http_code}' -X POST "$1" || true)
    [ "$code" = "401" ] && return 0
    sleep 1
  done
  echo "the server never answered on $1" >&2
  "$ADB" logcat -d -t 200 | grep -i droidmcp >&2 || true
  return 1
}

# On an emulator, smoke.mjs also sends it an SMS and waits for the subscription update.
if "$ADB" emu avd name >/dev/null 2>&1; then export E2E_ADB="$ADB"; fi

# Every check over HTTP or, with "true", HTTPS. The steps are joined with && because set -e doesn't
# work inside an "if".
attempt() {
  local url="http://localhost:$HTTP_PORT/mcp"
  [ "$1" = true ] && url="https://localhost:$HTTPS_PORT/mcp"
  "$ADB" forward "tcp:$HTTP_PORT" tcp:8080 >/dev/null \
    && "$ADB" forward "tcp:$HTTPS_PORT" tcp:8443 >/dev/null \
    && serve "$1" && await_server "$url" || return 1
  if [ "$1" = true ]; then
    # Trust the phone's own certificate, as the one-line setup does; this also checks it names localhost.
    openssl s_client -connect "localhost:$HTTPS_PORT" -servername localhost </dev/null 2>/dev/null \
      | openssl x509 >"$WORK/phone.pem" || return 1
    export NODE_EXTRA_CA_CERTS="$WORK/phone.pem"
  fi
  share && node "$HERE/smoke.mjs" "$url" "$TOKEN"
}

# On GitHub's machines adb sometimes loses the emulator for a second, which cuts every connection.
# Only then the checks start over: adb drops its forwards with the phone, while a crash of the app
# or a failed check leaves them in place and fails the run.
checks() {
  for _ in 1 2 3; do
    if attempt "$1"; then return 0; fi
    sleep 1
    if "$ADB" forward --list | grep -q "tcp:$HTTP_PORT "; then return 1; fi
    echo "adb lost the phone; starting these checks again" >&2
    "$ADB" wait-for-device
  done
  return 1
}

echo "== HTTP"
checks false

echo "== HTTPS"
checks true

echo "== end-to-end checks passed"
