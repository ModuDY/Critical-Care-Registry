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
# 离线构建时 apk 装不上 tzdata（/etc/localtime 不存在），此时 date +%Z 不是 CST，
# 而时序指标一旦偏移 8 小时就是静默数据错误 —— 不能只 WARN 了事。
# 兜底：用 TZ=CST-8 显式设置（中国自 1991 年起无夏令时，固定 +8 与 Asia/Shanghai 等价，
# busybox date 与 JVM 都认这个 POSIX 形式），再复查一次。
TZ_NAME="$(date +%Z 2>/dev/null || echo unknown)"
if [ "$TZ_NAME" != "CST" ]; then
    export TZ=CST-8
    TZ_NAME="$(date +%Z 2>/dev/null || echo unknown)"
    if [ "$TZ_NAME" = "CST" ]; then
        log "WARN 镜像内缺 tzdata（离线构建），已用 TZ=CST-8 兜底时区"
    else
        log "WARN 时区非 Asia/Shanghai（date +%Z=${TZ_NAME}），时序指标可能偏移"
    fi
fi

# ---------- 3. 状态目录必须可写（状态一律外挂，容器无状态） ----------
for d in /app/data /app/logs; do
    [ -w "$d" ] || fail "$d 不可写（检查卷挂载与目录属主是否为 uid 10001）"
done

# ---------- 4. 后端产物 + 前端静态资源存在性 ----------
# ⚠️ 前端资源不再单独放在 /app/lib/web：它们在 mvn package 时就进了 jar 的
#    BOOT-INF/classes/static/，由内嵌容器直接从 classpath 提供。
#    原来检查 /app/lib/web 非空，在「镜像里只有 jar」之后必然误判为失败，
#    于是容器明明可用却被 entrypoint 挡下 —— 这类检查要跟着制品的真实形态走。
#    判据改为：jar 存在、非空、且确实含 static 条目（jar 是 zip，中央目录里有该路径）。
[ -f /app/lib/app.jar ] || fail "/app/lib/app.jar 不存在，后端产物未打进镜像"
[ -s /app/lib/app.jar ] || fail "/app/lib/app.jar 为空（构建产物损坏）"
# grep -c 在 busybox 也支持；-a 让二进制 jar 按文本扫描。
# 只用固定字符串 'BOOT-INF/classes/static/'：不打日志、不解析 zip，避免额外依赖。
if ! grep -aq 'BOOT-INF/classes/static/' /app/lib/app.jar; then
    fail "jar 内不含 BOOT-INF/classes/static/，前端资源未打进 jar"
fi

log "pre-flight OK"
log "DB 连通性 / 方言判定 / mode 指纹校验 / schema 存在性 由应用启动阶段执行（失败即 exit 非 0）"

# ${JAVA_OPTS:-} 兜底：set -u 下若变量未定义会直接退出，运维清空 env 时不该起不来
# 不引号包裹是有意的——需要按空格拆成多个 JVM 参数
exec java ${JAVA_OPTS:-} -jar /app/lib/app.jar "$@"
