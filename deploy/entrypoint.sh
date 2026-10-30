#!/bin/sh
# 单容器启动前置检查（对应方案 §16.1.3 第 1–2 步）
# 原则：容器绝不能「起来了但不可用」——前置检查失败直接 exit 1，由重启策略与告警接管
set -eu

# 不用 date -Iseconds：busybox date 在部分版本不支持 -I 带参数，会直接报错
log()  { printf '%s [entrypoint] %s\n' "$(date '+%Y-%m-%dT%H:%M:%S%z')" "$*"; }
fail() { log "FATAL: $*"; exit 1; }

# ---------- 1. 配置必须外挂，禁止内置默认值 ----------
# 镜像内含配置会导致「同一镜像换院不复用」，也会把 IP/库名焊死在制品里
[ -f /app/config/application.yml ] || fail "/app/config/application.yml 未挂载（禁止使用内置默认配置）"
[ -r /app/config/application.yml ] || fail "/app/config/application.yml 不可读（检查是否以 :ro 挂载、属主是否 10001）"

# ---------- 2. 时区一致性 ----------
TZ_NAME="$(date +%Z 2>/dev/null || echo unknown)"
[ "$TZ_NAME" = "CST" ] || log "WARN 时区非 Asia/Shanghai（date +%Z=${TZ_NAME}），时序指标可能偏移"

# ---------- 3. 状态目录必须可写（状态一律外挂，容器无状态） ----------
for d in /app/data /app/logs; do
    [ -w "$d" ] || fail "$d 不可写（检查卷挂载与目录属主是否为 uid 10001）"
done

# ---------- 4. 前端静态资源存在性 ----------
[ -d /app/lib/web ] && [ -n "$(ls -A /app/lib/web 2>/dev/null)" ] \
    || fail "/app/lib/web 为空，前端资源未打进镜像"

log "pre-flight OK"
log "DB 连通性 / 方言判定 / mode 指纹校验 / schema 存在性 由应用启动阶段执行（失败即 exit 非 0）"

# ${JAVA_OPTS:-} 兜底：set -u 下若变量未定义会直接退出，运维清空 env 时不该起不来
# 不引号包裹是有意的——需要按空格拆成多个 JVM 参数
exec java ${JAVA_OPTS:-} -jar /app/lib/app.jar "$@"
