# Starts the enhanced service of PhoneAgent (its shell-uid helper) on this phone, for phones
# without wireless debugging. The app gives this script to the shell only. With the phone on USB
# and USB debugging allowed, run on a computer the command the app shows: it copies this script
# from the app into a directory of the shell and runs the copy there, if it ends in this script's
# last line. Run it again after every restart of the phone.
#
# This script holds no secret. The one-time nonce is made here, on the phone, when the script
# runs, and reaches the helper only through a pipe. Every shell process on the phone can read the
# command line and the environment of every other, so the nonce is never exported and is only
# ever an argument of the shell's builtin echo, never of another program. Arming the app (step 3)
# passes only its SHA-256; the helper hands the nonce itself to the app.
#
# The whole script is one group, from the { below to the last line: the shell runs a group only
# once it has read all of it, so a copy cut short anywhere is a syntax error and runs nothing.
#
# Exit status: 0 the app admitted the helper this script started; 1 it did not (the reason is
# printed).

{
fail() {
  echo "start-helper: $*" >&2
  exit 1
}

# Whether $1 is a pid (digits, no leading zero) none of $before, the pids from before the launch.
new_pid() {
  case "$1" in
    '' | 0* | *[!0-9]*) return 1 ;;
  esac
  case "$before" in
    *" $1 "*) return 1 ;;
  esac
  return 0
}

# Whether a helper process with pid $1 runs now.
runs() {
  case " $(pidof "$name") " in
    *" $1 "*) return 0 ;;
  esac
  return 1
}

start_helper() {
  pkg='@PACKAGE@'
  authority='content://@AUTHORITY@'
  name='@PROCESS@'
  main='@HELPER_MAIN@'
  log='adb logcat -d -s PhoneAgentHelper PhoneAgentHelperClient'
  command -v pidof > /dev/null || fail "pidof is missing on this phone"

  # 1. The helper's code comes from the installed APK; the helper checks this itself.
  apk=$(pm path "$pkg" | sed -n 's/^package://p' | grep '/base\.apk$' | head -n 1)
  [ -n "$apk" ] || fail "$pkg is not installed"

  # 2. The nonce: 32 random bytes as 64 lowercase hex characters, and their SHA-256.
  nonce=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
  [ "${#nonce}" -eq 64 ] || fail "could not read 32 random bytes"
  hash=$(echo -n "$nonce" | sha256sum | cut -d ' ' -f 1)
  [ "${#hash}" -eq 64 ] || fail "could not compute a SHA-256 (is sha256sum missing on this phone?)"

  # 3. Arm the app with the SHA-256; this also starts the app if it is not running.
  armed=$(content call --uri "$authority" --method arm --arg "$hash")
  case "$armed" in
    *accepted=true*) ;;
    *) fail "the app refused to arm: $armed" ;;
  esac

  # 4. Launch. The pids from before: of the helpers running now, and the one the app reports (that
  #    helper may have exited before the app heard of it). setsid takes the helper out of this adb
  #    session, which ends with this script.
  was=$(content call --uri "$authority" --method status | sed -n 's/.*[{ ]helperPid=\([^,}]*\)[,}].*/\1/p')
  before=" $(pidof "$name") $was "
  echo "$nonce" | CLASSPATH="$apk" setsid app_process /system/bin --nice-name="$name" "$main" "$pkg" > /dev/null 2>&1 &

  # 5. Wait until the app reports as connected a helper that runs now, with none of the pids from
  #    before step 4. A helper the app refuses exits: once no new one runs, waiting longer is
  #    pointless.
  tries=0
  status=""
  while [ "$tries" -lt 40 ]; do
    status=$(content call --uri "$authority" --method status)
    state=$(echo "$status" | sed -n 's/.*[{ ]state=\([^,}]*\)[,}].*/\1/p')
    pid=$(echo "$status" | sed -n 's/.*[{ ]helperPid=\([^,}]*\)[,}].*/\1/p')
    if [ "$state" = CONNECTED ] && new_pid "$pid" && runs "$pid"; then
      echo "start-helper: the app admitted helper pid $pid"
      exit 0
    fi
    if [ "$tries" -ge 6 ]; then
      running=no
      for p in $(pidof "$name"); do
        new_pid "$p" && running=yes
      done
      [ "$running" = yes ] || fail "the helper exited without being admitted ($status); its log: $log"
    fi
    sleep 0.5
    tries=$((tries + 1))
  done
  fail "the app did not admit the helper after 40 checks ($status); its log: $log"
}

start_helper; }
