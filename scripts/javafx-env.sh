# 尋找 JavaFX 21 jars，供 build.sh / test.sh / run-client.sh 共用（source 使用）。
# 搜尋順序：$JAVAFX_HOME/lib、$JAVAFX_LIB、./lib/javafx、/usr/share/java（Debian openjfx）、
# ~/.m2 的 org.openjfx 21.0.6。找到時設定 JAVAFX_DIR 與 JAVAFX_CP，否則兩者為空。
# shellcheck shell=bash

JAVAFX_DIR=""
JAVAFX_CP=""

_idol_fx_try_dir() {
    local dir="$1"
    [ -n "$dir" ] && [ -d "$dir" ] || return 1
    local controls
    controls=$(ls "$dir"/javafx.controls.jar "$dir"/javafx-controls.jar \
        "$dir"/javafx-controls-*.jar 2>/dev/null | head -n 1)
    [ -n "$controls" ] || return 1
    JAVAFX_DIR="$dir"
    JAVAFX_CP=$(ls "$dir"/javafx.base.jar "$dir"/javafx-base*.jar \
        "$dir"/javafx.graphics.jar "$dir"/javafx-graphics*.jar \
        "$dir"/javafx.controls.jar "$dir"/javafx-controls*.jar 2>/dev/null \
        | paste -sd: -)
    [ -n "$JAVAFX_CP" ]
}

_idol_fx_try_dir "${JAVAFX_HOME:+$JAVAFX_HOME/lib}" \
    || _idol_fx_try_dir "${JAVAFX_LIB:-}" \
    || _idol_fx_try_dir "lib/javafx" \
    || _idol_fx_try_dir "/usr/share/java" \
    || {
        # Maven 本機庫：三個 artifact 各自目錄，組 classpath（compile 用）
        _m2="$HOME/.m2/repository/org/openjfx"
        if [ -d "$_m2/javafx-controls/21.0.6" ]; then
            JAVAFX_CP=$(ls "$_m2"/javafx-base/21.0.6/javafx-base-21.0.6.jar \
                "$_m2"/javafx-graphics/21.0.6/javafx-graphics-21.0.6.jar \
                "$_m2"/javafx-controls/21.0.6/javafx-controls-21.0.6.jar 2>/dev/null \
                | paste -sd: -)
            JAVAFX_DIR="$_m2"
        fi
    }
