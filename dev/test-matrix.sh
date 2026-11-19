#!/usr/bin/env bash
# Local JDK test matrix (instead of a GitHub Actions matrix).
#
# usage: dev/test-matrix.sh [-j 8,17,21,25] [gradle test args...]
#   dev/test-matrix.sh                         # jvm module tests on 8, 17, 21, 25
#   dev/test-matrix.sh -j 8,25                 # only Java 8 and 25
#   dev/test-matrix.sh -j 21 --tests '*Graph*' # custom test filter
#
# JDK locations: JDK8_HOME, JDK17_HOME, JDK21_HOME, JDK25_HOME (default /data/lib/jdkN).
# Gradle itself needs Java 17+, so the Java 8 run compiles with JDK 21 (-Ptarget=8)
# and only executes the tests on JDK 8 (-PtestJavaHome).
# Logs and test reports: build/test-matrix/
set -uo pipefail

cd "$(dirname "$0")/.."

versions="8,17,21,25"
if [[ "${1:-}" == "-j" ]]; then
  versions="${2:?missing value for -j}"
  shift 2
fi
args=("$@")
if [[ ${#args[@]} -eq 0 ]]; then
  args=(--tests 'com.github.harbby.gadtry.jvm.*')
fi

jdk_home() {
  case "$1" in
    8) echo "${JDK8_HOME:-/data/lib/jdk8}" ;;
    17) echo "${JDK17_HOME:-/data/lib/jdk17}" ;;
    21) echo "${JDK21_HOME:-/data/lib/jdk21}" ;;
    25) echo "${JDK25_HOME:-/data/lib/jdk25}" ;;
    *) return 1 ;;
  esac
}

sum_attr() {
  grep -ho " $2=\"[0-9]*\"" "$1"/TEST-*.xml 2>/dev/null | grep -o '[0-9][0-9]*' | awk '{s += $1} END {print s + 0}'
}

out=build/test-matrix
rm -rf "$out"
mkdir -p "$out"
summary=()
status=0

IFS=',' read -ra list <<< "$versions"
for v in "${list[@]}"; do
  if ! home=$(jdk_home "$v"); then
    echo "unsupported java version: $v (supported: 8,17,21,25)" >&2
    exit 2
  fi
  if [[ "$v" == 8 ]]; then
    gradle_home=$(jdk_home 21)
    props=(-Pjdk=java21 -Ptarget=8 "-PtestJavaHome=$home")
  else
    gradle_home=$home
    props=("-Pjdk=java$v")
  fi
  if [[ ! -x "$home/bin/java" || ! -x "$gradle_home/bin/java" ]]; then
    summary+=("$(printf 'java%-3s SKIP  jdk not found: %s' "$v" "$home")")
    continue
  fi

  echo "==> java$v ($home)"
  start=$SECONDS
  rm -rf build/test-results/test
  JAVA_HOME="$gradle_home" ./gradlew -q "${props[@]}" test "${args[@]}" > "$out/java$v.log" 2>&1
  rc=$?
  cost=$((SECONDS - start))
  results="$out/java$v"
  cp -r build/test-results/test "$results" 2>/dev/null || mkdir -p "$results"

  tests=$(sum_attr "$results" tests)
  skipped=$(sum_attr "$results" skipped)
  failed=$(( $(sum_attr "$results" failures) + $(sum_attr "$results" errors) ))
  if [[ $rc -eq 0 && $tests -gt 0 ]]; then
    result=PASS
  else
    result=FAIL
    status=1
  fi
  summary+=("$(printf 'java%-3s %-5s tests=%-4s failed=%-3s skipped=%-3s %ss  log=%s' \
    "$v" "$result" "$tests" "$failed" "$skipped" "$cost" "$out/java$v.log")")
  if [[ $result == FAIL ]]; then
    grep -l '<failure\|<error' "$results"/TEST-*.xml 2>/dev/null | sed 's/^/    failed: /'
  fi
done

echo
echo "===== test matrix: ${args[*]}"
printf '%s\n' "${summary[@]}"
exit $status
