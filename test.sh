#!/usr/bin/env bash
# 編譯並跑全套測試。找得到 JavaFX 21 時連 GUI 一起編譯驗證；
# 找不到時只編譯零依賴部分（common/server/NetworkClient/測試）並明示略過 GUI 編譯，
# 測試本身不啟動 GUI，兩種情況都完整執行。
set -euo pipefail
cd "$(dirname "$0")"
JAVAC="${JAVAC:-javac}"
JAVA="${JAVA:-java}"
# shellcheck source=scripts/javafx-env.sh
. scripts/javafx-env.sh
mkdir -p out
if [ -n "$JAVAFX_CP" ]; then
    # shellcheck disable=SC2046
    "$JAVAC" -encoding UTF-8 -cp "$JAVAFX_CP" -d out $(find src -name "*.java")
    cp -r src/main/resources/. out/
else
    echo "warning: JavaFX 21 not found; GUI compile skipped (tests still run in full)" >&2
    # shellcheck disable=SC2046
    "$JAVAC" -encoding UTF-8 -d out $(find src -name "*.java" \
        ! -name "WarRoomApp.java" ! -name "PriceChartView.java")
fi
"$JAVA" -Xmx1G -Djava.net.preferIPv4Stack=true -cp out com.idolmarketmaker.TestMain
