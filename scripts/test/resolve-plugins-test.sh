#!/usr/bin/env bash
# Tests scripts/ci/resolve-plugins.sh against a fake gradlew and a fake sleep; nothing leaves $work.
#
#   bash scripts/test/resolve-plugins-test.sh
#
# Exit status: 0 when every case passes; 1 otherwise (each failure is printed).
set -uo pipefail

script="$(cd "$(dirname "$0")/.." && pwd)/ci/resolve-plugins.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# The fake gradlew answers the n-th call from $work/answers/<n>: its first line is the exit status,
# the rest is the output, a line starting with ERR: going to stderr without that prefix, as Gradle
# prints a failure. It logs its arguments, one call per line, to $work/calls.
mkdir -p "$work/bin"
cat > "$work/gradlew" << 'EOF'
#!/usr/bin/env bash
echo "$*" >> "$FAKE_WORK/calls"
n="$(wc -l < "$FAKE_WORK/calls" | tr -d ' ')"
answer="$FAKE_WORK/answers/$n"
[ -f "$answer" ] || { echo "fake gradlew: no answer for call $n"; exit 99; }
tail -n +2 "$answer" | while IFS= read -r line; do
  if [[ "$line" == ERR:* ]]; then echo "${line#ERR:}" >&2; else echo "$line"; fi
done
exit "$(head -n 1 "$answer")"
EOF
# The fake sleep only logs how long it was asked to wait.
cat > "$work/bin/sleep" << 'EOF'
#!/usr/bin/env bash
echo "$*" >> "$FAKE_WORK/sleeps"
EOF
chmod +x "$work/gradlew" "$work/bin/sleep"

failures=0
fail() {
  echo "FAIL $case_name: $*"
  failures=$((failures + 1))
}

# answer <n> <exit status> <output>: what the n-th call of the fake gradlew prints and returns.
answer() {
  printf '%s\n%s\n' "$2" "$3" > "$work/answers/$1"
}

# start <name>: forgets the answers and calls of the previous case.
start() {
  case_name="$1"
  rm -rf "$work/answers" "$work/calls" "$work/sleeps"
  mkdir "$work/answers"
  touch "$work/calls" "$work/sleeps"
}

# run [VAR=value...]: runs the script with the fake gradlew and sleep; sets $output and $status.
run() {
  output="$(env FAKE_WORK="$work" GRADLEW="$work/gradlew" PATH="$work/bin:$PATH" "$@" bash "$script" 2>&1)"
  status=$?
}

calls() { wc -l < "$work/calls" | tr -d ' '; }

unresolved='Plugin Repositories (could not resolve plugin artifact '\''a.b:a.b.gradle.plugin:1.0'\'')'

start "resolved at once"
answer 1 0 "BUILD SUCCESSFUL"
run
[ "$status" -eq 0 ] || fail "exit status $status: $output"
[ "$(calls)" -eq 1 ] || fail "$(calls) calls"
[ "$(cat "$work/calls")" = "help" ] || fail "ran gradlew $(cat "$work/calls")"
[ ! -s "$work/sleeps" ] || fail "slept $(cat "$work/sleeps")"

start "a plugin that could not be resolved twice is resolved on the third try, 30 s later each"
answer 1 1 "first try: $unresolved"
answer 2 1 "second try: $unresolved"
answer 3 0 "BUILD SUCCESSFUL"
run
[ "$status" -eq 0 ] || fail "exit status $status: $output"
[ "$(calls)" -eq 3 ] || fail "$(calls) calls"
[ "$(tr '\n' ' ' < "$work/sleeps")" = "30 30 " ] || fail "slept $(cat "$work/sleeps")"
[[ "$output" == *"first try: $unresolved"* && "$output" == *"second try: $unresolved"* ]] ||
  fail "the failed tries are not in the log: $output"

start "the wait comes from RESOLVE_PLUGINS_RETRY_SECONDS"
answer 1 1 "$unresolved"
answer 2 0 "BUILD SUCCESSFUL"
run RESOLVE_PLUGINS_RETRY_SECONDS=7
[ "$status" -eq 0 ] || fail "exit status $status: $output"
[ "$(cat "$work/sleeps")" = "7" ] || fail "slept $(cat "$work/sleeps")"

start "a dependency that could not be resolved is tried again too"
answer 1 1 "> Could not resolve all files for configuration ':classpath'."
answer 2 0 "BUILD SUCCESSFUL"
run
[ "$status" -eq 0 ] || fail "exit status $status: $output"
[ "$(calls)" -eq 2 ] || fail "$(calls) calls"

start "a failure printed on stderr is read too"
answer 1 1 "ERR:$unresolved"
answer 2 0 "BUILD SUCCESSFUL"
run
[ "$status" -eq 0 ] || fail "exit status $status: $output"
[ "$(calls)" -eq 2 ] || fail "$(calls) calls"
[[ "$output" == *"$unresolved"* ]] || fail "the failed try is not in the log: $output"

start "three tries that could not resolve fail, with the whole last output in the log"
answer 1 1 "first try: $unresolved"
answer 2 1 "second try: $unresolved"
answer 3 1 "$(printf 'third try: %s\nthe rest of the third output' "$unresolved")"
run
[ "$status" -ne 0 ] || fail "exit status 0: $output"
[ "$(calls)" -eq 3 ] || fail "$(calls) calls"
[ "$(tr '\n' ' ' < "$work/sleeps")" = "30 30 " ] || fail "slept $(cat "$work/sleeps")"
[[ "$output" == *"third try: $unresolved"$'\n'"the rest of the third output"* ]] ||
  fail "the last output is not in the log whole: $output"
[[ "$output" == *"::error::"* ]] || fail "no ::error:: line: $output"

start "another failure fails at once, with its exit status and output"
answer 1 3 "> Dependency verification failed for configuration ':classpath'"
run
[ "$status" -eq 3 ] || fail "exit status $status, expected 3: $output"
[ "$(calls)" -eq 1 ] || fail "$(calls) calls"
[ ! -s "$work/sleeps" ] || fail "slept $(cat "$work/sleeps")"
[[ "$output" == *"Dependency verification failed"* ]] || fail "the output is not in the log: $output"

start "a failure that is not a resolution after one that is fails at once"
answer 1 1 "$unresolved"
answer 2 1 "e: build-logic/src/main/kotlin/A.kt:1:1 Unresolved reference 'x'."
run
[ "$status" -ne 0 ] || fail "exit status 0: $output"
[ "$(calls)" -eq 2 ] || fail "$(calls) calls"
[ "$(cat "$work/sleeps")" = "30" ] || fail "slept $(cat "$work/sleeps")"

if [ "$failures" -ne 0 ]; then
  echo "$failures case(s) failed"
  exit 1
fi
echo "all cases passed"
