#!/bin/sh
# 容器健康检查（被 Dockerfile 的 HEALTHCHECK 调用）
#
# 为什么独立成文件：健康检查的 HTTP 客户端不能硬绑 curl。
# 离线内网构建镜像时 `apk add curl` 会失败（见 Dockerfile 里那条容错 RUN），
# 内联 `curl ... | grep` 会因此每次都退出非 0 —— 服务明明是健康的，
# 却被编排层判定 unhealthy 并反复重启，现场只会看到「容器自己一直在重启」。
#
# 这里按可用性依次降级，判定标准统一：
#   1) curl -fsS      拿到 /actuator/health 的 JSON
#   2) wget -qO-      同上（alpine 的 busybox wget 自带，不依赖额外安装）
# 两者都没有就直接失败并说明原因，不做「静默放行」——
# 放行等于把「数据停更」的风险藏起来，那正是本平台最不能接受的事。
set -u

URL="http://127.0.0.1:2003/actuator/health"

# 断言：JSON 里的 status 必须是 UP。
# 不匹配字面量 '"status":"UP"'：实际响应常是 '"status": "UP"'（带空格），
# 严格匹配会永久不健康。用 POSIX 字符类，busybox grep 也支持。
is_up() {
    grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"'
}

body=""
if command -v curl >/dev/null 2>&1; then
    # -f 让 HTTP 4xx/5xx 变成非 0；-s 静默；-S 出错仍打印。
    body="$(curl -fsS --max-time 4 "$URL" 2>/dev/null || true)"
elif command -v wget >/dev/null 2>&1; then
    # busybox wget 没有 --header 等选项，但这些都不需要；
    # -T 超时秒数，-q 静默，-O - 输出到 stdout。
    body="$(wget -q -T 4 -O - "$URL" 2>/dev/null || true)"
else
    echo "UNHEALTHY: 镜像内既无 curl 也无 wget，无法探测 $URL" >&2
    exit 1
fi

if [ -z "$body" ]; then
    # 端口没起来、应用还在启动、或已 DOWN —— 都会走到这里。
    # 不打 body：健康检查每 30 秒跑一次，日志会被刷满。
    echo "UNHEALTHY: $URL 无响应或状态码非 2xx" >&2
    exit 1
fi

if printf '%s' "$body" | is_up; then
    exit 0
fi

echo "UNHEALTHY: health 未返回 UP（数据库不可达或调度线程已停）" >&2
exit 1
