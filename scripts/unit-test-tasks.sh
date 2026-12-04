#!/usr/bin/env bash
# Prints the unit test tasks whose module has a test class matching a Gradle `--tests` filter, so
# `just test file` runs a watch test in :wear and never asks a module with no match, which Gradle fails.
set -euo pipefail

filter=${1:?usage: scripts/unit-test-tasks.sh FILTER}
# The class part of a method filter (`*Test.some method*`), matched with its own wildcards.
method_class=${filter%.*}
tasks=()

for module in app wear; do
  while IFS= read -r file; do
    class=${file#"$module"/src/test/java/}
    class=${class%.kt}
    class=${class//\//.}
    simple=${class##*.}
    # Unquoted on the right so the filter's `*` stays a wildcard: a class, a simple name, or a method of either.
    # shellcheck disable=SC2053
    if [[ $class == $filter || $simple == $filter || $class == $method_class || $simple == $method_class ]]; then
      tasks+=(":$module:testDevDebugUnitTest")
      break
    fi
  done < <(find "$module/src/test/java" -name '*.kt' 2>/dev/null)
done

if [[ ${#tasks[@]} -eq 0 ]]; then
  tasks=(":app:testDevDebugUnitTest")
fi
echo "${tasks[*]}"
