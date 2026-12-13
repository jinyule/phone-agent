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
has "no detekt task met compiler errors, and each analyzed in this run"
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

not_run_hint="the run is to pass -Pphoneagent.ci.freshDetekt=true"

check "an analysis taken from the build cache fails, named" 3 "> Task :core:detektMain FROM-CACHE
> Task :eval:detektMain
"
has "::error:::core:detektMain did not analyze in this run (FROM-CACHE)"
has "$not_run_hint"
has "1 detekt task(s) did not analyze in this run"
lacks ":eval:detektMain did not"

check "an analysis left up to date fails, named, also the canary and test fixtures" 3 "> Task :core:detektMain UP-TO-DATE
> Task :core:detektTest UP-TO-DATE
> Task :core:detektTestFixtures UP-TO-DATE
> Task :detektCanary UP-TO-DATE
> Task :privileged:detektDebug
> Task :privileged:detektCanary UP-TO-DATE
"
has "::error:::core:detektMain did not analyze in this run (UP-TO-DATE)"
has "::error:::core:detektTest did not analyze in this run (UP-TO-DATE)"
has "::error:::core:detektTestFixtures did not analyze in this run (UP-TO-DATE)"
has "::error:::detektCanary did not analyze in this run (UP-TO-DATE)"
has "::error:::privileged:detektCanary did not analyze in this run (UP-TO-DATE)"
has "5 detekt task(s) did not analyze in this run"

check "an Android module's detektMain and detektTest up to date stand for its variant tasks, which pass" 0 "> Task :app:detektDebug
> Task :app:detektRelease
> Task :app:detektMain UP-TO-DATE
> Task :app:detektDebugUnitTest
> Task :app:detektTest UP-TO-DATE
> Task :privileged:detektDebug
> Task :privileged:detektDebugAndroidTest NO-SOURCE
> Task :privileged:detektDebugUnitTest
> Task :privileged:detektTest UP-TO-DATE
"
has "each analyzed in this run"
lacks "::error::"

check "a run where every detekt task is up to date names the variant tasks, not what stands for them" 3 "> Task :core:detektMain UP-TO-DATE
> Task :app:detektDebug UP-TO-DATE
> Task :app:detektRelease UP-TO-DATE
> Task :app:detektMain UP-TO-DATE
> Task :app:detektDebugUnitTest UP-TO-DATE
> Task :app:detektTest UP-TO-DATE
"
has "::error:::core:detektMain did not"
has "::error:::app:detektDebug did not"
has "::error:::app:detektRelease did not"
has "::error:::app:detektDebugUnitTest did not"
lacks ":app:detektMain did not"
lacks ":app:detektTest did not"
has "4 detekt task(s) did not analyze in this run"

check "another module's variant tasks, the canary or test fixtures do not make a detektMain stand for them" 3 "> Task :core:detektMain UP-TO-DATE
> Task :core:detektTestFixtures
> Task :core:detektCanary
> Task :app:detektDebug
"
has "::error:::core:detektMain did not analyze in this run (UP-TO-DATE)"

check "a detektMain from the build cache fails even beside variant tasks" 3 "> Task :app:detektDebug
> Task :app:detektMain FROM-CACHE
"
has "::error:::app:detektMain did not analyze in this run (FROM-CACHE)"

check "a skipped analysis fails, named" 3 "> Task :app:detektDebug SKIPPED
> Task :app:detektRelease
"
has "::error:::app:detektDebug did not analyze in this run (SKIPPED)"

check "an outcome Gradle may add later counts as not analyzed" 3 "> Task :core:detektMain A NEW OUTCOME
"
has "::error:::core:detektMain did not analyze in this run (A NEW OUTCOME)"

check "a failed analysis did analyze: only its compiler errors count" 0 "> Task :core:detektMain FAILED
"
lacks "::error::"

check "a JVM module's other source set does not make its detektMain stand for it" 3 "> Task :core:detektIntegrationTest
> Task :core:detektMain UP-TO-DATE
"
has "::error:::core:detektMain did not analyze in this run (UP-TO-DATE)"

check "a baseline task does not make a detektMain stand for it" 3 "> Task :core:detektBaselineMain
> Task :core:detektMain UP-TO-DATE
"
has "::error:::core:detektMain did not analyze in this run (UP-TO-DATE)"

check "unit test variants alone do not make a detektTest stand for them" 3 "> Task :privileged:detektDebugUnitTest
> Task :privileged:detektTest UP-TO-DATE
"
has "::error:::privileged:detektTest did not analyze in this run (UP-TO-DATE)"

check "detektRelease alone makes detektMain stand for the variant tasks" 0 "> Task :app:detektRelease
> Task :app:detektMain UP-TO-DATE
"
lacks "::error::"

check "a task without sources to analyze passes" 0 "> Task :core:detektMain
> Task :privileged:detektDebugAndroidTest NO-SOURCE
> Task :detekt NO-SOURCE
"
lacks "::error::"

check "compiler errors beside an analysis not run fail as compiler errors, both named" 1 "> Task :core:detektMain
$(summary 2)
> Task :eval:detektMain UP-TO-DATE
"
has "::error:::core:detektMain: $(summary 2)"
has "::error:::eval:detektMain did not analyze in this run (UP-TO-DATE)"

check "other tasks up to date or from the cache pass" 0 "> Task :core:compileKotlin UP-TO-DATE
> Task :app:lintDebug FROM-CACHE
> Task :spotlessKotlin UP-TO-DATE
> Task :core:detektMain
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
