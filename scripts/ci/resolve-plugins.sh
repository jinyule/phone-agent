#!/usr/bin/env bash
# Configures the build once (`gradlew help`), which resolves every plugin it applies, before a CI
# job runs its own Gradle command. Run in the clone by .github/actions/setup-build; tested by
# scripts/test/resolve-plugins-test.sh.
#
# A plugin whose marker a repository failed to serve fails the build as "could not resolve plugin
# artifact", without the cause; an outage of Maven Central longer than Gradle's own retries
# (gradle.properties) does that. Such a failure, or any other "could not resolve", is tried again
# after $RESOLVE_PLUGINS_RETRY_SECONDS (default 30), three tries in all. Any other failure is not
# tried again: dependency verification, a compile error in build-logic, a broken script.
#
# Every failed try prints Gradle's whole output. GRADLEW (default ./gradlew) is for the test.
#
# Exit status: 0 once a try succeeds; Gradle's status when a try fails another way; 1 with a
# GitHub ::error:: line when the third try could not resolve either.
set -uo pipefail

gradlew="${GRADLEW:-./gradlew}"
wait_seconds="${RESOLVE_PLUGINS_RETRY_SECONDS:-30}"
tries=3

for try in $(seq 1 "$tries"); do
  output="$("$gradlew" help 2>&1)"
  status=$?
  if [[ "$status" -eq 0 ]]; then exit 0; fi
  echo "gradlew help failed (try $try of $tries, exit status $status); its output:"
  printf '%s\n' "$output"
  if ! grep -qi 'could not resolve' <<< "$output"; then exit "$status"; fi
  if [[ "$try" -lt "$tries" ]]; then
    echo "it could not resolve something; trying again in $wait_seconds s"
    sleep "$wait_seconds"
  fi
done
echo "::error::gradlew help could not resolve the build's plugins or dependencies in $tries tries"
exit 1
