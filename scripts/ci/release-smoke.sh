#!/usr/bin/env bash
# Release smoke test for Aria on an emulator. Usage: release-smoke.sh <apk> <outdir>
set -uo pipefail
APK="$1"; OUT="$2"; PKG=com.aria.assistant
mkdir -p "$OUT"
log() { echo "[$(date -u +%H:%M:%S)] $*" | tee -a "$OUT/steps.log"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true; }
dump() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml 2>/dev/null; }
alive() { [ -n "$(adb shell pidof $PKG 2>/dev/null | tr -d '\r')" ]; }
crashed() {
  adb logcat -d -b crash > "$OUT/logcat-crash.txt" 2>/dev/null || true
  adb logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
  grep -qE "Process: $PKG|>>> $PKG <<<" "$OUT/logcat-crash.txt" && return 0
  grep -qE "ANR in $PKG|FATAL EXCEPTION.*|Fatal signal" "$OUT/logcat.txt" && grep -qE "$PKG" <(grep -A3 -E "ANR in $PKG|FATAL EXCEPTION|Fatal signal" "$OUT/logcat.txt") && return 0
  return 1
}
# tap the centre of the first node whose text or content-desc matches
tap_text() {
  dump > /tmp/aria-ui.xml
  local b; b=$(python3 - "$1" /tmp/aria-ui.xml <<'PY'
import re,sys
want=sys.argv[1]; xml=open(sys.argv[2],encoding='utf-8',errors='replace').read()
for m in re.finditer(r'<node [^>]*>', xml):
    n=m.group(0)
    t=re.search(r' text="([^"]*)"', n); d=re.search(r' content-desc="([^"]*)"', n)
    txt=(t.group(1) if t else '')+'|'+(d.group(1) if d else '')
    if want.lower() in txt.lower():
        b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        if b:
            x1,y1,x2,y2=map(int,b.groups()); print((x1+x2)//2,(y1+y2)//2); break
PY
)
  [ -n "$b" ] || return 1
  adb shell input tap $b; log "tapped '$1' at $b"; return 0
}
has_text() { dump | grep -qiF "$1"; }
fail() {
  log "FAIL: $*"; shot fail; crashed
  echo "===== crash buffer ====="; cat "$OUT/logcat-crash.txt" 2>/dev/null | tail -150
  echo "===== app log lines ====="
  grep -E "$PKG|AndroidRuntime|DEBUG  |libc  |ActivityManager|ActivityTaskManager|Aria|litert|onnx" "$OUT/logcat.txt" 2>/dev/null | tail -200
  echo "===== current UI ====="; dump | grep -oE 'text="[^"]+"' | head -40
  exit 1
}
check() { alive || fail "app process gone ($1)"; if crashed; then fail "crash/ANR in logcat ($1)"; fi; }

adb logcat -c; adb logcat -b crash -c 2>/dev/null || true
log "installing $(basename "$APK")"
adb install -r -g "$APK" | tee -a "$OUT/steps.log" || fail "install"
adb shell pm grant $PKG android.permission.RECORD_AUDIO 2>/dev/null || true
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true

log "launch 1 (cold start)"
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 15; shot 01-launch; check "cold start"

# Relaunch twice (reviewers open/close the app)
for i in 1 2; do
  adb shell am force-stop $PKG; sleep 2
  adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 10; check "relaunch $i"
done
shot 02-relaunch
# Background and foreground
adb shell input keyevent KEYCODE_HOME; sleep 5
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 8; check "resume"

if [ "${RUN_INFERENCE:-true}" != "true" ]; then log "PASS (launch only)"; exit 0; fi

tap_text "Get Started" || log "no Get Started (maybe onboarding done)"
sleep 5; shot 03-download-start
# Wait for the model download + engine load (up to 40 min)
deadline=$(( $(date +%s) + 2400 )); bg_done=0
while [ "$(date +%s)" -lt "$deadline" ]; do
  sleep 20; check "model download/load"
  xml=$(dump)
  if echo "$xml" | grep -qF 'text="Continue"'; then log "model ready"; break; fi
  if echo "$xml" | grep -qF 'text="Microphone Access"'; then log "model ready (auto-advanced to step 3)"; break; fi
  if echo "$xml" | grep -qF 'Try anyway'; then tap_text "Try anyway"; fi
  if echo "$xml" | grep -qF 'No LiteRT backend could load the model'; then
    # The CI emulator has no real GPU and this model needs the GPU backend.
    # The app reports it on screen and keeps running, which is what we check.
    shot no-gpu-backend; sleep 10; check "after engine load failure"
    log "PASS (launch, relaunch, resume and download; inference skipped: emulator has no GPU)"; exit 0
  fi
  if echo "$xml" | grep -qE 'Download failed|Retry Download'; then shot download-failed; log "$(echo "$xml" | grep -oE 'text="[^"]*(failed|Failed)[^"]*"' | head -2)"; fail "model download failed"; fi
  if echo "$xml" | grep -qF 'Initializing engine' && [ $bg_done -eq 0 ]; then
    # Leave the app while the engine loads (the old service-start crash path)
    log "engine loading: sending app to background for 30s"
    adb shell input keyevent KEYCODE_HOME; sleep 30; check "background during engine load"
    adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 5; bg_done=1
  fi
done
shot 04-model-ready
# Ready shows either as the step-2 "Continue" button or, because the app
# auto-advances the moment the engine is ready, the step-3 mic screen.
if has_text 'text="Continue"'; then
  tap_text "Continue"; sleep 3
elif has_text 'text="Microphone Access"'; then
  log "already on step 3 (auto-advanced)"
else
  fail "model never became ready"
fi
tap_text "Allow Microphone Access" && sleep 3
tap_text "Skip" && sleep 3
tap_text "Skip" && sleep 3
tap_text "Start Using Aria" || log "no Done button"
sleep 10; shot 05-main; check "main screen"

# Send a typed message (this is what aborted natively in the old builds)
field=$(dump | python3 -c "
import re,sys
x=sys.stdin.read()
for m in re.finditer(r'<node [^>]*class=\"android.widget.EditText\"[^>]*>', x):
    b=re.search(r'bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"', m.group(0))
    if b:
        a=list(map(int,b.groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
")
[ -n "$field" ] || { dump > "$OUT/main-ui.xml"; fail "no text field on main screen"; }
adb shell input tap $field; sleep 1
adb shell input text "What%sis%s2%splus%s2"; sleep 1
adb shell input keyevent KEYCODE_ENTER; sleep 2
tap_text "Send" || true
log "message sent; waiting for reply"
for i in $(seq 1 30); do sleep 10; check "inference"; done
shot 06-reply
dump > "$OUT/reply-ui.xml"
grep -oE 'text="[^"]{2,}"' "$OUT/reply-ui.xml" | head -40 | tee -a "$OUT/steps.log"
check "after reply"
log "PASS"
