#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
JAVAC="${JAVAC:-javac}"
mkdir -p out
# shellcheck disable=SC2046
"$JAVAC" -encoding UTF-8 -d out $(find src/main/java -name "*.java")
echo "build OK -> out/"
