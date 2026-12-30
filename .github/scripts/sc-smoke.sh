#!/bin/bash
# SC smoke test in the CI emulator.
#  1. Release APK (only when it carries our signature, i.e. main / v* tags): installs, opens, still alive after 40 s.
#  2. Debug APK: first-run gates pre-accepted (legal agreement, storage), then sc-ui-check.mjs walks our screens
#     through the WebView DevTools protocol and takes a screenshot of each one. Evidence goes to evidence/.
set -u
BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
mkdir -p evidence
FALLO=0
# Same screen as the phone players reported problems on (Samsung S25 Ultra at its default FHD+): the game menus pick
# their scale from the window size, so a small emulator screen would hide what players see
adb shell wm size 2340x1080
adb shell wm density 450

alive_check() { # $1 = package, $2 = tag
  # Same as the debug launch below: right after boot Google Play services restarts and Android kills any app using its
  # font provider («depends on provider … FontsProvider in dying proc»). That is the emulator, not the app (it failed
  # the 0.1.20 and 0.1.22 runs): let it settle, and launch again once if that is what killed it.
  sleep 60
  local intento
  for intento in 1 2; do
  adb logcat -c
  adb shell monkey -p "$1" -c android.intent.category.LAUNCHER 1 >/dev/null
  sleep 40
  [ -n "$(adb shell pidof "$1" | tr -d '\r')" ] && break
  adb logcat -d | grep -q "Killing.*$1.*FontsProvider in dying proc" || break
  echo "$2 launch $intento: killed by the Play services restart, launching again" | tee -a evidence/apk.txt
  done
  adb shell screencap -p /sdcard/s.png && adb pull /sdcard/s.png "evidence/$2-arranque.png" >/dev/null
  adb logcat -d > "evidence/$2-logcat.txt"
  local pid; pid=$(adb shell pidof "$1" | tr -d '\r')
  echo "$2 pid=$pid" | tee -a evidence/apk.txt
  if grep -A3 "FATAL EXCEPTION" "evidence/$2-logcat.txt" | grep -q "$1"; then
    echo "::error::$2: the app crashed"; grep -A20 "FATAL EXCEPTION" "evidence/$2-logcat.txt" | head -40; FALLO=1
  fi
  [ -n "$pid" ] || { echo "::error::$2: the app is not running after 40 s"; FALLO=1; }
}

# ---- 1. Signed release ----
for f in apk/release/*.apk; do
  [ -f "$f" ] || continue
  if "$BT/apksigner" verify --print-certs "$f" 2>/dev/null | grep -qi "SHA-256 digest: $SC_CERT_SHA256"; then
    PKG=$("$BT/aapt2" dump packagename "$f")
    echo "release APK=$f PKG=$PKG" | tee -a evidence/apk.txt
    adb install -r -g "$f" || { echo "::error::release install failed"; exit 1; }
    alive_check "$PKG" release
    adb uninstall "$PKG" >/dev/null
  fi
done

# ---- 2. Debug APK: our screens ----
APK=$(ls apk/debug/*.apk | head -1)
PKG=$("$BT/aapt2" dump packagename "$APK")
echo "debug APK=$APK PKG=$PKG" | tee -a evidence/apk.txt
adb install -r -g "$APK" || { echo "::error::debug install failed"; exit 1; }
adb shell appops set "$PKG" MANAGE_EXTERNAL_STORAGE allow
# Reference only. Select the exact same custom wallpaper before the first eager decode.
adb shell run-as "$PKG" mkdir -p files/background || exit 1
unzip -p "$APK" assets/sc_ui/img/puerto.webp | adb shell -T run-as "$PKG" tee files/background/lt.png files/background/dk.png >/dev/null || exit 1
WALL_SHA=$(unzip -p "$APK" assets/sc_ui/img/puerto.webp | sha256sum | cut -d" " -f1)
adb shell run-as "$PKG" sha256sum files/background/lt.png files/background/dk.png | tee evidence/wallpaper.txt
test "$(grep -c "^$WALL_SHA " evidence/wallpaper.txt)" = 2 || exit 1
# -g grants the microphone too. Start the optional voice test as a new player,
# so it exercises a denial and the path back from Android settings.
if [ "${SC_PRUEBA:-}" = "extras" ]; then
  adb shell pm revoke "$PKG" android.permission.RECORD_AUDIO || { echo "::error::microphone setup failed"; exit 1; }
fi
# First-run gates of FCL (LegalAgreement.VERSION = 2, storage notice) are accepted here, not tapped through.
adb shell run-as "$PKG" mkdir -p shared_prefs
adb shell "run-as $PKG sh -c 'cat > shared_prefs/launcher.xml'" <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <int name="legal_agreement_version" value="2" />
    <boolean name="isAgree" value="true" />
</map>
XML
# For a complete staged pack family, point the existing debug-only switches at the same test
# folder before the JVM starts. Production builds ignore them. Keep single-manifest tests valid.
if [[ "${SC_PACK_PRUEBA:-}" =~ ^https://descargas\.servidorcobblemon\.es/movil/prueba-ci-adapt-[0-9a-f]{24}/sc-pack\.json$ ]]; then
  family="${SC_PACK_PRUEBA%/*}"
  adb shell "run-as $PKG sh -c 'cat > shared_prefs/sc.xml'" <<XML || exit 1
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="debug_manifest_url">$family/sc-pack.json</string>
    <string name="debug_manifest_pro_url">$family/sc-pack-pro.json</string>
    <string name="debug_manifest_lite_url">$family/sc-pack-lite.json</string>
</map>
XML
fi
adb logcat -c
# Streamed to a file as it happens, so the log survives even if the emulator itself dies
(adb logcat -v time > evidence/logcat-live.txt 2>&1 &)
# Right after boot Google Play services restarts itself, and Android kills any app using its font provider with it
# (seen in CI: "depends on provider ... FontsProvider in dying proc"). Let it settle, and relaunch once if that happens.
sleep 60
# In the disposable debug emulator only, deny the JNA marker once. Its siblings must
# finish, the real visible retry button must work, and Java must not be reinstalled.
runtime_retry() {
  python3 - "$PKG" <<'RUNTIME_PY'
from pathlib import Path
from subprocess import check_output, TimeoutExpired, CalledProcessError
from time import monotonic, sleep
from xml.etree import ElementTree
import re
import sys

package = sys.argv[1]
def adb(*args):
    return check_output(['adb', *args], timeout=25)

def private(*args):
    return adb('shell', 'run-as', package, *args).strip()

def identity():
    return private('stat', '-c', '%i:%Y:%s', 'app_runtime/java/jre21/version')

def screen(label):
    Path('evidence/runtime-' + label + '.png').write_bytes(adb('exec-out', 'screencap', '-p'))

def retry_bounds(root):
    # The help paragraph also says "pulsa Reintentar" and precedes the button.
    for node in root.iter('node'):
        if node.get('enabled') != 'true':
            continue
        if not any(node.get(attr, '').strip().casefold() == 'reintentar' for attr in ('text', 'content-desc')):
            continue
        bounds = re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', node.get('bounds', ''))
        if bounds:
            x1, y1, x2, y2 = map(int, bounds.groups())
            if x2 > x1 and y2 > y1:
                return x1, y1, x2, y2

def retry_button(timeout, label):
    deadline = monotonic() + timeout
    button = None
    while monotonic() < deadline:
        sleep(2)
        try:
            adb('shell', 'pidof', package)
        except CalledProcessError:
            # Keep the same pre-existing cold-boot retry for a terminated emulator process.
            sys.exit(88)
        try:
            adb('shell', 'uiautomator', 'dump', '/sdcard/sc-runtime.xml')
            root = ElementTree.fromstring(adb('exec-out', 'cat', '/sdcard/sc-runtime.xml'))
        except (CalledProcessError, TimeoutExpired, ElementTree.ParseError):
            continue
        button = retry_bounds(root)
        if button:
            break
    screen(label)
    assert button, 'runtime retry did not appear'
    with Path('evidence/runtime-buttons.txt').open('a') as buttons:
        print(label, *button, file=buttons)
    return button

button = retry_button(215, 'error')
before = identity()
assert before
# Exercise the second entry point without granting access to a file or importing one.
# A separate task opens its own first-run page while JNA is still unavailable.
def active():
    for line in adb('shell', 'dumpsys', 'activity', 'activities').splitlines():
        if package.encode() in line and re.search(rb'(?:mResumedActivity|topResumedActivity).*ActivityRecord', line):
            return line.split(b'ActivityRecord{', 1)[1].split()[0]
    raise RuntimeError('no active splash activity')

first = active()
path = 'file:///sdcard/sc-runtime-unused.mrpack'
adb('shell', 'am', 'start', '-W', '-f', '0x18000000', '-a', 'android.intent.action.VIEW',
    '-t', 'application/octet-stream', '-d', path, '-p', package)
retry_button(50, 'import-error')
assert active() != first, 'import did not open a second activity'
adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
button = retry_button(45, 'original-error')
assert active() == first, 'import displaced the first retry action'
assert identity() == before
private('rmdir', 'app_runtime/.sc-installing-jna')
x1, y1, x2, y2 = button
adb('shell', 'input', 'tap', str((x1+x2)//2), str((y1+y2)//2))
deadline = monotonic() + 65
while monotonic() < deadline:
    sleep(2)
    active = adb('shell', 'dumpsys', 'activity', 'activities')
    if re.search(rb'(?:mResumedActivity|topResumedActivity).*MainActivity', active):
        break
else:
    screen('stalled')
    raise RuntimeError('runtime did not recover in the same activity')
assert before == identity(), 'Java was installed twice'
assert private('cat', 'app_runtime/jna/version').isdigit()
assert b'.sc-installing-' not in private('ls', '-a', 'app_runtime')
Path('evidence/runtime-retry.txt').write_text('OK independent import and original error screens, JNA recovered after one tap, Java 21 unchanged, no pending runtime\n')
RUNTIME_PY
}
PID=""
retry_runtime=0
if [ "${SC_PRUEBA:-}" = "extras" ]; then
  adb shell run-as "$PKG" mkdir -p app_runtime/.sc-installing-jna || exit 1
  retry_runtime=1
fi
for intento in 1 2 3; do
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null
  if [ "$retry_runtime" -eq 1 ]; then
    runtime_retry
    result=$?
    if [ "$result" -eq 88 ] && [ "$intento" -lt 3 ]; then continue; fi
    if [ "$result" -ne 0 ]; then echo "::error::first-run retry failed"; exit 1; fi
    retry_runtime=0
  fi
  # Wait for MainActivity (the runtimes are unpacked on first start; that can take a few minutes on the emulator)
  for i in $(seq 1 60); do
    adb shell dumpsys activity activities | grep -q "mResumedActivity.*MainActivity\|topResumedActivity.*MainActivity" && break
    sleep 5
  done
  sleep 15
  PID=$(adb shell pidof "$PKG" | tr -d '\r')
  [ -n "$PID" ] && break
  echo "launch $intento: the app died right after starting, relaunching" | tee -a evidence/apk.txt
done
adb shell screencap -p /sdcard/s.png && adb pull /sdcard/s.png evidence/debug-0-tras-arranque.png >/dev/null
[ -n "$PID" ] || { echo "::error::debug app not running"; adb logcat -d > evidence/debug-logcat.txt; exit 1; }
adb forward tcp:9222 "localabstract:webview_devtools_remote_$PID"
# Test update of the modpack, served from the runner (the emulator reaches the host at 10.0.2.2)
python3 .github/scripts/sc-pack-ci.py packci || { echo "::error::could not build the test pack"; exit 1; }
# Test app update (phase 5): a manifest offering the same debug build as a much newer version (versionCode 999999)
cp apk/debugci/*.apk packci/app-ci.apk
printf '{"versionCode":999999,"versionName":"9.9.9-ci","notas":"Prueba de CI.","apks":{"x86_64":{"url":"http://10.0.2.2:8000/app-ci.apk","sha256":"%s","size":%s}}}\n' \
  "$(sha256sum packci/app-ci.apk | cut -d' ' -f1)" "$(stat -c %s packci/app-ci.apk)" > packci/sc-app.json
adb shell appops set "$PKG" REQUEST_INSTALL_PACKAGES allow
cp .github/scripts/fake-authorize.html packci/
# Microsoft's real sign-in page for the app's exact request (client ID, nativeclient redirect, PKCE), checked from the
# runner because the emulator cannot draw it: it must answer with the sign-in form, not an AADSTS error.
MS_URL="https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize?client_id=b02d1916-762f-4732-ad9e-f10fc0a71fe9&response_type=code&redirect_uri=https%3A%2F%2Flogin.microsoftonline.com%2Fcommon%2Foauth2%2Fnativeclient&scope=XboxLive.signin%20offline_access&prompt=select_account&state=ci$RANDOM$RANDOM&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256"
MS_CODE=$(curl -sL -A "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36" -o evidence/microsoft-authorize.html -w '%{http_code} %{url_effective}' "$MS_URL")
echo "Microsoft authorize: $MS_CODE" | tee -a evidence/apk.txt
# Accepted = HTTP 200 on Microsoft's consumer sign-in form (login.live.com/oauth20_authorize.srf) and no AADSTS error
if grep -qo "AADSTS[0-9]*" evidence/microsoft-authorize.html || ! echo "$MS_CODE" | grep -q "^200 https://login.live.com/oauth20_authorize.srf"; then
  echo "::error::Microsoft's sign-in page refuses the app's request: $(grep -o 'AADSTS[0-9]*[^<]*' evidence/microsoft-authorize.html | head -1)"
  FALLO=1
fi
(cd packci && python3 -m http.server 8000 >/dev/null 2>&1 &)
sleep 2
node .github/scripts/sc-ui-check.mjs "$PKG" || FALLO=1
if [ "${SC_PRUEBA:-}" = "extras" ] && [ "$FALLO" -eq 0 ]; then
  # Revocation may kill the app. Reconnect to the new WebView and inspect persisted choices.
  adb shell pm revoke "$PKG" android.permission.RECORD_AUDIO || FALLO=1
  adb shell am force-stop "$PKG"
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null
  sleep 12
  PID=$(adb shell pidof "$PKG" | tr -d '\r')
  adb forward tcp:9222 "localabstract:webview_devtools_remote_$PID" || FALLO=1
  node .github/scripts/sc-ui-check.mjs "$PKG" --revoked || FALLO=1
fi
timeout 60 adb logcat -d > evidence/debug-logcat.txt
if grep -A3 "FATAL EXCEPTION" evidence/debug-logcat.txt | grep -q "$PKG"; then
  echo "::error::debug: the app crashed"; grep -A20 "FATAL EXCEPTION" evidence/debug-logcat.txt | head -40; FALLO=1
fi
[ $FALLO -eq 0 ] && echo "SMOKE OK"
# The result is kept in a file and judged by a later step: the emulator has hung on shutdown after the game ran,
# and that must not decide (or stall) the job. Kill it ourselves.
# The app's own log (FCL Logging: «SC pack: …» lines and full stack traces that never reach logcat)
adb pull /sdcard/SCLauncher/log evidence/app-log >/dev/null 2>&1 || true
echo "$FALLO" > evidence/resultado.txt
adb emu kill >/dev/null 2>&1 || true
sleep 10
# Killing qemu alone was not enough: the step still waited until its 45-min cap (28-10: script done at 02:34, step
# ended 03:06). The action keeps the emulator's output pipes, and its helpers (netsimd, crashpad_handler, the emulator
# launcher) hold them. Note what is left, then kill everything run from the emulator folder and our own background jobs.
ps -eo pid,ppid,etime,cmd | grep -E "emulator|qemu|netsim|crashpad|adb|http.server" | grep -v grep > evidence/procesos-al-cerrar.txt || true
pkill -9 -f "${ANDROID_HOME:-/usr/local/lib/android/sdk}/emulator/" >/dev/null 2>&1 || true
pkill -9 -f qemu-system >/dev/null 2>&1 || true
pkill -9 -f "http.server 8000" >/dev/null 2>&1 || true
pkill -9 -f "adb logcat" >/dev/null 2>&1 || true
# Without this the action's own «adb emu kill» waits on the dead emulator until the step times out
adb kill-server >/dev/null 2>&1 || true
exit 0
