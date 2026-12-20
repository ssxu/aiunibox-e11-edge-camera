#!/system/bin/sh
# M11 适配版 root hooks 共用库。
# 与 ../magisk/camera_common.sh 的区别：M11 固件没有 Magisk BusyBox、curl 或
# toybox wget，这里补充 toybox nc 作为 HTTP 后端，其余逻辑保持一致。
E11_VIEW_DIR=${E11_VIEW_DIR:-/data/local/tmp/e11_edge_camera_viewers}
E11_BIN_DIR=${E11_BIN_DIR:-/data/local/tmp/bin}
# 本项目声明了 directBootAware，Android 会把应用数据放到设备保护存储
# /data/user_de/0；个别固件仍可能使用 /data/user/0。按文件是否存在探测。
E11_MARKER=${E11_MARKER:-}
if [ -z "$E11_MARKER" ]; then
    for e11_marker_base in /data/user_de/0 /data/user/0; do
        if [ -f "$e11_marker_base/org.e11camera.edge/files/viewer-state/watchers" ]; then
            E11_MARKER="$e11_marker_base/org.e11camera.edge/files/viewer-state/watchers"
            break
        fi
    done
fi
[ -n "$E11_MARKER" ] || E11_MARKER=/data/user/0/org.e11camera.edge/files/viewer-state/watchers
E11_TOKEN_FILE=${E11_TOKEN_FILE:-/data/local/tmp/e11-edge-camera/api_token}
E11_GENERATION_FILE="$E11_VIEW_DIR/generation"
# 应用写入的 HTTP Basic 凭据（base64(user:pass)），供 hook 调用 8080 API。
E11_HOOK_AUTH=${E11_HOOK_AUTH:-}
if [ -z "$E11_HOOK_AUTH" ]; then
    for e11_auth_base in /data/user_de/0 /data/user/0; do
        e11_auth_file="$e11_auth_base/org.e11camera.edge/files/mediamtx-hooks-auth.txt"
        if [ -r "$e11_auth_file" ]; then
            IFS= read -r E11_HOOK_AUTH < "$e11_auth_file"
            break
        fi
    done
fi
E11_HTTP_KIND=
E11_HTTP_TOOL=
E11_LOCK_BUSYBOX=

e11_find_tools() {
    for e11_tool_candidate in /data/adb/magisk/busybox /system/bin/busybox; do
        [ -x "$e11_tool_candidate" ] || continue
        if [ -z "$E11_LOCK_BUSYBOX" ]; then
            e11_tool_help=$("$e11_tool_candidate" flock --help 2>&1)
            case "$e11_tool_help" in
                *'Usage: flock'*) E11_LOCK_BUSYBOX=$e11_tool_candidate ;;
            esac
        fi
        [ -z "$E11_HTTP_KIND" ] || continue
        e11_tool_help=$("$e11_tool_candidate" wget --help 2>&1)
        case "$e11_tool_help" in
            *'--header'*) E11_HTTP_KIND=busybox; E11_HTTP_TOOL=$e11_tool_candidate ;;
        esac
    done
    # 保留 E11 上 curl / toybox wget 的优先探测。
    if [ -z "$E11_HTTP_KIND" ]; then
        e11_curl_candidate=$(command -v curl 2>/dev/null)
        if [ -n "$e11_curl_candidate" ] && [ -x "$e11_curl_candidate" ]; then
            E11_HTTP_KIND=curl
            E11_HTTP_TOOL=$e11_curl_candidate
        fi
    fi
    if [ -z "$E11_HTTP_KIND" ] && [ -x /system/bin/toybox ]; then
        e11_tool_help=$(/system/bin/toybox wget --help 2>&1)
        case "$e11_tool_help" in
            *'--header'*) E11_HTTP_KIND=toybox; E11_HTTP_TOOL=/system/bin/toybox ;;
        esac
    fi
    # M11：仅用系统自带 toybox nc（netcat）手写 HTTP/1.0 GET。
    if [ -z "$E11_HTTP_KIND" ] && [ -x /system/bin/toybox ]; then
        if /system/bin/toybox nc --help 2>&1 | grep -q 'usage: netcat'; then
            E11_HTTP_KIND=nc
            E11_HTTP_TOOL=/system/bin/toybox
        fi
    fi
    # toybox flock 只支持 fd 模式，无法像 BusyBox 那样 "flock file cmd"。
    # 这里把 E11_LOCK_BUSYBOX 当作“具备锁机制”的标志，实际用 mkdir 原子锁。
    if [ -z "$E11_LOCK_BUSYBOX" ] && [ -x /system/bin/toybox ]; then
        E11_LOCK_BUSYBOX=/system/bin/toybox
    fi
}

# M11 的 toybox nc：管道写入请求，awk 丢弃响应头后输出 body。
e11_nc_get() {
    e11_request_path=$1
    e11_request_auth=$2
    e11_auth_line=
    [ -n "$e11_request_auth" ] && e11_auth_line="Authorization: $e11_request_auth"
    printf 'GET %s HTTP/1.0\r\nHost: 127.0.0.1\r\n%s\r\n' \
        "$e11_request_path" "$e11_auth_line" |
        /system/bin/toybox nc 127.0.0.1 8080 2>/dev/null |
        awk '{ if (body) print; else if ($0 == "\r" || $0 == "") body = 1 }'
}

e11_api_get() {
    e11_request_path=$1
    e11_request_auth=
    if [ -n "$E11_HOOK_AUTH" ]; then
        e11_request_auth="Basic $E11_HOOK_AUTH"
    elif [ -r "$E11_TOKEN_FILE" ]; then
        IFS= read -r e11_request_token < "$E11_TOKEN_FILE"
        [ -n "$e11_request_token" ] && e11_request_auth="Bearer $e11_request_token"
    fi
    case "$E11_HTTP_KIND" in
        busybox|toybox)
            if [ -n "$e11_request_auth" ]; then
                "$E11_HTTP_TOOL" wget -q -T 3 -O - \
                    --header "Authorization: $e11_request_auth" \
                    "http://127.0.0.1:8080$e11_request_path" 2>/dev/null
            else
                "$E11_HTTP_TOOL" wget -q -T 3 -O - \
                    "http://127.0.0.1:8080$e11_request_path" 2>/dev/null
            fi
            ;;
        curl)
            if [ -n "$e11_request_auth" ]; then
                "$E11_HTTP_TOOL" -fsS --connect-timeout 2 --max-time 3 \
                    -H "Authorization: $e11_request_auth" \
                    "http://127.0.0.1:8080$e11_request_path" 2>/dev/null
            else
                "$E11_HTTP_TOOL" -fsS --connect-timeout 2 --max-time 3 \
                    "http://127.0.0.1:8080$e11_request_path" 2>/dev/null
            fi
            ;;
        nc)
            e11_nc_get "$e11_request_path" "$e11_request_auth"
            ;;
        *) return 1 ;;
    esac
}

e11_generation_is_current() {
    [ -n "$E11_MEDIA_GENERATION" ] && [ -r "$E11_GENERATION_FILE" ] || return 1
    IFS= read -r e11_generation_current < "$E11_GENERATION_FILE"
    [ "$E11_MEDIA_GENERATION" = "$e11_generation_current" ]
}

e11_write_marker() (
    e11_marker_value=$1
    [ -f "$E11_MARKER" ] || exit 0
    # 时间基准必须与 app 一致：取 /api/info 暴露的 SystemClock.elapsedRealtime()。
    # /proc/uptime 与部分固件的 elapsedRealtime 休眠口径不同，会误判租约过期。
    e11_now_ms=
    e11_info=$(e11_api_get '/api/info')
    if [ -n "$e11_info" ]; then
        e11_now_ms=$(printf '%s' "$e11_info" | grep -o '"elapsedMs":[0-9]*' | cut -d: -f2)
    fi
    case "$e11_now_ms" in ''|*[!0-9]*)
        read -r e11_uptime e11_uptime_idle < /proc/uptime || exit 1
        e11_now_ms=$((${e11_uptime%%.*} * 1000))
        ;; esac
    # 先以不带 O_CREAT 的只读方式打开，再通过 fd 写原 inode。
    exec 9< "$E11_MARKER" || exit 0
    printf '%s %s\n' "$e11_marker_value" "$e11_now_ms" > /proc/self/fd/9
)

e11_publish_viewers() {
    e11_has_viewers=0
    for e11_reader_file in "$E11_VIEW_DIR"/reader_*; do
        if [ -f "$e11_reader_file" ]; then
            e11_has_viewers=1
            break
        fi
    done
    e11_write_marker "$e11_has_viewers"
}

e11_with_view_lock() (
    [ -n "$E11_LOCK_BUSYBOX" ] || exit 1
    mkdir -p "$E11_VIEW_DIR" || exit 1
    E11_LOCK_DIR="$E11_VIEW_DIR/.lockdir"
    # toybox 没有 flock(file, cmd)；用 mkdir 原子性互斥，最多等待 30 秒。
    e11_lock_wait=0
    while ! mkdir "$E11_LOCK_DIR" 2>/dev/null; do
        e11_lock_wait=$((e11_lock_wait + 1))
        [ "$e11_lock_wait" -gt 150 ] && exit 1
        sleep 0.2
    done
    trap 'rmdir "$E11_LOCK_DIR" 2>/dev/null' EXIT
    E11_VIEW_DIR="$E11_VIEW_DIR" E11_MARKER="$E11_MARKER" \
        E11_TOKEN_FILE="$E11_TOKEN_FILE" E11_BIN_DIR="$E11_BIN_DIR" \
        E11_MEDIA_GENERATION="${E11_MEDIA_GENERATION:-}" \
        MTX_READER_TYPE="${MTX_READER_TYPE:-}" MTX_READER_ID="${MTX_READER_ID:-}" \
        /system/bin/sh "$E11_BIN_DIR/camera_common.sh" --locked "$@"
)

e11_refresh_viewers() {
    e11_with_view_lock e11_publish_viewers
}

e11_update_reader_locked() {
    e11_generation_is_current || return 0
    e11_reader_key="${MTX_READER_TYPE}_${MTX_READER_ID}"
    case "$e11_reader_key" in ''|_|*[!a-zA-Z0-9_-]*) return 1 ;; esac
    if [ "$1" = 1 ]; then
        : > "$E11_VIEW_DIR/reader_$e11_reader_key"
    else
        rm -f "$E11_VIEW_DIR/reader_$e11_reader_key"
    fi
    e11_publish_viewers
}

e11_update_reader() {
    e11_with_view_lock e11_update_reader_locked "$1"
}

e11_reset_viewers_locked() {
    rm -f "$E11_VIEW_DIR"/reader_*
    printf '%s\n' "$E11_MEDIA_GENERATION" > "$E11_GENERATION_FILE"
    e11_write_marker 0
}

e11_reset_viewers() {
    e11_with_view_lock e11_reset_viewers_locked
}

e11_find_tools

if [ "${1:-}" = --locked ]; then
    shift
    case "${1:-}" in
        e11_publish_viewers|e11_reset_viewers_locked)
            [ "$#" -eq 1 ] || exit 2
            "$1"
            ;;
        e11_update_reader_locked)
            [ "$#" -eq 2 ] || exit 2
            case "$2" in 0|1) "$1" "$2" ;; *) exit 2 ;; esac
            ;;
        *) exit 2 ;;
    esac
    exit "$?"
fi
