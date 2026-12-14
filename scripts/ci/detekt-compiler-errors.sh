#!/usr/bin/env bash
# Fails when a detekt task of a Gradle run said its analysis met compiler errors. Run by the static
# job of .github/workflows/ci.yml on the output of its Gradle command; tested by
# scripts/test/detekt-compiler-errors-test.sh.
#
#   bash scripts/ci/detekt-compiler-errors.sh <log>
#
# <log> is what Gradle printed with --console=plain, stdout and stderr together. detekt does not fail
# on compiler errors in its analysis: it prints one line and goes on with a partial analysis, and
# Gradle succeeds. That line is matched whole, as detekt 2.0.0-alpha.6 prints it:
#   There were <N> compiler errors found during analysis. This affects accuracy of reporting.
# with N of 1 or more; Kotlin's own warnings and errors (`w:`, `e:`) and the findings of detekt's
# rules are not looked at. Another detekt version may word it otherwise and this would pass
# silently: check the wording again on each detekt upgrade (engineering-baseline §2).
#
# Each line found is printed as a GitHub ::error:: line with the task it belongs to: the last
# `> Task :…` header before it (Gradle repeats the header when the output of parallel tasks
# interleaves).
#
# A detekt task whose header carries an outcome did not analyze in this run and printed nothing,
# whatever its analysis met: FROM-CACHE, UP-TO-DATE, SKIPPED, and any outcome a later Gradle adds.
# The run is to pass -Pphoneagent.ci.freshDetekt=true, with which every detekt analysis runs. Each
# such task is printed as an ::error:: line too. Not counted: NO-SOURCE (nothing to analyze), FAILED
# (it analyzed, and Gradle fails the run), and an UP-TO-DATE `detektMain` or `detektTest` of a module
# whose `detektDebug` or `detektRelease` is in the log: in an Android module those two only stand for
# the variant tasks, which are looked at themselves.
#
# Exit status: 0 when no detekt task said so and each analyzed in this run; 1 when one said so; 3
# when none said so but one did not analyze in this run; 2 when <log> cannot be read or names no
# detekt task (not a --console=plain log of a run with detekt in it).
set -uo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: $0 <log of a gradlew run with --console=plain>" >&2
  exit 2
fi
log="$1"
if [[ ! -f "$log" || ! -r "$log" ]]; then
  echo "::error::$log cannot be read" >&2
  exit 2
fi

summary='^There were ([1-9][0-9]*) compiler errors found during analysis\. This affects accuracy of reporting\.$'
header='^> Task (:[^ ]*)'
detekt_header='^> Task :([^ ]*:)?detekt[^ ]*( |$)'

# A task header with an outcome; outcomes after which the task did analyze, or had nothing to.
outcome='^> Task :[^ ]* (.+)$'
analyzed='^(NO-SOURCE|FAILED)$'
# The variant tasks of an Android module that its detektMain stands for.
android_variant='^detekt(Debug|Release)$'

task=""
detekt_tasks=() # Every detekt task the log names, once each.
not_run_tasks=() # "<task> <outcome>" of each detekt task that did not analyze in this run.
found=0
while IFS= read -r line || [[ -n "$line" ]]; do
  line="${line%$'\r'}"
  if [[ "$line" =~ $header ]]; then
    task="${BASH_REMATCH[1]}"
    if [[ "$line" =~ $detekt_header ]]; then
      if [[ " ${detekt_tasks[*]-} " != *" $task "* ]]; then detekt_tasks+=("$task"); fi
      if [[ "$line" =~ $outcome ]]; then
        result="${BASH_REMATCH[1]}"
        if [[ ! "$result" =~ $analyzed ]]; then not_run_tasks+=("$task $result"); fi
      fi
    fi
  elif [[ "$line" =~ $summary ]]; then
    echo "::error::${task:-(no task before it)}: $line"
    found=$((found + 1))
  fi
done < "$log"

# Whether <task> is the detektMain or detektTest of a module whose detektDebug or detektRelease the
# log names.
stands_for_variants() {
  local module="${1%:*}" name="${1##*:}" other
  [[ "$name" == detektMain || "$name" == detektTest ]] || return 1
  for other in "${detekt_tasks[@]}"; do
    if [[ "${other%:*}" == "$module" && "${other##*:}" =~ $android_variant ]]; then return 0; fi
  done
  return 1
}

if [[ "${#detekt_tasks[@]}" -eq 0 ]]; then
  echo "::error::$log names no detekt task: not the --console=plain output of a run with detekt in it" >&2
  exit 2
fi
not_run_count=0
for entry in "${not_run_tasks[@]+"${not_run_tasks[@]}"}"; do
  if [[ "${entry#* }" == UP-TO-DATE ]] && stands_for_variants "${entry%% *}"; then continue; fi
  echo "::error::${entry%% *} did not analyze in this run (${entry#* }), so its compiler errors would not show;" \
    "the run is to pass -Pphoneagent.ci.freshDetekt=true (engineering-baseline §2)"
  not_run_count=$((not_run_count + 1))
done
if [[ "$found" -ne 0 ]]; then
  echo "detekt analyzed with compiler errors in $found task(s); run the task with debug = true to see them" \
    "(engineering-baseline §2)"
  exit 1
fi
if [[ "$not_run_count" -ne 0 ]]; then
  echo "$not_run_count detekt task(s) did not analyze in this run"
  exit 3
fi
echo "no detekt task met compiler errors, and each analyzed in this run"
