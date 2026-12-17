#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
JAVAC="${JAVAC:-javac}"
JAVA="${JAVA:-java}"
mkdir -p out
# shellcheck disable=SC2046
"$JAVAC" -encoding UTF-8 -d out $(find src -name "*.java")
"$JAVA" -Xmx1G -Djava.net.preferIPv4Stack=true -cp out com.idolmarketmaker.TestMain
