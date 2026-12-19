#!/usr/bin/env bash
# Paint.NET 风格 UI 预览版启动脚本
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-/c/Program Files/Java/jdk-17}"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$(dirname "$0")/.."

JFX_LIB=".test/build/editor-bundle/lib"
JFX_MODS="$(cygpath -w "$JFX_LIB/javafx-base-17.0.13-win.jar");$(cygpath -w "$JFX_LIB/javafx-controls-17.0.13-win.jar");$(cygpath -w "$JFX_LIB/javafx-graphics-17.0.13-win.jar")"
OTHER_CP="$(cygpath -w /tmp/test_compile);$(cygpath -w /tmp/core_classes);$(cygpath -w "$JFX_LIB/gson-2.10.1.jar")"

exec java \
    --module-path "$JFX_MODS" \
    --add-modules javafx.base,javafx.controls,javafx.graphics \
    -cp "$OTHER_CP" \
    com.viewmyui.editor.EditorApp "$@"
