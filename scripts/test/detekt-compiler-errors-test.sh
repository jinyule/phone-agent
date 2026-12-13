#!/usr/bin/env bash
# Tests scripts/ci/detekt-compiler-errors.sh against made-up Gradle logs; nothing leaves $work.
#
#   bash scripts/test/detekt-compiler-errors-test.sh
#
# Exit status: 0 when every case passes; 1 otherwise (each failure is printed).
set -uo pipefail

script="$(cd "$(dirname "$0")/.." && pwd)/ci/detekt-compiler-errors.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

failures=0
fail() {
  echo "FAIL $case_name: $*"
  failures=$((failures + 1))
}

# check <name> <expected exit status> <log text>: runs the script on a log holding the text; sets
# $output (stdout and stderr) and $status.
check() {
  case_name="$1"
  local expected="$2"
  printf '%s' "$3" > "$work/log"
  output="$(bash "$script" "$work/log" 2>&1)"
  status=$?
  [ "$status" -eq "$expected" ] || fail "exit status $status, expected $expected: $output"
}

# has <text>: fails the case unless the output holds the text.
has() {
  [[ "$output" == *"$1"* ]] || fail "no '$1' in the output: $output"
}

# lacks <text>: fails the case if the output holds the text.
lacks() {
  [[ "$output" != *"$1"* ]] || fail "'$1' in the output: $output"
}

summary() {
  echo "There were $1 compiler errors found during analysis. This affects accuracy of reporting."
}
hint='Run detekt CLI with --debug or set `detekt { debug = true }` in Gradle to see the error messages.'

# A run as CI's static job prints it: tasks of several modules, findings of none.
clean='> Task :core:compileKotlin
> Task :core:detektMain
> Task :eval:detektMain
> Task :app:detektDebug
> Task :app:detektMain
> Task :verifyDetektCanary

BUILD SUCCESSFUL in 1m 2s
'

check "a run without compiler errors passes" 0 "$clean"
has "no detekt task met compiler errors"
lacks "::error::"

check "one compiler error fails, with the line and its task" 1 "> Task :core:compileKotlin
> Task :eval:detektMain
$(summary 1)
$hint
> Task :app:detektDebug

BUILD SUCCESSFUL in 1m 2s
"
has "::error:::eval:detektMain: $(summary 1)"
has "in 1 task(s)"
lacks ":app:detektDebug:"

check "every task that met compiler errors is named, each by the header before its line" 1 "> Task :core:detektMain
> Task :privileged:detektMain
> Task :core:detektMain
$(summary 16)
$hint
> Task :core:detektMain
> Task :eval:detektMain
$(summary 3)
> Task :app:detektDebug
$(summary 3)
> Task :app:detektDebug
"
has "::error:::core:detektMain: $(summary 16)"
has "::error:::eval:detektMain: $(summary 3)"
has "::error:::app:detektDebug: $(summary 3)"
has "in 3 task(s)"
lacks ":privileged:detektMain:"

check "a line before every task header is named as such" 1 "$(summary 2)
> Task :core:detektMain
"
has "::error::(no task before it): $(summary 2)"

check "a log written with CRLF line ends is read the same" 1 "$(printf '> Task :core:detektMain\r\n%s\r\n' "$(summary 4)")"
has "::error:::core:detektMain: $(summary 4)"

check "the last line without a line end is read" 1 "> Task :core:detektMain
$(summary 5)"
has "::error:::core:detektMain: $(summary 5)"

check "only Kotlin's errors and warnings, and findings of detekt's rules, pass" 0 "> Task :core:compileKotlin
e: file:///repo/core/src/main/kotlin/A.kt:3:5 Unresolved reference 'serializer'.
w: file:///repo/core/src/main/kotlin/A.kt:4:1 'x' is deprecated.
> Task :core:detektMain
e: There were 3 compiler errors found during analysis. This affects accuracy of reporting.
/repo/core/src/main/kotlin/A.kt:3:5: Unresolved reference 'serializer'. [UnresolvedReference]
> Task :detektCanary
/repo/config/detekt/canary/Canary.kt:1:1: There were 3 compiler errors found during analysis. [ForbiddenComment]
"
lacks "::error::"

check "a summary line with zero errors passes" 0 "> Task :core:detektMain
$(summary 0)
"
lacks "::error::"

check "a line that only starts or ends like the summary passes" 0 "> Task :core:detektMain
There were 3 compiler errors found during analysis.
There were 3 compiler errors found during analysis. This affects accuracy of reporting. Again.
  There were 3 compiler errors found during analysis. This affects accuracy of reporting.
There were 3 warnings found during analysis. This affects accuracy of reporting.
There were three compiler errors found during analysis. This affects accuracy of reporting.
"
lacks "::error::"

check "a log that names no detekt task fails as unread" 2 "> Task :core:compileKotlin
$(summary 3)

BUILD SUCCESSFUL in 1m 2s
"
has "names no detekt task"

check "a log of the rich console (no task headers) fails as unread" 2 "$(summary 3)
BUILD SUCCESSFUL in 1m 2s
"
has "names no detekt task"

case_name="a missing log fails as unread"
output="$(bash "$script" "$work/no-such-log" 2>&1)"
status=$?
[ "$status" -eq 2 ] || fail "exit status $status, expected 2: $output"
has "cannot be read"

case_name="no argument fails as a usage error"
output="$(bash "$script" 2>&1)"
status=$?
[ "$status" -eq 2 ] || fail "exit status $status, expected 2: $output"
has "usage:"

if [ "$failures" -ne 0 ]; then
  echo "$failures case(s) failed"
  exit 1
fi
echo "all cases passed"
