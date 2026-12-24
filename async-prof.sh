#!/usr/bin/env bash
# Профилирование игры через async-profiler (asprof).
# Полная справка и примеры: ./async-prof.sh --help
set -euo pipefail

SCRIPT_DIR=$(cd -- "$(dirname -- "$0")" && pwd)
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/tmp/profiles}"
INTERVAL="${INTERVAL-5ms}"
WALL_INTERVAL="${WALL_INTERVAL-}"
ALLOC_BYTES="${ALLOC_BYTES-524288}"
JCMD_BIN="${JCMD:-$(command -v jcmd || true)}"

usage() {
    cat <<'EOF'
Профилирование игры через async-profiler (asprof).

Почему async-profiler, а не голый perf: на Linux cpu-событие async-profiler
использует те же perf_events, что и perf, но дополнительно умеет разворачивать
Java/JIT-стеки, аллокации, локи и wall-clock. Голый perf без JVM-символов
полезен в основном для kernel/native-расследований.

Usage: ./async-prof.sh [event] [duration_sec] [output] [extra asprof args...]
  event: cpu (default) | wall | alloc | nativemem | lock | itimer | ctimer |
         <любое событие asprof, напр. cycles / cache-misses> | list
  output: файл профиля; формат берётся из расширения (.html/.jfr/.collapsed/
          .flat/.traces/.tree), если в extra args не указан -o
  wall: по умолчанию добавляет --threads (если не задан -t/--ithread/--xthread)

Env:
  ASPROF=/path/to/asprof      явный путь к asprof
  PID=<pid>                   пропустить автопоиск процесса игры
  OUT_DIR=./tmp/profiles      каталог для файлов по умолчанию
  INTERVAL=5ms                интервал CPU/itimer-сэмплирования ("" = дефолт asprof)
  WALL_INTERVAL=""            интервал wall-сэмплирования ("" = дефолт asprof)
  ALLOC_BYTES=524288          интервал alloc-профилирования

Примеры:
  ./async-prof.sh                              # CPU flamegraph, 30s
  ./async-prof.sh cpu 20                       # CPU flamegraph, 20s
  ./async-prof.sh wall 20                      # стены/блокировки/ожидание GPU-команд на CPU
  ./async-prof.sh alloc 15 "" --alloc 65536 -o collapsed
  ./async-prof.sh alloc 15 ./tmp/alloc.collapsed
  ./async-prof.sh cpu 20 ./tmp/cpu.flat --total # плоский список тяжёлых методов
  ./async-prof.sh cpu 20 ./tmp/cpu.jfr         # JFR для JDK Mission Control
  ./async-prof.sh list                         # события, доступные у JVM
EOF
}

case "${1:-}" in
    -h|--help) usage; exit 0 ;;
esac

EVENT="${1:-cpu}"
DURATION="${2:-30}"
OUT=""
if (( $# >= 3 )); then
    if [[ "${3:-}" == "-" ]]; then
        echo "Вывод в stdout через '-' не поддерживается asprof; укажи путь к файлу." >&2
        exit 2
    elif [[ -z "${3:-}" ]]; then
        EXTRA=("${@:4}")
    elif [[ "${3}" == -* ]]; then
        EXTRA=("${@:3}")
    else
        OUT="$3"
        EXTRA=("${@:4}")
    fi
else
    EXTRA=("${@:3}")
fi

if [[ -z "$EVENT" ]]; then
    EVENT=cpu
fi
if [[ ! "$DURATION" =~ ^0*[1-9][0-9]*$ ]]; then
    echo "duration_sec должен быть целым положительным числом секунд: $DURATION" >&2
    exit 2
fi
DURATION=$((10#$DURATION))

extra_has_opt() {
    local needle="$1" arg
    for arg in "${EXTRA[@]}"; do
        if [[ "$arg" == "$needle" ]]; then
            return 0
        fi
    done
    return 1
}

find_asprof() {
    if [[ -n "${ASPROF:-}" ]]; then
        if [[ -f "$ASPROF" && -x "$ASPROF" ]]; then
            echo "$ASPROF"; return
        fi
        echo "ASPROF=$ASPROF не исполняемый файл, ищу другой asprof" >&2
    fi
    if command -v asprof >/dev/null 2>&1; then
        command -v asprof; return
    fi
    if [[ -n "${ASYNC_PROFILER_HOME:-}" && -x "$ASYNC_PROFILER_HOME/bin/asprof" ]]; then
        echo "$ASYNC_PROFILER_HOME/bin/asprof"; return
    fi
    local p
    for p in /opt/async-profiler/bin/asprof \
             "${HOME:-/nonexistent}/async-profiler/bin/asprof"; do
        [[ -x "$p" ]] && { echo "$p"; return; }
    done
    return 1
}

jcmd_list() {
    if [[ -n "$JCMD_BIN" ]]; then
        "$JCMD_BIN" -l 2>/dev/null || true
    fi
}

find_pid() {
    if [[ -n "${PID:-}" ]]; then
        if [[ ! "$PID" =~ ^[0-9]+$ ]] || (( PID <= 0 )) || ! kill -0 "$PID" 2>/dev/null; then
            echo "PID=$PID не является живым числовым pid" >&2
            return 1
        fi
        echo "$PID"; return
    fi

    local pids
    # jcmd -l печатает "<pid> <main class / jar>"; сначала строго main-класс игры.
    pids=$(jcmd_list | awk '/core\.main\/core\.Main|(^|[[:space:]\/])core\.Main([[:space:]]|$)/ {print $1}')
    if [[ -n "$pids" ]]; then
        if [[ $(wc -w <<<"$pids") -gt 1 ]]; then
            echo "Найдено несколько core.Main, передай PID=<pid>:" >&2
            jcmd_list | grep -E 'core\.main/core\.Main|core\.Main' >&2 || true
            return 1
        fi
        echo "$pids"; return
    fi

    # Fallback: java-процесс из каталога проекта, кроме инфраструктуры IDE/Gradle.
    local -a found=()
    local pid line cwd
    while read -r pid line; do
        [[ -n "$pid" ]] || continue
        case "$line" in
            *GradleDaemon*|*GradleWrapperMain*|*GradleWorkerMain*|*gradle-wrapper*|*idea.Main*|*com.intellij*|*org.jetbrains*|*kotlin.daemon*|*jdk.jcmd*|*sun.tools.jcmd*) continue ;;
        esac
        cwd=$(readlink -f "/proc/$pid/cwd" 2>/dev/null || true)
        if [[ "$cwd" == "$SCRIPT_DIR" || "$cwd" == "$SCRIPT_DIR"/* ]] \
                || tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -qF -- "$SCRIPT_DIR"; then
            found+=("$pid")
        fi
    done < <(jcmd_list)

    if [[ ${#found[@]} -eq 1 ]]; then
        echo "${found[0]}"; return
    fi
    if [[ ${#found[@]} -gt 1 ]]; then
        echo "Найдено несколько JVM из каталога проекта, передай PID=<pid>:" >&2
        printf '  %s\n' "${found[@]}" >&2
        return 1
    fi

    echo "Не нашёл pid игры. Запусти её или передай PID=<pid>." >&2
    if [[ -n "$JCMD_BIN" ]]; then
        jcmd_list >&2
    else
        echo "jcmd не найден (нужен JDK, либо передай PID=<pid>)." >&2
    fi
    return 1
}

ASPROF_BIN=$(find_asprof) || {
    echo "asprof не найден." >&2
    echo "Скачай async-profiler и укажи ASPROF=/path/to/asprof или ASYNC_PROFILER_HOME=/path/to/async-profiler." >&2
    exit 1
}

TARGET_PID=$(find_pid) || exit 1
TARGET_DESC=$(jcmd_list | awk -v p="$TARGET_PID" '$1==p {sub($1" ",""); print; exit}')
echo "asprof: $ASPROF_BIN"
echo "pid:    $TARGET_PID ${TARGET_DESC:+($TARGET_DESC)}"

if [[ "$EVENT" == "list" ]]; then
    "$ASPROF_BIN" list "$TARGET_PID"
    exit 0
fi

# Ниже: выбор события, дефолтные параметры режимов и формата вывода.
EFFECTIVE_EVENT="$EVENT"
MODE_ARGS=()
PARANOID=""
if [[ -r /proc/sys/kernel/perf_event_paranoid ]]; then
    PARANOID=$(cat /proc/sys/kernel/perf_event_paranoid 2>/dev/null || true)
fi

is_perf_event() {
    case "$1" in
        alloc|nativemem|lock|nativelock|wall|itimer|ctimer|list) return 1 ;;
    esac
    # Java-методы в -e выглядят как Class.method и не являются perf-событиями.
    [[ "$1" != *.* ]]
}

PERF_EVENT=0
if is_perf_event "$EVENT"; then
    PERF_EVENT=1
fi

if (( PERF_EVENT == 1 )) && [[ "$PARANOID" =~ ^[0-9]+$ ]] && (( PARANOID >= 3 )) && (( EUID != 0 )); then
    # perf_event_paranoid >= 3 запрещает perf_events непривилегированным
    # пользователям; itimer даёт CPU-сэмплирование без perf_events.
    echo "perf_event_paranoid=$PARANOID: perf_events недоступны, использую itimer" >&2
    EFFECTIVE_EVENT=itimer
    PERF_EVENT=0
fi

case "$EFFECTIVE_EVENT" in
    cpu)
        MODE_ARGS+=(-e cpu)
        if [[ -n "$INTERVAL" ]] && ! extra_has_opt -i; then
            MODE_ARGS+=(-i "$INTERVAL")
        fi
        ;;
    itimer|ctimer)
        MODE_ARGS+=(-e "$EFFECTIVE_EVENT")
        if [[ -n "$INTERVAL" ]] && ! extra_has_opt -i; then
            MODE_ARGS+=(-i "$INTERVAL")
        fi
        ;;
    wall)
        if ! extra_has_opt --wall; then
            MODE_ARGS+=(-e wall)
            if [[ -n "$WALL_INTERVAL" ]] && ! extra_has_opt -i; then
                MODE_ARGS+=(-i "$WALL_INTERVAL")
            fi
        fi
        if ! extra_has_opt -t && ! extra_has_opt --threads \
                && ! extra_has_opt --ithread && ! extra_has_opt --xthread; then
            MODE_ARGS+=(--threads)
        fi
        ;;
    alloc)
        MODE_ARGS+=(-e alloc)
        if [[ -n "$ALLOC_BYTES" ]] && ! extra_has_opt --alloc; then
            MODE_ARGS+=(--alloc "$ALLOC_BYTES")
        fi
        ;;
    *)
        MODE_ARGS+=(-e "$EFFECTIVE_EVENT")
        ;;
esac

if (( PERF_EVENT == 1 )) && [[ "$PARANOID" =~ ^[0-9]+$ ]] && (( PARANOID >= 2 )) && ! extra_has_opt --all-user; then
    MODE_ARGS+=(--all-user)
fi

EXTRA_FORMAT=""
for ((i = 0; i < ${#EXTRA[@]}; i++)); do
    if [[ "${EXTRA[$i]}" == "-o" ]] && (( i + 1 < ${#EXTRA[@]} )); then
        EXTRA_FORMAT="${EXTRA[$((i + 1))]}"
    fi
done

if [[ -z "$OUT" ]]; then
    case "$EXTRA_FORMAT" in
        ""|flamegraph|html) DEFAULT_EXT=html ;;
        jfr|collapsed|flat|traces|tree|otlp) DEFAULT_EXT="$EXTRA_FORMAT" ;;
        *) DEFAULT_EXT=txt ;;
    esac
    OUT="$OUT_DIR/async-prof-${EFFECTIVE_EVENT}-$(date +%Y%m%d-%H%M%S)-$$.${DEFAULT_EXT}"
fi

if ! extra_has_opt -o; then
    case "${OUT,,}" in
        *.jfr) MODE_ARGS+=(-o jfr) ;;
        *.collapsed) MODE_ARGS+=(-o collapsed) ;;
        *.flat) MODE_ARGS+=(-o flat) ;;
        *.traces) MODE_ARGS+=(-o traces) ;;
        *.tree) MODE_ARGS+=(-o tree) ;;
    esac
fi

echo "event:  $EFFECTIVE_EVENT, ${DURATION}s -> $OUT"
mkdir -p -- "$(dirname -- "$OUT")"

"$ASPROF_BIN" "${MODE_ARGS[@]}" -d "$DURATION" -f "$OUT" "${EXTRA[@]}" "$TARGET_PID"
echo "Готово: $OUT"
