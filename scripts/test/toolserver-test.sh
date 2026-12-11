#!/usr/bin/env bash
# Tests scripts/toolserver.sh against a fake adb on PATH; no device is touched.
#
#   bash scripts/test/toolserver-test.sh
#
# Exit status: 0 when every case passes; 1 otherwise (each failure is printed).
set -uo pipefail

script="$(cd "$(dirname "$0")/.." && pwd)/toolserver.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin"
export FAKE_ADB_DIR="$work"

# The fake adb logs every invocation (one line of arguments) and plays a phone with the app's
# ToolServer provider. `adb devices` prints $FAKE_ADB_DIR/devices. Each `status` answers with the
# next line of $FAKE_ADB_DIR/status, the last line once they run out, and nothing after 40 calls (so
# a script that keeps asking ends instead of hanging the test); `pair` and `unpair` answer
# with $FAKE_ADB_DIR/pair and /unpair. `am start` prints $FAKE_ADB_DIR/am. `forward` exits with the
# content of $FAKE_ADB_DIR/forward-rc.
cat > "$work/bin/adb" << 'FAKE'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$FAKE_ADB_DIR/calls"
if [ "${1:-}" = devices ]; then cat "$FAKE_ADB_DIR/devices"; exit 0; fi
[ "${1:-}" = "-s" ] || { echo "fake adb: called without -s" >&2; exit 2; }
shift 2
case "$1 ${2:-} ${3:-}" in
  "shell content call")
    case "$*" in
      *"--method status"*)
        n=$(($(cat "$FAKE_ADB_DIR/status-count" 2> /dev/null || echo 0) + 1))
        echo "$n" > "$FAKE_ADB_DIR/status-count"
        [ "$n" -le 40 ] || exit 4
        lines=$(wc -l < "$FAKE_ADB_DIR/status")
        [ "$n" -le "$lines" ] || n=$lines
        sed -n "${n}p" "$FAKE_ADB_DIR/status" ;;
      *"--method pair"*) cat "$FAKE_ADB_DIR/pair" ;;
      *"--method unpair"*) cat "$FAKE_ADB_DIR/unpair" ;;
      *) echo "Result: Bundle[{result=unknown_method}]" ;;
    esac ;;
  "shell am start") cat "$FAKE_ADB_DIR/am" ;;
  "forward "*) exit "$(cat "$FAKE_ADB_DIR/forward-rc")" ;;
  *) echo "fake adb: unexpected call $*" >&2; exit 3 ;;
esac
FAKE
chmod +x "$work/bin/adb"
export PATH="$work/bin:$PATH"
unset ANDROID_SERIAL
export PHONEAGENT_CONFIG_DIR="$work/config"

failures=0
fail() {
  echo "FAIL $case_name: $*"
  failures=$((failures + 1))
}

sha256() {
  if command -v sha256sum > /dev/null 2>&1; then sha256sum; else shasum -a 256; fi
}

bundle() { echo "Result: Bundle[{$*}]"; }
LISTENING="$(bundle "port=8765, state=listening, serving=true, enabled=true, paired=true")"
UNPAIRED="$(bundle "state=unpaired, enabled=true, paired=false, port=8765, serving=true")"
OFF="$(bundle "enabled=false, port=8765, serving=false, paired=false, state=off")"
STARTING="$(bundle "state=starting, enabled=true, serving=false, paired=true, port=8765")"
RESTARTING="$(bundle "state=starting, enabled=true, serving=true, paired=true, port=8765")"
token_file="$work/config/toolserver-dev.phoneagent-emulator-5554.token"

# run <name> <expected exit status> <args...>: runs the script against the fake phone set up by the
# variables statuses (one answer per line), devices, pair_reply, unpair_reply, am_reply, forward_rc.
run() {
  case_name="$1"
  local expected="$2"
  shift 2
  rm -f "$work/calls" "$work/status-count"
  touch "$work/calls"
  printf '%s\n' "${statuses:-$LISTENING}" > "$work/status"
  printf '%s\tdevice\n' ${devices:-emulator-5554} | sed '1i\
List of devices attached' > "$work/devices"
  echo "${pair_reply:-$(bundle result=ok)}" > "$work/pair"
  echo "${unpair_reply:-$(bundle result=ok)}" > "$work/unpair"
  echo "${am_reply:-Starting: Intent \{ cmp=dev.phoneagent/.app.MainActivity (has extras) \}}" > "$work/am"
  echo "${forward_rc:-0}" > "$work/forward-rc"
  output="$(bash "$script" "$@" 2>&1)"
  status=$?
  [ "$status" -eq "$expected" ] || fail "exit status $status, expected $expected: $output"
}

called() { grep -q -- "$1" "$work/calls"; }
no_device_calls() {
  [ ! -s "$work/calls" ] || fail "touched the device before rejecting the arguments: $(tr '\n' '|' < "$work/calls")"
}
not_called() {
  ! called "$1" || fail "called '$1': $(tr '\n' '|' < "$work/calls")"
}
kept_token() {
  kept=""
  [ ! -f "$token_file" ] || IFS= read -r kept < "$token_file"
}

# The token kept here is shown, but in no adb argument, and the phone got exactly its digest.
token_stays_here() {
  kept_token
  [[ "$kept" =~ ^[A-Za-z0-9_-]{43}$ ]] || fail "kept token '$kept' is not 43 base64url characters"
  ! grep -q -- "$kept" "$work/calls" || fail "the token appeared in an adb argument"
  [[ "$output" == *"Authorization: Bearer $kept"* ]] || fail "the token is not shown: $output"
}
paired_with() {
  local digest
  digest="$(printf '%s' "$1" | sha256 | cut -d ' ' -f 1)"
  called "--uri content://dev.phoneagent.toolserver --method pair --arg $digest" ||
    fail "pair did not carry the token's SHA-256: $(tr '\n' '|' < "$work/calls")"
}

# Arguments are rejected before any device side effect.
for bad in "--timeout 0" "--timeout 601" "--timeout 99999999999999999999" "--timeout ten" \
  "--package dev" "--package dev.phone;agent" "--rotate --remove" "--print-config --rotate" "--port 1"; do
  # shellcheck disable=SC2086 # word splitting of the flag and its value is intended
  run "rejects $bad" 1 -s emulator-5554 $bad
  no_device_calls
done

devices="emulator-5554 test-serial-1"
run "refuses to guess among several devices" 1
devices=""
[[ "$output" == *"several devices attached (emulator-5554 test-serial-1)"* ]] || fail "unexpected output: $output"
[ "$(cat "$work/calls")" = devices ] || fail "went on after listing the devices: $(tr '\n' '|' < "$work/calls")"

devices=" "
run "refuses when no device is attached" 1
devices=""
[[ "$output" == *"no device attached"* ]] || fail "unexpected output: $output"

# A first run: one device, not paired. It pairs a new token, waits, forwards and prints.
statuses="$UNPAIRED"$'\n'"$UNPAIRED"$'\n'"$LISTENING"
run "pairs, waits for the server and forwards its port" 0
statuses=""
grep -v '^devices$' "$work/calls" | grep -qv '^-s emulator-5554 ' && fail "a call without -s emulator-5554"
token_stays_here
first="$kept"
paired_with "$first"
called "forward tcp:8765 tcp:8765" || fail "no forward"
[[ "$output" == *"URL:    http://127.0.0.1:8765/mcp"* ]] || fail "no URL: $output"
[[ "$output" == *"\"url\": \"http://127.0.0.1:8765/mcp\", \"headers\": {\"Authorization\": \"Bearer $first\"}"* ]] ||
  fail "no client config: $output"
not_called "am start"
[ "$(find "$token_file" -perm 600)" = "$token_file" ] || fail "the token file is not 0600: $(ls -l "$token_file")"
[ "$(find "$work/config" -maxdepth 0 -perm 700)" = "$work/config" ] || fail "the token directory is not 0700"
[ "$(find "$work/config" -name '.token.*')" = "" ] || fail "a temporary token file was left"

# A second run on the paired phone keeps the token: no new pairing, so the server does not restart.
run "keeps the token of a paired phone" 0 -s emulator-5554
not_called "--method pair"
token_stays_here
[ "$kept" = "$first" ] || fail "the token changed"
called "forward tcp:8765 tcp:8765" || fail "no forward"

# --print-config prints the same and changes nothing.
run "prints the config again and changes nothing" 0 --print-config
token_stays_here
[ "$kept" = "$first" ] || fail "the token changed"
not_called "--method pair"
not_called "forward"
not_called "am start"

# --rotate pairs a new token and keeps it only once the phone has taken it.
pair_reply="$(bundle result=storage)"
run "a refused rotation leaves the old token" 1 --rotate
pair_reply=""
[[ "$output" == *"result: storage"* ]] || fail "the phone's result is not shown: $output"
kept_token
[ "$kept" = "$first" ] || fail "the old token was replaced"
[ "$(find "$work/config" -name '.token.*')" = "" ] || fail "a temporary token file was left"
not_called "forward"

run "rotates the token" 0 --rotate
token_stays_here
[ "$kept" != "$first" ] || fail "the token did not change"
paired_with "$kept"
[[ "$output" != *"$first"* ]] || fail "the old token was shown"

# A phone paired with a token not kept here is not paired over: that would stop it working.
rm -f "$token_file"
run "refuses to pair over a token not kept here" 1
[[ "$output" == *"--rotate"* ]] || fail "--rotate is not suggested: $output"
not_called "--method pair"
not_called "forward"
[ ! -f "$token_file" ] || fail "a token was kept"

# An unpaired phone takes the token already kept here, so the client configs keep working.
run "rotates when the phone is paired with a token not kept here" 0 --rotate
kept_token
first="$kept"
statuses="$UNPAIRED"$'\n'"$LISTENING"
run "pairs an unpaired phone with the token kept here" 0
statuses=""
kept_token
[ "$kept" = "$first" ] || fail "the token changed"
paired_with "$first"

# A refused first pairing keeps no token.
rm -f "$token_file"
statuses="$UNPAIRED"
pair_reply="$(bundle result=invalid_digest)"
run "a refused pairing keeps no token" 1
pair_reply=""
statuses=""
[[ "$output" == *"result: invalid_digest"* ]] || fail "the phone's result is not shown: $output"
[ ! -f "$token_file" ] || fail "a token was kept"
[ "$(find "$work/config" -name '.token.*')" = "" ] || fail "a temporary token file was left"

# The ToolServer is turned on only by the user: the script opens the Computer page and stops.
statuses="$OFF"
run "opens the Computer page when the server is off" 1
statuses=""
called "shell am start -n dev.phoneagent/dev.phoneagent.app.MainActivity --es dev.phoneagent.extra.PAGE computer" ||
  fail "did not open the Computer page: $(tr '\n' '|' < "$work/calls")"
[[ "$output" == *"turn it on"* ]] || fail "unexpected output: $output"
not_called "--method pair"
not_called "forward"

am_reply="Error: Activity class {dev.phoneagent/dev.phoneagent.app.MainActivity} does not exist."
statuses="$OFF"
run "reports a Computer page that does not open" 1
statuses=""
am_reply=""
[[ "$output" == *"could not open the app's Computer page: Error: Activity class"* ]] || fail "unexpected output: $output"

# On but its service not running: the Computer page starts it, once, and the script waits.
run "rotates the token to pair the phone again" 0 --rotate
statuses="$STARTING"$'\n'"$STARTING"$'\n'"$STARTING"$'\n'"$LISTENING"
run "starts a server that is on but not running" 0
statuses=""
[ "$(grep -c "am start" "$work/calls")" -eq 1 ] || fail "opened the Computer page other than once"
called "forward tcp:8765 tcp:8765" || fail "no forward"

# After a pairing a running service restarts its server by itself, however long that takes.
statuses="$UNPAIRED"$'\n'"$(for _ in 1 2 3 4 5 6 7 8 9 10; do echo "$RESTARTING"; done)"$'\n'"$LISTENING"
run "waits for a restart without opening the Computer page" 0 --rotate
statuses=""
not_called "am start"
called "forward tcp:8765 tcp:8765" || fail "no forward"
statuses="$LISTENING"$'\n'"$STARTING"$'\n'"$LISTENING"
run "opens the Computer page for a service that stopped after a pairing" 0 --rotate
statuses=""
[ "$(grep -c "am start" "$work/calls")" -eq 1 ] || fail "opened the Computer page other than once"

statuses="$STARTING"
run "gives up on a server that does not start" 1 --timeout 1
statuses=""
[[ "$output" == *"did not start within 1s (state: starting)"* ]] || fail "unexpected output: $output"
not_called "forward"

for state in port_taken settings_broken; do
  statuses="$(bundle "state=$state, enabled=true, paired=true, port=8765")"
  run "stops on $state" 1
  statuses=""
  not_called "forward"
done
statuses="$(bundle "state=settings_broken, enabled=false, paired=false, port=8765")"
run "stops on unreadable settings before anything else" 1
statuses=""
[[ "$output" == *"cannot read its ToolServer settings"* ]] || fail "unexpected output: $output"
not_called "--method pair"
not_called "am start"

statuses="$(bundle "state=listening, enabled=true, paired=true")"
run "stops without a port to forward" 1
statuses=""
[[ "$output" == *"no usable port"* ]] || fail "unexpected output: $output"
not_called "forward"

statuses="$(bundle "state=paused, enabled=true, paired=true, port=8765")"
run "forwards a paused server and says so" 0
statuses=""
[[ "$output" == *"paused"* ]] || fail "the pause is not mentioned: $output"
called "forward tcp:8765 tcp:8765" || fail "no forward"

forward_rc=1
run "reports a forward that fails" 1
forward_rc=""
[[ "$output" == *"could not forward port 8765"* ]] || fail "unexpected output: $output"

statuses="Error while accessing provider:dev.phoneagent.toolserver"
run "stops when the app does not answer" 1
statuses=""
[[ "$output" == *"does not answer the ToolServer's status"* ]] || fail "unexpected output: $output"

# --remove: unpair first; the token kept here goes only once the phone has dropped it.
unpair_reply="$(bundle result=storage)"
run "a refused unpairing keeps the token" 1 --remove
unpair_reply=""
[ -f "$token_file" ] || fail "the token was deleted"
not_called "forward"

run "removes the pairing, the forward and the token" 0 --remove
called "--method unpair" || fail "did not unpair"
called "forward --remove tcp:8765" || fail "did not remove the forward"
[ ! -f "$token_file" ] || fail "the token was kept"
[[ "$output" != *"Bearer"* ]] || fail "printed a token: $output"

run "has no token to print once removed" 1 --print-config
[[ "$output" == *"no token kept here"* ]] || fail "unexpected output: $output"

# --package names the provider, the activity's package and the token file; ANDROID_SERIAL the device.
statuses="$UNPAIRED"$'\n'"$LISTENING"
devices="emulator-5554 test-serial-1"
ANDROID_SERIAL=192.168.1.5:5555 run "uses the package and ANDROID_SERIAL it is given" 0 --package org.example.agent
devices=""
statuses=""
not_called "^devices$"
called "^-s 192.168.1.5:5555 shell content call --uri content://org.example.agent.toolserver --method pair" ||
  fail "did not pair org.example.agent on 192.168.1.5:5555: $(tr '\n' '|' < "$work/calls")"
[ -f "$work/config/toolserver-org.example.agent-192.168.1.5_5555.token" ] ||
  fail "no token kept for the package and serial: $(ls "$work/config")"

if [ "$failures" -eq 0 ]; then
  echo "toolserver-test: all cases passed"
else
  echo "toolserver-test: $failures failure(s)"
  exit 1
fi
