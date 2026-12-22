#!/usr/bin/env zsh
#
# Запуск игры под RenderDoc.
#
# Module-path и classpath больше не захардкожены: они берутся из Gradle
# (runtimeClasspath), поэтому скрипт не ломается при смене версий зависимостей
# и при переносе проекта в другой каталог.
#
# Использование:
#   ./renderdoc.sh              # запустить игру под RenderDoc (F12 — захват кадра)
#   ./renderdoc.sh --opt-capture-callstacks --opt-api-validation
#                               # доп. опции renderdoccmd (см. renderdoccmd capture --help)
#   ./renderdoc.sh -- --packaged
#                               # аргументы после "--" уходят самой игре
#   DRY_RUN=1 ./renderdoc.sh    # только показать команду запуска
#
# Захваты складываются в tmp/renderdoc/, открывать через qrenderdoc:
#   qrenderdoc tmp/renderdoc

set -euo pipefail

PROJECT_DIR=${0:A:h}
cd "$PROJECT_DIR"

# Всё до "--" -> опции renderdoccmd, всё после -> аргументы игры.
RDOC_ARGS=()
GAME_ARGS=()
while (( $# )); do
    if [[ $1 == -- ]]; then
        shift
        GAME_ARGS=("$@")
        break
    fi
    RDOC_ARGS+=("$1")
    shift
done

CAPTURE_DIR=${CAPTURE_DIR:-$PROJECT_DIR/tmp/renderdoc}
mkdir -p "$CAPTURE_DIR"

# Шаблон имени захвата по умолчанию, если пользователь не передал свой -c.
has_capture_file=false
for arg in "${RDOC_ARGS[@]}"; do
    [[ $arg == -c || $arg == --capture-file || $arg == --capture-file=* ]] && has_capture_file=true
done
if [[ $has_capture_file == false ]]; then
    RDOC_ARGS+=(--capture-file "$CAPTURE_DIR/frame")
fi

JAVA_BIN=${JAVA_BIN:-}
if [[ -z $JAVA_BIN ]]; then
    if [[ -n ${JAVA_HOME:-} && -x $JAVA_HOME/bin/java ]]; then
        JAVA_BIN=${JAVA_HOME%/}/bin/java
    elif (( $+commands[java] )); then
        JAVA_BIN=${commands[java]}
    else
        JAVA_BIN=/usr/lib/jvm/default/bin/java
    fi
fi

# RenderDoc собран только с xlib/XCB (без Wayland). Если GLFW выберет
# Wayland-бэкенд, RenderDoc падает в eglCreatePlatformWindowSurface.
# Поэтому запускаем игру через X11 (XWayland): Window.java смотрит на
# XDG_SESSION_TYPE, а GLFW дополнительно не видит WAYLAND_DISPLAY.
if [[ -z "${DISPLAY:-}" ]]; then
    print -u2 "RenderDoc не поддерживает Wayland, а DISPLAY (X11/XWayland) не задан"
    exit 1
fi

# Собираем свежие классы и распакованные нативы (build/natives).
# stdout -> stderr, чтобы DRY_RUN печатал ровно одну строку команды.
./gradlew -q classes extractNatives >&2

# Временный init-скрипт Gradle: печатает пути runtimeClasspath.
INIT_DIR=$(mktemp -d)
INIT_SCRIPT=$INIT_DIR/init.gradle.kts
trap 'rm -rf "$INIT_DIR"' EXIT

cat > "$INIT_SCRIPT" <<'EOF'
gradle.rootProject {
    tasks.register("printRenderdocCp") {
        doLast {
            val cp = configurations.getByName("runtimeClasspath").files
            val (natives, modules) = cp.partition { it.name.contains("natives") }
            println("RDOC_MODULES=" + modules.joinToString(java.io.File.pathSeparator) { it.absolutePath })
            println("RDOC_NATIVES=" + natives.joinToString(java.io.File.pathSeparator) { it.absolutePath })
        }
    }
}
EOF

CP_OUT=$(./gradlew -q --init-script "$INIT_SCRIPT" printRenderdocCp)
MODULES=$(print -r -- "$CP_OUT" | sed -n 's/^RDOC_MODULES=//p')
NATIVES=$(print -r -- "$CP_OUT" | sed -n 's/^RDOC_NATIVES=//p')

if [[ -z "$MODULES" ]]; then
    print -u2 "Не удалось получить module path (runtimeClasspath) от Gradle"
    exit 1
fi
if [[ -z "$NATIVES" ]]; then
    print -u2 "Не удалось получить пути нативных библиотек от Gradle"
    exit 1
fi

MODULE_PATH="$PROJECT_DIR/build/classes/java/main:$MODULES"

CMD=(
    env -u WAYLAND_DISPLAY XDG_SESSION_TYPE=x11
    renderdoccmd capture
    --opt-hook-children --wait-for-exit --working-dir "$PROJECT_DIR"
    "${RDOC_ARGS[@]}"
    "$JAVA_BIN"
    --enable-native-access=org.lwjgl
    --enable-native-access=org.lwjgl.opengl
    --enable-native-access=core.main
    -XX:-OmitStackTraceInFastThrow
    --module-path "$MODULE_PATH"
    --patch-module "core.main=$PROJECT_DIR/build/resources/main"
    -Dfile.encoding=UTF-8
    -Duser.country=RU -Duser.language=ru -Duser.variant
    -Dorg.lwjgl.librarypath="$PROJECT_DIR/build/natives"
    -ea:core...
    -cp "$NATIVES"
    --module core.main/core.Main
    "${GAME_ARGS[@]}"
)

if [[ ${DRY_RUN:-0} != 0 ]]; then
    print -r -- "${(q)CMD[@]}"
    exit 0
fi

print -u2 "RenderDoc: захваты -> $CAPTURE_DIR (F12 в окне игры)"
rm -rf "$INIT_DIR"
trap - EXIT
exec "${CMD[@]}"
