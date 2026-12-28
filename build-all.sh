#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd)"
export ORT_DISABLE_TELEMETRY=1
for version in 1.21.1 26.1.2; do
    case "$version" in
        1.21.1) jdk="${JAVA21_HOME:-${JAVA_HOME:-}}"; fabric_task=:fabric:remapJar ;;
        26.1.2) jdk="${JAVA25_HOME:-${JAVA_HOME:-}}"; fabric_task=:fabric:jar ;;
    esac
    (
        cd "$root/versions/$version"
        if [[ -n "$jdk" ]]; then export JAVA_HOME="$jdk"; fi
        ./gradlew "$fabric_task" :neoforge:jar "$@"
    )
done
