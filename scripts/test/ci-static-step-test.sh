#!/usr/bin/env bash
# Tests the run block of the static job's Gradle step in .github/workflows/ci.yml (the step whose
# name starts with "Format, detekt") against a fake gradlew, with the real
# scripts/ci/detekt-compiler-errors.sh; nothing leaves $work.
#
#   bash scripts/test/ci-static-step-test.sh
#
# The block runs as GitHub runs a step without a shell: key, `bash -e` (no pipefail). Each case
# sets how the fake gradlew ends and what it prints, and whether the log can be written ($RUNNER_TEMP
# missing makes tee fail), and checks the step's exit status: Gradle's when Gradle failed, else
# tee's when tee failed, else the script's.
#
# Exit status: 0 when every case passes; 1 otherwise (each failure is printed).
set -uo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# The block: the lines after `run: |` of the step, without their indentation.
awk '
  /^      - name: Format, detekt/ { step = 1; next }
  step && /^        run: \|$/ { block = 1; next }
  block && /^          / { print substr($0, 11); next }
  block && /^$/ { print ""; next }
  block { exit }
' "$root/.github/workflows/ci.yml" > "$work/step.sh"
if ! grep -q 'gradlew' "$work/step.sh"; then
  echo "FAIL the static Gradle step's run block was not found in ci.yml"
  exit 1
fi

mkdir -p "$work/repo/scripts/ci" "$work/temp"
cp "$root/scripts/ci/detekt-compiler-errors.sh" "$work/repo/scripts/ci/"
# The fake gradlew logs its arguments to $work/args, prints the task headers of $FAKE_OUTPUT
# (clean: every detekt task analyzed; errors: one met compiler errors; cached: one from the build
# cache), and exits with $FAKE_STATUS.
cat > "$work/repo/gradlew" << 'EOF'
#!/usr/bin/env bash
printf '%s\n' "$@" > "$FAKE_WORK/args"
echo "> Task :core:compileKotlin"
case "$FAKE_OUTPUT" in
  clean) echo "> Task :core:detektMain" ;;
  errors)
    echo "> Task :core:detektMain"
    echo "There were 2 compiler errors found during analysis. This affects accuracy of reporting." >&2
    ;;
  cached) echo "> Task :core:detektMain FROM-CACHE" ;;
esac
echo "> Task :app:lintDebug"
exit "$FAKE_STATUS"
EOF
chmod +x "$work/repo/gradlew"

failures=0
fail() {
  echo "FAIL $case_name: $*"
  failures=$((failures + 1))
}

# step <name> <gradle status> <output> <log writable: yes|no> <expected step status>
step() {
  case_name="$1"
  local temp="$work/temp"
  [ "$4" = yes ] || temp="$work/no-such-dir"
  rm -f "$work/args" "$work/temp/static-gradle.log"
  output="$(cd "$work/repo" && env FAKE_WORK="$work" FAKE_STATUS="$2" FAKE_OUTPUT="$3" RUNNER_TEMP="$temp" \
    bash -e "$work/step.sh" 2>&1)"
  status=$?
  [ "$status" -eq "$5" ] || fail "exit status $status, expected $5: $output"
}

has() {
  [[ "$output" == *"$1"* ]] || fail "no '$1' in the output: $output"
}

step "Gradle and the script succeed" 0 clean yes 0
has "> Task :core:detektMain"
has "no detekt task met compiler errors"
[ -s "$work/temp/static-gradle.log" ] || fail "no log written"

step "compiler errors fail the step with the script's status" 0 errors yes 1
has "::error:::core:detektMain: There were 2 compiler errors"

step "a detekt task from the build cache fails the step with the script's status" 0 cached yes 3
has "::error:::core:detektMain did not analyze in this run (FROM-CACHE)"

step "a failed Gradle gives its status" 3 clean yes 3

step "a failed Gradle gives its status over the script's" 3 errors yes 3
has "::error:::core:detektMain: There were 2 compiler errors"

step "a failed Gradle gives its status over tee's when the log cannot be written" 3 clean no 3
has "> Task :core:detektMain"

step "a log that cannot be written fails the step with tee's status" 0 clean no 1
has "> Task :core:detektMain"
has "cannot be read"

case_name="Gradle is asked for every detekt analysis afresh, on the plain console"
step "$case_name" 0 clean yes 0
args="$(cat "$work/args" 2> /dev/null)"
for arg in -Pphoneagent.ci.freshDetekt=true --console=plain detektMain detektTest detektTestFixtures \
  verifyDetektCanary; do
  grep -qxe "$arg" <<< "$args" || fail "gradlew was not given $arg: $args"
done

if [ "$failures" -ne 0 ]; then
  echo "$failures case(s) failed"
  exit 1
fi
echo "all cases passed"
