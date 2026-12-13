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
# silently: check the wording again on each detekt upgrade (engineering-baseline §2). A task taken
# from the build cache prints nothing and is not checked.
#
# Each line found is printed as a GitHub ::error:: line with the task it belongs to: the last
# `> Task :…` header before it (Gradle repeats the header when the output of parallel tasks
# interleaves).
#
# Exit status: 0 when no detekt task said so; 1 when one did; 2 when <log> cannot be read or names
# no detekt task (not a --console=plain log of a run with detekt in it).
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

task=""
saw_detekt=0
found=0
while IFS= read -r line || [[ -n "$line" ]]; do
  line="${line%$'\r'}"
  if [[ "$line" =~ $header ]]; then
    task="${BASH_REMATCH[1]}"
    if [[ "$line" =~ $detekt_header ]]; then saw_detekt=1; fi
  elif [[ "$line" =~ $summary ]]; then
    echo "::error::${task:-(no task before it)}: $line"
    found=$((found + 1))
  fi
done < "$log"

if [[ "$saw_detekt" -eq 0 ]]; then
  echo "::error::$log names no detekt task: not the --console=plain output of a run with detekt in it" >&2
  exit 2
fi
if [[ "$found" -ne 0 ]]; then
  echo "detekt analyzed with compiler errors in $found task(s); run the task with debug = true to see them" \
    "(engineering-baseline §2)"
  exit 1
fi
echo "no detekt task met compiler errors"
