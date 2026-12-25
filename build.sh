#!/usr/bin/env bash
# 編譯全部主程式（含 JavaFX GUI）至 out/。GUI 需要 JavaFX 21：
# 設定 JAVAFX_HOME（OpenJFX SDK 目錄）或 JAVAFX_LIB（jars 目錄），
# 或將 jars 放 lib/javafx/，或改用 Maven（mvn compile / mvn javafx:run）。
set -euo pipefail
cd "$(dirname "$0")"
JAVAC="${JAVAC:-javac}"
# shellcheck source=scripts/javafx-env.sh
. scripts/javafx-env.sh
if [ -z "$JAVAFX_CP" ]; then
    echo "error: JavaFX 21 jars not found." >&2
    echo "  Download OpenJFX SDK 21 and set JAVAFX_HOME, or use Maven: mvn compile" >&2
    echo "  (server/benchmark/tests are zero-dependency: ./test.sh works without JavaFX)" >&2
    exit 1
fi
mkdir -p out
# shellcheck disable=SC2046
"$JAVAC" -encoding UTF-8 -cp "$JAVAFX_CP" -d out $(find src/main/java -name "*.java")
cp -r src/main/resources/. out/
echo "build OK -> out/ (JavaFX: $JAVAFX_DIR)"
