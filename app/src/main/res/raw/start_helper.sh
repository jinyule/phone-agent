# Starts the enhanced service of PhoneAgent (its shell-uid helper) on this phone. The app writes
# this file for phones without wireless debugging. Run it from a computer, with the phone connected
# over USB and USB debugging allowed:
#
#   adb shell sh <path of this file>
#
# Run it again after every restart of the phone.
#
# This file holds no secret. The one-time nonce is made here, on the phone, when the script runs,
# and reaches the helper only through a pipe. Every shell process on the phone can read every
# command line, so the nonce is only ever an argument of the shell's builtin echo, never of another
# program, and the app is given only its SHA-256 (content call ... --method arm).
#
# Exit status: 0 the app admitted the helper; 1 it did not (the reason is printed).

pkg='@PACKAGE@'
authority='content://@AUTHORITY@'
name='@PROCESS@'
main='@HELPER_MAIN@'

fail() {
  echo "start-helper: $*" >&2
  exit 1
}

# 1. The helper's code comes from the installed APK; the helper checks this itself.
apk=$(pm path "$pkg" | sed -n 's/^package://p' | grep '/base\.apk$' | head -n 1)
[ -n "$apk" ] || fail "$pkg is not installed"

# 2. The nonce: 32 random bytes as 64 lowercase hex characters.
nonce=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
[ "${#nonce}" -eq 64 ] || fail "could not make a nonce"
hash=$(echo -n "$nonce" | sha256sum | cut -d ' ' -f 1)

# 3. Arm the app with the nonce's hash; this also starts the app if it is not running.
armed=$(content call --uri "$authority" --method arm --arg "$hash")
case "$armed" in
  *accepted=true*) ;;
  *) fail "the app did not arm the nonce: $armed" ;;
esac

# 4. Launch. setsid takes the helper out of this adb session, which ends with this script.
before=" $(pidof "$name") "
echo "$nonce" | CLASSPATH="$apk" setsid app_process /system/bin --nice-name="$name" "$main" "$pkg" > /dev/null 2>&1 &

# 5. Wait until the app reports a new helper pid as connected.
tries=0
status=""
while [ "$tries" -lt 40 ]; do
  status=$(content call --uri "$authority" --method status)
  pid=$(echo "$status" | sed -n 's/.*helperPid=\([0-9]*\).*/\1/p')
  case "$status" in
    *state=CONNECTED*)
      case "$before" in
        *" $pid "*) ;;
        *)
          echo "start-helper: the app admitted helper pid $pid"
          exit 0
          ;;
      esac
      ;;
  esac
  sleep 0.5
  tries=$((tries + 1))
done
fail "the app did not admit the helper within 20 seconds ($status); its log: adb logcat -d -s PhoneAgentHelper PhoneAgentHelperClient"
