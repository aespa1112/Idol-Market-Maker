#!/usr/bin/env bash
# 啟動 JavaFX 戰情室。先 ./build.sh 編譯，再執行本腳本；
# 參數透傳給 WarRoomApp，如 ./run-client.sh --host=127.0.0.1 --join=3
set -euo pipefail
cd "$(dirname "$0")"
JAVA="${JAVA:-java}"
# shellcheck source=scripts/javafx-env.sh
. scripts/javafx-env.sh
if [ -z "$JAVAFX_CP" ] || [ ! -d "$JAVAFX_DIR" ]; then
    echo "error: JavaFX 21 jars not found; set JAVAFX_HOME or use: mvn javafx:run" >&2
    exit 1
fi
if [ ! -f out/com/idolmarketmaker/client/WarRoomApp.class ]; then
    echo "error: not built yet; run ./build.sh first" >&2
    exit 1
fi
# module-path 需要 jars 所在目錄；Maven 本機庫佈局（artifact 各自目錄）請改用 mvn javafx:run
exec "$JAVA" --module-path "$JAVAFX_DIR" --add-modules javafx.controls \
    -cp out com.idolmarketmaker.client.WarRoomApp "$@"
