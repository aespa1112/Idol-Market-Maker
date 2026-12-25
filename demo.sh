#!/usr/bin/env bash
# 一鍵本機 Demo：啟動 MarketServer + 2~3 個 WarRoomApp 客戶端。
# 用法：./demo.sh [--port=8888] [--clients=3] [--ai=varied] [--dry-run]
# 結束（Ctrl-C）時清理所有子程序。需先 ./build.sh（GUI 需 JavaFX）。
set -euo pipefail
cd "$(dirname "$0")"
PORT=8888
CLIENTS=3
AI_ARGS=()
DRY_RUN=0
for arg in "$@"; do
  case "$arg" in
    --port=*) PORT="${arg#--port=}" ;;
    --clients=*) CLIENTS="${arg#--clients=}" ;;
    --ai=varied) AI_ARGS=(--ai=varied) ;;
    --ai=baseline) AI_ARGS=(--ai=baseline) ;;
    --dry-run) DRY_RUN=1 ;;
    *) echo "未知參數: $arg" >&2; exit 2 ;;
  esac
done
if [ "$CLIENTS" -lt 1 ] || [ "$CLIENTS" -gt 11 ]; then
  echo "--clients 須為 1..11" >&2; exit 2
fi
# shellcheck source=scripts/javafx-env.sh
. scripts/javafx-env.sh
if [ -z "$JAVAFX_CP" ] || [ ! -d "$JAVAFX_DIR" ]; then
  echo "找不到 JavaFX 21：請設定 JAVAFX_HOME 或改用 Maven（見 README）" >&2
  exit 1
fi
if [ ! -d out ]; then
  echo "尚未編譯，先執行 ./build.sh" >&2
  ./build.sh
fi
NAMES=(社長A 社長B 社長C 社長D 社長E 社長F 社長G 社長H 社長I 社長J 社長K)
echo "[demo] server port=$PORT clients=$CLIENTS ai=${AI_ARGS[*]:-baseline}"
if [ "$DRY_RUN" -eq 1 ]; then
  echo "[demo] dry-run：java -Xmx1G -cp out com.idolmarketmaker.server.MarketServer --port=$PORT ${AI_ARGS[*]}"
  for ((i = 0; i < CLIENTS; i++)); do
    echo "[demo] dry-run client $i: --host=127.0.0.1 --port=$PORT --name=${NAMES[$i]} --join=$i"
  done
  exit 0
fi
PIDS=()
cleanup() {
  echo "[demo] 清理子程序…"
  for pid in "${PIDS[@]:-}"; do
    kill "$pid" 2>/dev/null || true
  done
}
trap cleanup EXIT INT TERM
java -Xmx1G -cp out com.idolmarketmaker.server.MarketServer \
  --port="$PORT" "${AI_ARGS[@]}" &
PIDS+=($!)
sleep 1
for ((i = 0; i < CLIENTS; i++)); do
  java --module-path "$JAVAFX_DIR" --add-modules javafx.controls \
    -cp out com.idolmarketmaker.client.WarRoomApp \
    --host=127.0.0.1 --port="$PORT" --name="${NAMES[$i]}" --join="$i" &
  PIDS+=($!)
  sleep 0.5
done
echo "[demo] 已啟動；Ctrl-C 結束並清理。"
wait
