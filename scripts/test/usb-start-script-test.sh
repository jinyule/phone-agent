#!/usr/bin/env bash
# Tests the USB start script (app/src/main/res/raw/start_helper.sh) and the command that copies it
# from the app and runs it (start_helper_command.txt there) on fake phone commands; no device is
# touched.
#
#   bash scripts/test/usb-start-script-test.sh [template [command]]
#
# Android runs the script in mksh. So does this test when mksh is installed, else in dash, else in
# sh; it prints which. USB_START_SHELL names another shell: CI installs mksh and names it, so there
# the test runs in mksh or the step fails. macOS's /bin/sh is a
# bash whose echo prints -n, so it hashes other bytes than the phone; use dash there.
#
# Every fake records its arguments and its environment, as any shell process on a phone can read
# those of the others: the nonce must appear in none of them, in no output and in no file. Changed
# copies of the script check that this test sees the ways a nonce gets out.
#
# Exit status: 0 when every case passes; 1 otherwise (each failure is printed).
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
template="${1:-$here/../../app/src/main/res/raw/start_helper.sh}"
command_template="${2:-$here/../../app/src/main/res/raw/start_helper_command.txt}"
[ -f "$template" ] || { echo "usb-start-script-test: no template at $template" >&2; exit 1; }
[ -f "$command_template" ] || { echo "usb-start-script-test: no command at $command_template" >&2; exit 1; }

shell="${USB_START_SHELL:-}"
if [ -z "$shell" ]; then
  for candidate in mksh dash sh; do
    shell="$(command -v "$candidate")" && break
  done
fi
echo "usb-start-script-test: running the script in $shell"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

PKG=org.example.agent
AUTHORITY=$PKG.helper
PROCESS=$PKG:helper
MAIN=dev.phoneagent.privileged.helper.HelperMain
OLD_PID=111
NEW_PID=4321
script="$(sed -e "s/@PACKAGE@/$PKG/g" -e "s/@AUTHORITY@/$AUTHORITY/g" -e "s/@PROCESS@/$PROCESS/g" \
  -e "s/@HELPER_MAIN@/$MAIN/g" "$template")"$'\n'
# The command, with the copy in each case's directory instead of the phone's.
PHONE_COPY=/data/local/tmp/pa-start.sh
command="$(sed -e "s/@AUTHORITY@/$AUTHORITY/g" "$command_template")"
if [[ "$script$command" == *@[A-Z_]*@* ]]; then
  echo "usb-start-script-test: the template or the command has a placeholder this test does not fill" >&2
  exit 1
fi
[[ "$command" == *"$PHONE_COPY"* ]] || { echo "usb-start-script-test: the command does not copy to $PHONE_COPY" >&2; exit 1; }
# The script's last line, and the names its lines start with (its functions'): a copy cut short
# within one of those must not run what a prefix names.
last_line="${script%$'\n'}"
last_line="${last_line##*$'\n'}"
names="$(printf '%s' "$script" | grep -o '^[A-Za-z_][A-Za-z0-9_]*') ${last_line//[^A-Za-z0-9_]/ }"

# The computer's own programs, for the fakes (type -P: not the builtins); the script sees only
# the fakes.
for tool in bash env od tr cut sed grep head cat tee xargs echo sleep rm; do
  type -P "$tool" > /dev/null || { echo "usb-start-script-test: $tool is missing on this computer" >&2; exit 1; }
done
BASH_PATH="$(type -P bash)"
ENV_PATH="$(type -P env)"
CAT="$(type -P cat)"
CUT="$(type -P cut)"
TR="$(type -P tr)"
if SHA="$(type -P sha256sum)"; then :; elif SHA="$(type -P shasum)"; then SHA="$SHA -a 256"; else
  echo "usb-start-script-test: neither sha256sum nor shasum is on this computer" >&2
  exit 1
fi
sha256() { $SHA | "$CUT" -d ' ' -f 1; }

# What every fake does first: one line of its arguments, and its environment.
record='n=${0##*/}
line="$n"
for a in "$@"; do line="$line [$a]"; done
printf "%s\n" "$line" >> "$FAKE_LOG/argv"
'"$ENV_PATH"' > "$FAKE_LOG/env.$n.$$"'

# fake <bin dir> <name> <body>: a recording fake command.
fake() {
  printf '#!%s\n%s\n%s\n' "$BASH_PATH" "$record" "$3" > "$1/$2"
  chmod +x "$1/$2"
}

# make_bin <dir> [command to leave out...]: the phone's commands.
make_bin() {
  local bin="$1" tool
  shift
  mkdir -p "$bin"
  for tool in od tr cut sed grep head cat tee xargs echo; do
    fake "$bin" "$tool" "exec $(type -P "$tool") \"\$@\""
  done
  fake "$bin" sha256sum "exec $SHA \"\$@\""
  # The script waits 0.5 s between checks; the fake phone answers at once. On a phone the helper
  # shows in pidof as soon as it starts, but a loaded computer can start the fake helper after the
  # script's sixth check: so a wait first lets the fake helper finish (admitted, or exited), giving
  # up for good after 5 s (a copy that launches nothing). mksh has its own sleep, which waits the
  # full 0.5 s.
  fake "$bin" sleep 'waited=0
while [ ! -f "$FAKE_STATE/done" ] && [ ! -f "$FAKE_STATE/no_helper" ] && [ "$waited" -lt 500 ]; do
  '"$(type -P sleep)"' 0.01
  waited=$((waited + 1))
done
[ -f "$FAKE_STATE/done" ] || : > "$FAKE_STATE/no_helper"
exec '"$(type -P sleep)"' 0.01'
  fake "$bin" toybox 'tool="$1"; shift; exec "$FAKE_BIN/$tool" "$@"'
  fake "$bin" sh 'exec "$FAKE_SHELL" "$@"'
  local word cut
  for word in $names; do
    for ((cut = 1; cut <= ${#word}; cut++)); do
      [ -e "$bin/${word:0:cut}" ] || fake "$bin" "${word:0:cut}" ''
    done
  done
  fake "$bin" pm '[ "$1" = path ] && [ "$2" = "$FAKE_PKG" ] || exit 2
[ ! -f "$FAKE_STATE/not_installed" ] || exit 1
echo "package:/data/app/~~Q==/$2-R==/base.apk"
echo "package:/data/app/~~Q==/$2-R==/split_config.arm64_v8a.apk"'
  # content: call arm and status as the app answers them; read the script, which may fail as
  # AOSP's content does (the error printed, the exit status 0).
  fake "$bin" content 'sub="$1"; method=""; arg=""; uri=""
while [ $# -gt 0 ]; do
  case "$1" in
    --method) method="$2"; shift 2 ;;
    --arg) arg="$2"; shift 2 ;;
    --uri) uri="$2"; shift 2 ;;
    *) shift ;;
  esac
done
if [ "$sub" = read ]; then
  if [ "$uri" != "content://$FAKE_AUTHORITY/start-helper.sh" ] || [ -f "$FAKE_STATE/copy_fails" ]; then
    echo "Error while accessing provider:$uri" >&2
    echo "java.lang.IllegalArgumentException: Unknown authority" >&2
    exit 0
  fi
  exec '"$CAT"' "$FAKE_STATE/script"
fi
[ "$uri" = "content://$FAKE_AUTHORITY" ] || { echo "Error while accessing provider:$uri"; exit 0; }
case "$method" in
  arm)
    if [ -f "$FAKE_STATE/refuse_arm" ]; then
      echo "Result: Bundle[{reason=refused by the fake app, accepted=false}]"
    else
      printf "%s" "$arg" > "$FAKE_STATE/armed"
      echo "Result: Bundle[{accepted=true}]"
    fi ;;
  status)
    if [ -f "$FAKE_STATE/status_after_launch" ] && [ -f "$FAKE_STATE/nonce_seen" ]; then
      '"$CAT"' "$FAKE_STATE/status_after_launch"
    elif [ -f "$FAKE_STATE/status_reply" ]; then
      '"$CAT"' "$FAKE_STATE/status_reply"
    elif [ -f "$FAKE_STATE/admitted" ]; then
      echo "Result: Bundle[{helperPid=$('"$CAT"' "$FAKE_STATE/admitted"), state=CONNECTED}]"
    elif [ -f "$FAKE_STATE/old_pid" ]; then
      echo "Result: Bundle[{state=CONNECTED, helperPid=$('"$CAT"' "$FAKE_STATE/old_pid")}]"
    else
      echo "Result: Bundle[{helperPid=-1, state=NOT_CONNECTED}]"
    fi ;;
  *) echo "Result: null" ;;
esac'
  fake "$bin" pidof '[ "$1" = "$FAKE_PROCESS" ] || exit 1
pids="$('"$CAT"' "$FAKE_STATE/old_pid" "$FAKE_STATE/running" 2> /dev/null | '"$TR"' "\n" " ")"
[ -n "$pids" ] || exit 1
echo $pids'
  fake "$bin" setsid 'exec "$@"'
  # The helper: shows in pidof while it runs, reads its nonce from stdin, and is admitted when its
  # SHA-256 is the armed one (unless the case refuses it); a refused helper exits (unless the case
# keeps it running).
  fake "$bin" app_process 'echo "$FAKE_NEW_PID" > "$FAKE_STATE/running"
IFS= read -r n
printf "%s" "$n" > "$FAKE_STATE/nonce_seen"
hash_ok=no
[ "$(printf "%s" "$n" | '"$SHA"' | '"$CUT"' -d " " -f 1)" != "$('"$CAT"' "$FAKE_STATE/armed" 2> /dev/null)" ] || hash_ok=yes
printf "CLASSPATH=%s args=%s hash_ok=%s\n" "$CLASSPATH" "$*" "$hash_ok" > "$FAKE_STATE/launch"
if [ "$hash_ok" = yes ] && [ ! -f "$FAKE_STATE/reject_new" ]; then
  echo "$FAKE_NEW_PID" > "$FAKE_STATE/admitted"
elif [ ! -f "$FAKE_STATE/refused_stays" ]; then
  '"$(type -P rm)"' -f "$FAKE_STATE/running"
fi
: > "$FAKE_STATE/done"'
  for tool in "$@"; do rm -f "$bin/$tool"; done
}

make_bin "$work/bin" || exit 1
timeout_cmd=()
if command -v timeout > /dev/null; then timeout_cmd=("$(command -v timeout)" 60); fi

failures=0
fail() {
  echo "FAIL $case_name: $*"
  failures=$((failures + 1))
}

# run <case> <expected exit status|any> <script text> [bin dir]: runs the command the app shows on
# a fresh fake phone, the app giving it the script; with via=direct, runs the script itself. $setup
# lists its state files: a name, or name=content with ~ for a space. $precopy, when set, is a copy
# already where the command copies to, which the shell can read but not write; with
# precopy_writable set, the shell can write it too.
case_index=0
run() {
  case_name="$1"
  local expected="$2" text="$3" bin="${4:-$work/bin}" entry started=$SECONDS
  case_index=$((case_index + 1))
  dir="$work/case-$case_index"
  mkdir -p "$dir/state" "$dir/log" "$dir/home"
  set -f
  for entry in ${setup:-}; do
    case "$entry" in
      *=*) printf '%s\n' "${entry#*=}" | tr '~' ' ' > "$dir/state/${entry%%=*}" ;;
      *) touch "$dir/state/$entry" ;;
    esac
  done
  set +f
  if [ "${via:-command}" = direct ]; then
    printf '%s' "$text" > "$dir/pa-start.sh"
    set -- "$dir/pa-start.sh"
  else
    printf '%s' "$text" > "$dir/state/script"
    set -- -c "${command//"$PHONE_COPY"/$dir/pa-start.sh}"
  fi
  if [ -n "${precopy:-}" ]; then
    printf '%s' "$precopy" > "$dir/pa-start.sh"
    if [ -z "${precopy_writable:-}" ]; then
      chmod 444 "$dir/pa-start.sh"
      if [ -w "$dir/pa-start.sh" ]; then
        echo "usb-start-script-test: cannot make a copy this user cannot write (run as root?)" >&2
        exit 1
      fi
    fi
  fi
  output="$(cd "$dir/home" && "$ENV_PATH" -i PATH="$bin" HOME="$dir/home" FAKE_BIN="$bin" FAKE_LOG="$dir/log" \
    FAKE_STATE="$dir/state" FAKE_PKG="$PKG" FAKE_AUTHORITY="$AUTHORITY" FAKE_PROCESS="$PROCESS" \
    FAKE_NEW_PID="$NEW_PID" FAKE_SHELL="$shell" ${timeout_cmd[@]+"${timeout_cmd[@]}"} "$shell" "$@" 2>&1)"
  status=$?
  touch "$dir/log/argv"
  # The launched helper runs in the background; wait until it is done with its files.
  if [ -f "$dir/state/running" ] || grep -q '^app_process ' "$dir/log/argv"; then
    local waited=0
    while [ ! -f "$dir/state/done" ] && [ "$waited" -lt 100 ]; do
      sleep 0.05
      waited=$((waited + 1))
    done
  fi
  [ -z "${USB_START_TIMES:-}" ] || echo "$((SECONDS - started))s $case_name" >&2
  if [ "$expected" != any ] && [ "$status" -ne "$expected" ]; then
    fail "exit status $status, expected $expected: $output"
  fi
}

ran() { grep -q "^$1 " "$dir/log/argv" || grep -qx "$1" "$dir/log/argv"; }
called_app() { grep -q '^content \[call\]' "$dir/log/argv"; }

# Where the nonce the helper read got out to, into $found: files of the case besides the helper's
# own copy, and "output" for the script's output. Returns 2 when the helper read no 64-hex nonce
# ($seen_nonce is what it read). Runs in this shell, not in a command substitution: what the
# caller does on that return counts.
leaks() {
  found=""
  seen_nonce="$(cat "$dir/state/nonce_seen" 2> /dev/null)"
  [[ "$seen_nonce" =~ ^[0-9a-f]{64}$ ]] || return 2
  found="$(grep -rlF -- "$seen_nonce" "$dir" | grep -v '/state/nonce_seen$' | sed "s|$dir/||" | tr '\n' ' ')"
  if printf '%s' "$output" | grep -qF -- "$seen_nonce"; then found="${found}output"; fi
  return 0
}

# nonce_check kept|caught: fails the case when the helper read no 64-hex nonce, or when the nonce
# got out (kept), or did not get out where this test sees it (caught, for a changed copy).
nonce_check() {
  if ! leaks; then
    fail "the helper read '$seen_nonce', not a 64-hex nonce"
  elif [ "$1" = kept ] && [ -n "$found" ]; then
    fail "the nonce got out into: $found"
  elif [ "$1" = caught ] && [ -z "$found" ]; then
    fail "the nonce got out unseen"
  fi
}

status_checks() { grep -c "^content .*\[--method\] \[status\]" "$dir/log/argv"; }

# A normal start: the app gets only the nonce's SHA-256, the helper the nonce on stdin.
setup="" run "starts the helper" 0 "$script"
[[ "$output" == *"the app admitted helper pid $NEW_PID"* ]] || fail "unexpected output: $output"
ran sh || fail "the copy did not run"
grep -qx "CLASSPATH=/data/app/~~Q==/$PKG-R==/base.apk args=/system/bin --nice-name=$PROCESS $MAIN $PKG hash_ok=yes" \
  "$dir/state/launch" || fail "launched as: $(cat "$dir/state/launch" 2> /dev/null)"
[ "$(cat "$dir/state/armed")" = "$(printf '%s' "$(cat "$dir/state/nonce_seen")" | sha256)" ] ||
  fail "the app was not armed with the nonce's SHA-256"
nonce_check kept

setup="old_pid=$OLD_PID" run "a helper from before is connected; the new one is admitted" 0 "$script"
[[ "$output" == *"helper pid $NEW_PID"* ]] || fail "unexpected output: $output"
nonce_check kept

# A refused helper exits; the script says so without waiting for all its checks.
for setup in "old_pid=$OLD_PID reject_new" "reject_new"; do
  run "the new helper is refused ($setup)" 1 "$script"
  [[ "$output" == *"the helper exited without being admitted"* ]] || fail "unexpected output: $output"
  [ "$(status_checks)" -le 10 ] || fail "waited for $(status_checks) status checks"
  nonce_check kept
done

# Only a well-formed pid of a helper that did not run before the launch counts as this start's.
# While the new helper runs, the script waits for all its checks.
setup="old_pid=$OLD_PID status_reply=Result:~Bundle[{helperPid=$OLD_PID,~state=CONNECTED}]" \
  run "the app reports the old helper; the new one runs" 1 "$script"
[[ "$output" == *"the app did not admit the helper after 40 checks"* ]] || fail "unexpected output: $output"
# The new helper exits here, which ends the waiting sooner.
for reply in "{state=CONNECTED}" "{helperPid=, state=CONNECTED}" "{helperPid=0, state=CONNECTED}" \
  "{helperPid=-1, state=CONNECTED}" "{helperPid=abc, state=CONNECTED}" "{helperPid=${NEW_PID}x, state=CONNECTED}" \
  "{helperPid=0$NEW_PID, state=CONNECTED}" "{helperPid=$OLD_PID, state=CONNECTED}" \
  "{helperPid=$NEW_PID, state=CONNECTED_LATER}" "{helperPid=$NEW_PID, laststate=CONNECTED}" \
  "{xhelperPid=$NEW_PID, state=CONNECTED}"; do
  setup="old_pid=$OLD_PID reject_new status_reply=Result:~Bundle[${reply// /~}]" run "the app reports $reply" 1 "$script"
  [[ "$output" == *"the helper exited without being admitted"* ]] || fail "unexpected output: $output"
done
setup=""

# The app may report a helper that exited before it heard of it, from before the launch on or only
# after it; and a new helper may get that pid. Only a pid the app reports that runs now, and that
# neither ran before the launch nor was reported then, counts. (pidof and status are given apart.)
reported="Result:~Bundle[{helperPid=$OLD_PID,~state=CONNECTED}]"
for setup in "reject_new status_reply=$reported" "reject_new status_after_launch=$reported" \
  "reject_new refused_stays status_reply=Result:~Bundle[{helperPid=$NEW_PID,~state=CONNECTED}]"; do
  run "the app reports a helper that is not this start's ($setup)" 1 "$script"
  [[ "$output" == *"the helper exited without being admitted"* ]] || fail "unexpected output: $output"
done
setup=""

# A pid counts only as a whole word: the app may report a pid that is part of the running new
# helper's, at either end (that helper is refused but stays); and a new helper's pid may be part of
# one from before the launch.
for part in "${NEW_PID%?}" "${NEW_PID#?}"; do
  setup="reject_new refused_stays status_after_launch=Result:~Bundle[{helperPid=$part,~state=CONNECTED}]" \
    run "the app reports $part while $NEW_PID runs" 1 "$script"
  [[ "$output" == *"the app did not admit the helper after 40 checks"* ]] || fail "unexpected output: $output"
done
for setup in "old_pid=${NEW_PID}0" "old_pid=1$NEW_PID"; do
  run "a helper from before has a pid around the new one's ($setup)" 0 "$script"
  [[ "$output" == *"the app admitted helper pid $NEW_PID"* ]] || fail "unexpected output: $output"
done
setup=""

setup="refuse_arm" run "the app refuses to arm" 1 "$script"
[[ "$output" == *"refused by the fake app"* ]] || fail "the app's reason is not shown: $output"
ran app_process && fail "launched although the app refused to arm"

setup="not_installed" run "the app is not installed" 1 "$script"
[[ "$output" == *"$PKG is not installed"* ]] || fail "unexpected output: $output"
called_app && fail "called the app although it is not installed"

for tool in sha256sum pidof; do
  make_bin "$work/bin-without-$tool" "$tool" || exit 1
  setup="" run "$tool is missing" 1 "$script" "$work/bin-without-$tool"
  [[ "$output" == *"$tool"*"missing on this phone"* ]] || fail "unexpected output: $output"
  called_app && fail "called the app without $tool"
done

# A copy cut short, or empty (content prints its error yet exits 0), runs nothing: the command
# stops at the missing last line; and the script by itself, cut at a line end, within a line, or at
# any byte of its last line, runs no command.
copy_refused() {
  [[ "$output" == *"start-helper: copying the script failed"* ]] || fail "unexpected output: $output"
  [ "$(commands_run)" = "content grep " ] || fail "ran $(commands_run)"
}
commands_run() { cut -d ' ' -f 1 "$dir/log/argv" | sort -u | tr '\n' ' '; }
cut_copies=("")
lines="$(printf '%s' "$script" | wc -l | tr -d ' ')"
cut=1
while [ "$cut" -lt "$lines" ]; do
  whole="$(head -n "$cut" <<< "$script")"$'\n'
  next="$(sed -n "$((cut + 1))p" <<< "$script")"
  cut_copies+=("$whole" "$whole${next:0:$(((${#next} + 1) / 2))}")
  cut=$((cut + 1))
done
but_last="${script%"$last_line"$'\n'}"
[ "$but_last$last_line"$'\n' = "$script" ] || fail "the script's last line was not found"
for ((cut = 0; cut < ${#last_line}; cut++)); do cut_copies+=("$but_last${last_line:0:cut}"); done
for text in "${cut_copies[@]}"; do
  setup="" run "a copy of the first ${#text} bytes" 1 "$text"
  copy_refused
  via=direct setup="" run "the first ${#text} bytes by themselves" any "$text"
  [ ! -s "$dir/log/argv" ] || fail "ran $(commands_run)"
done
setup="copy_fails" run "the copy from the app fails" 1 "$script"
copy_refused
[[ "$output" == *"Error while accessing provider"* ]] || fail "content's error is not shown: $output"

# A whole copy from before that the shell can read but not write (root left it, say): the
# redirection fails, so content does not run and the old copy stays; the command runs nothing.
old_copy="head -n 0 /the-old-copy-ran"$'\n'"$script"
precopy="$old_copy" setup="" run "an old copy the shell cannot write" 1 "$script"
[[ "$output" == *"start-helper: copying the script failed"* ]] || fail "unexpected output: $output"
[ "$(grep -c '^head \[-n\] \[0\] \[/the-old-copy-ran\]$' "$dir/log/argv")" -eq 0 ] || fail "the old copy ran"
[ ! -s "$dir/log/argv" ] || fail "ran $(commands_run)"

# A whole copy from before that the shell can write, as on the phone after every earlier start:
# the command replaces it rather than adding to it, so the new script runs and the old one does not.
precopy="$old_copy" precopy_writable=1 setup="" run "a whole copy from before that the shell can write" 0 "$script"
[[ "$output" == *"the app admitted helper pid $NEW_PID"* ]] || fail "unexpected output: $output"
[ "$(grep -c '^head \[-n\] \[0\] \[/the-old-copy-ran\]$' "$dir/log/argv")" -eq 0 ] || fail "the old copy ran"

# Changed copies: each puts the nonce where other processes can read it, and must be caught.
nonce_line="  nonce=\$(od -An -N32 -tx1 /dev/urandom | tr -d ' \\n')"
[[ "$script" == *"$nonce_line"$'\n'* ]] || fail "the nonce line changed; update the changed copies"
leaky=(
  "export|export nonce"$'\n'"$script"
  "set -a|set -a"$'\n'"$script"
  "set -o allexport|set -o allexport"$'\n'"$script"
  "an echo function|echo() { toybox echo \$*; }"$'\n'"$script"
  "an echo alias|alias echo='toybox echo'"$'\n'"$script"
  "tee|${script/"| sha256sum"/| tee \"\$HOME/n\" | sha256sum}"
  "xargs|${script/"echo -n \"\$nonce\" |"/echo -n \"\$nonce\" | xargs echo -n |}"
)
if "$shell" -c 'typeset -n r=x' > /dev/null 2>&1; then
  leaky+=(
    "typeset -x|typeset -x nonce"$'\n'"$script"
    "typeset -n|typeset -n ref=nonce"$'\n'"${script/"$nonce_line"/$nonce_line$'\n'  head -n 0 \"\$ref\" 2> /dev/null}"
  )
else
  echo "usb-start-script-test: $shell has no typeset -n; the typeset -x and typeset -n copies are left out"
fi
for entry in "${leaky[@]}"; do
  what="${entry%%|*}"
  text="${entry#*|}"
  case_name="changed copy: $what"
  [ "$text" != "$script" ] || { fail "the change did not apply"; continue; }
  setup="" run "changed copy: $what" any "$text"
  nonce_check caught
done

# The nonce check itself: a helper that read no nonce fails the case, for a normal copy and for a
# changed one alike (the failure counts, as the check runs in this shell).
text="${script/"echo \"\$nonce\" | CLASSPATH"/echo none | CLASSPATH}"
case_name="changed copy: the helper gets no nonce"
[ "$text" != "$script" ] || fail "the change did not apply"
setup="" run "changed copy: the helper gets no nonce" any "$text"
for want in kept caught; do
  counted=$failures
  nonce_check "$want" > /dev/null
  if [ "$failures" -eq $((counted + 1)) ]; then
    failures=$counted
  else
    fail "nonce_check $want passed a helper that read no nonce"
  fi
done

if [ "$failures" -eq 0 ]; then
  echo "usb-start-script-test: all cases passed"
else
  echo "usb-start-script-test: $failures failure(s)"
  exit 1
fi
