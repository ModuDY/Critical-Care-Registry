#!/bin/sh
# 单容器启动脚本（Linux 服务器侧执行，非容器内）
# 对应方案 §16.1.5 运行参数基线：内存硬上限 + CPU 限流 + 时区
set -eu

# 镜像版本不写死：出包版本的 tag 由交付包内 VERSION.txt 指定，运行时显式传入
# 用法：IMAGE=zing-ccr-platform:v1.0.0 sh run.sh
# 见《打包与版本管理规范》§1.1
IMAGE="${IMAGE:?必须显式指定镜像 tag，例如 IMAGE=zing-ccr-platform:v1.0.0}"
NAME="${NAME:-ccr}"
PORT="${PORT:-2003}"
CONFIG_DIR="${CONFIG_DIR:-/opt/ccr/config}"
DATA_DIR="${DATA_DIR:-/opt/ccr/data}"
LOG_DIR="${LOG_DIR:-/opt/ccr/logs}"
ENV_FILE="${ENV_FILE:-/opt/ccr/ccr.env}"

# ---------- 前置：配置与目录 ----------
[ -f "$CONFIG_DIR/application.yml" ] || {
    echo "FATAL: 缺少 $CONFIG_DIR/application.yml" >&2
    echo "       从 application.example.yml 复制并填写后再启动" >&2
    exit 1
}
[ -f "$ENV_FILE" ] || {
    echo "FATAL: 缺少 $ENV_FILE（三类口令走环境变量，不落配置文件）" >&2
    echo "       内容示例：ICU_PWD=... DOC_PWD=... RESEARCH_PWD=..." >&2
    exit 1
}

# ---------- 架构校验 ----------
# docker load 不校验镜像架构，docker run 才报 exec format error。
# 交付包若在 x86 机器上出、装到麒麟 ARM（飞腾/鲲鹏）上，会在这一瞬间失败，
# 而库此时已经建好了 —— 现场只会觉得「装完了却起不来」。
host_arch(){
  case "$(uname -m 2>/dev/null)" in
    x86_64|amd64)  printf 'amd64' ;;
    aarch64|arm64) printf 'arm64' ;;
    *)             uname -m 2>/dev/null ;;
  esac
}
_img_arch="$(docker image inspect --format '{{.Architecture}}' "$IMAGE" 2>/dev/null || true)"
if [ -n "$_img_arch" ] && [ "$_img_arch" != "$(host_arch)" ]; then
    echo "FATAL: 镜像架构不符：镜像 $_img_arch，宿主机 $(uname -m)" >&2
    echo "       换本机架构的包，或换一台同架构的部署机（不要用 qemu 硬跑，ETL 跑不完）" >&2
    exit 1
fi

# ---------- SELinux 卷标签 ----------
# 麒麟 / RHEL 系 enforcing 时，未打标签的宿主机目录挂进容器会被拒，
# 而容器内报的是「application.yml 未挂载」，与真实原因对不上。
SELINUX_Z=""
if [ -r /sys/fs/selinux/enforce ] && [ "$(cat /sys/fs/selinux/enforce 2>/dev/null)" = "1" ]; then
    SELINUX_Z=",z"
    echo "检测到 SELinux enforcing，卷将以 :z 私有标签挂载"
fi

# ---------- cgroup memory 探测 ----------
# --memory 只在 cgroup memory 子系统可用时才生效，否则静默不限。
# 同机部署下不限流 = ETL 拖慢院方数据库，必须提前告知。
if [ -f /sys/fs/cgroup/cgroup.controllers ]; then
    grep -qw memory /sys/fs/cgroup/cgroup.controllers 2>/dev/null || \
        echo "WARN: cgroup v2 未启用 memory 控制器，--memory 4g 不会生效" >&2
elif [ ! -f /sys/fs/cgroup/memory/memory.limit_in_bytes ]; then
    echo "WARN: cgroup memory 不可用，--memory 4g 不会生效（ETL 可能拖慢同机数据库）" >&2
fi

mkdir -p "$DATA_DIR" "$LOG_DIR"
# 容器以 uid 10001 运行，宿主机目录需同步属主，否则 /app/data、/app/logs 不可写
chown -R 10001:10001 "$DATA_DIR" "$LOG_DIR" 2>/dev/null || \
    echo "WARN: 无法 chown $DATA_DIR $LOG_DIR（非 root 执行），请确认目录属主为 10001" >&2

# 配置目录是只读挂载，容器内 10001 必须能读到 application.yml
# 若宿主机上该文件权限为 600（root 独占），容器会启动失败
CONFIG_FILE="$CONFIG_DIR/application.yml"
[ -r "$CONFIG_FILE" ] || {
    echo "FATAL: $CONFIG_FILE 宿主机侧不可读" >&2
    exit 1
}
chmod 0644 "$CONFIG_FILE" 2>/dev/null || \
    echo "WARN: 无法修改 $CONFIG_FILE 权限，请确认容器内 uid 10001 可读" >&2

# ---------- 启动 ----------
# --memory 硬上限：防止 ETL 撑爆宿主机，进而拖垮同机的院方数据库
# --cpus 2：给数据库留足 CPU
# 堆上限由 Dockerfile 内 JAVA_OPTS 控制（容器内存 60%）
docker run -d \
  --name "$NAME" \
  --restart unless-stopped \
  --memory 4g --memory-swap 4g \
  --cpus 2 \
  -p "${PORT}:2003" \
  -e TZ=Asia/Shanghai \
  --env-file "$ENV_FILE" \
  -v "${CONFIG_DIR}:/app/config:ro${SELINUX_Z}" \
  -v "${DATA_DIR}:/app/data${SELINUX_Z}" \
  -v "${LOG_DIR}:/app/logs${SELINUX_Z}" \
  "$IMAGE"

echo "已启动容器 $NAME，端口 $PORT"
echo "启动自检结果（连不通/方言不明/指纹不符会直接退出）："
docker logs --tail 50 -f "$NAME"
