#!/usr/bin/env bash
# =====================================================================
# 重症科研数据库（CCR）· 一键安装部署脚本
#
# 用法：将交付包解压后，在 zing-ccr 根目录执行：
#     bash install.sh                              # 全自动：缺库地址会当场逐项询问，然后建库+建表+起服务
#     bash install.sh --env=ccr-install.conf       # 从参数文件读库地址/账号（无人值守推荐）
#     bash install.sh --skip-db                    # 跳过数据库初始化（已手工执行过 SQL）
#     bash install.sh --init-db                    # 兼容保留：建表已幂等，此参数不再有实际作用
#     bash install.sh --no-start                   # 只备好库与配置，不启动服务
#     bash install.sh --no-prompt                  # 不提问：缺必填项就直接报错退出（供 CI/批量）
#     bash install.sh --direct                     # 强制直连 java -jar（宿主有 Java 21、但镜像建不出来时用）
#     bash install.sh --docker                     # 强制容器模式（不做直连回退）
#
# 部署路径 = 脚本所在目录（当前解压路径），不写死任何绝对路径。
#
# 流程：
#   1) 环境检查（Java / 数据库客户端 / 部署方式）
#   2) 生成外挂配置 config/application.yml + 密钥 conf/ccr.env
#   3) 数据库初始化（统一三通道，顺序尝试）：
#         a. 本机 mysql 客户端 / 达梦 disql
#         b. 交付包内置 tools/db-init（JDBC，从 app.jar 解出驱动）
#         c. 手动指引退出
#      探测逻辑 fail-closed：无法判断「新库还是老库」时停手，绝不猜。
#   4) 建表后复核（数表够不够），不够即停
#   5) 启动服务（Docker 可用则容器，否则 java -jar 直连）
#   6) 等健康检查真正返回 UP 才算成功
#
# ⚠️ 建库可重复执行（幂等），这是本脚本所有「失败就重跑」提示的前提：
#   本项目 deploy/sql 下 14 份脚本是裸 CREATE TABLE，**不带 IF NOT EXISTS**
#   （达梦 8.x 不支持该子句，且同一份脚本要兼容两种方言，方言特性不能进 SQL）。
#   幂等不在 SQL 里，而在 tools/db-init 的 DbInit：建表/建索引/建序列/加列/列注释
#   执行前先查元数据，对象已存在则跳过。故中途失败或中断后直接重跑即可，不需要 DROP 库。
#   判据是建完后的逐表复核（KEY_TABLES），缺表一律非 0 —— 「跳过」与「没建成」可分。
# =====================================================================
set -e

# ---------- 基础 ----------
# 交付包结构：install.sh 与 app/、sql/、config/ 同级（见《打包与版本管理规范》§2.3）。
# 但在源码仓库里它放在 deploy/ 下，此时根目录是上一级。
# 两种位置都要能用，否则「从仓库直接跑」与「从交付包跑」会有两套行为。
#
# ⚠️ 判据不能用「有没有 sql/ 目录」：源码仓库的 deploy/ 下**也有** sql/，
#    那样会把 ROOT 误判成 deploy/，于是找不到 app/ 与 target/app.jar，
#    报一个「缺少后端产物」的假错误。判据只能是「交付包特有的东西」：
#    根目录有 pom.xml（源码布局）或 app/app.jar（交付包布局）。
_SELF_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 判据要能认出「带版本号的 jar」：规范 §2.3 交付包内是
# app/zing-ccr-platform-v1.0.0.jar，不是 app.jar。只认 app.jar 时，
# 交付包布局旁的 install.sh 会被判成「在源码仓库」，进而在错误的 ROOT 下找 sql/。
# ⚠️ 不能用 set -f/+f 切换通配：函数改的是整个 shell 的全局状态，
#    返回后脚本里所有 `for f in "$SQL_DIR"/*.sql` 都会失效 —— 一个函数把
#    后续 SQL 清单判空，最后表现为「全部脚本被判成不存在」。
#    这里只做 [ -f ] 判断，不碰任何 shell 选项。
_has_pkg_jar(){
  local d="$1" f
  [ -f "$d/app/app.jar" ] && return 0
  for f in "$d/app/zing-ccr-platform-"*.jar "$d/app/"*.jar; do
    [ -f "$f" ] && return 0
  done
  return 1
}
ROOT=""
if [ -f "$_SELF_DIR/pom.xml" ]; then
  ROOT="$_SELF_DIR"                          # 源码仓库根目录
elif _has_pkg_jar "$_SELF_DIR"; then
  ROOT="$_SELF_DIR"                          # 交付包根目录
elif [ -f "$_SELF_DIR/../pom.xml" ]; then
  ROOT="$(cd "$_SELF_DIR/.." && pwd)"        # 源码仓库的 deploy/ 下
elif _has_pkg_jar "$_SELF_DIR/.."; then
  ROOT="$(cd "$_SELF_DIR/.." && pwd)"        # 交付包的 deploy/ 下
else
  ROOT="$_SELF_DIR"
fi
cd "$ROOT"

# ---------- 临时文件 ----------
# 脚本常以 root 运行，而可预测的固定路径（如 /tmp/xxx.sql）可被本机其他用户
# 提前预置成指向 /etc/... 的符号链接，随后的 `cat > "$vf"` 就会以 root 覆盖任意文件。
# 故统一放进 mktemp -d 建的私有目录（700），退出时清理。
if TMP_WORK="$(mktemp -d 2>/dev/null)"; then
  chmod 700 "$TMP_WORK"
  trap 'rm -rf "$TMP_WORK"' EXIT
else
  TMP_WORK="$ROOT/runtime/tmp"
  mkdir -p "$TMP_WORK"
  chmod 700 "$TMP_WORK"
fi

# ---------- 日志目录 ----------
# 日志不能放在 $TMP_WORK：那个目录在脚本退出时被 trap 清掉，而多处失败提示写的是
# 「详见 $logfile」——日志跟着临时目录一起消失，提示就成了死指针。
# $ROOT 是交付包解压目录（root 所有），不是全局可写的 /tmp，无符号链接风险。
LOG_DIR="$ROOT/logs"
if ! mkdir -p "$LOG_DIR" 2>/dev/null; then LOG_DIR="$TMP_WORK"; fi

# ---------------- 控制台输出 ----------------
# 排版分三层：步骤标题 [n/m] + 分隔线；细节行两空格缩进；结果标记 [完成]/[注意]/[失败]。
# 刻意不用任何图标字符：换字体、重定向进日志、被 CI 或聊天工具抓取时都不会变形。
# ⚠️ 颜色必须用 printf 生成真实的 ESC 字节，不能写成 '\033[2m' 字面量：
#    printf 只在「格式串」里解释 \033，在「%s 的实参」里是原样输出的。
ESC="$(printf '\033')"
if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
  C_RED="${ESC}[31m"; C_GREEN="${ESC}[32m"; C_YELLOW="${ESC}[33m"; C_CYAN="${ESC}[36m"
  C_BOLD="${ESC}[1m"; C_DIM="${ESC}[2m"; C_RESET="${ESC}[0m"
else
  C_RED=''; C_GREEN=''; C_YELLOW=''; C_CYAN=''; C_BOLD=''; C_DIM=''; C_RESET=''
fi
STEP_N=0; STEP_TOTAL=5

# 分隔线用 %s 承载：颜色变量若为空（日志重定向、NO_COLOR），格式串会以 "--" 开头，
# printf 会当成非法选项报错。
rule(){ printf '%s%s%s\n' "$C_DIM" "--------------------------------------------------------------------" "$C_RESET"; }
step(){
  STEP_N=$((STEP_N + 1))
  printf "\n${C_CYAN}${C_BOLD}[%d/%d]${C_RESET} ${C_BOLD}%s${C_RESET}\n" "$STEP_N" "$STEP_TOTAL" "$*"
  rule
}
info(){ printf '  %s\n' "$*"; }
ok(){   printf "  ${C_GREEN}[完成]${C_RESET} %s\n" "$*"; }
warn(){ printf "  ${C_YELLOW}[注意]${C_RESET} %s\n" "$*"; }
err(){  printf "  ${C_RED}[失败]${C_RESET} %s\n" "$*" >&2; }
# 汇总行：标签固定 4 个汉字，等宽字体下占 8 列，对齐由标签宽度保证
kv(){ printf '  %s  %s\n' "$1" "$2"; }

# ---------------- 宿主发行版差异（Debian / 银河麒麟 / 统信）----------------
# 同一个交付包在这几个系统上真正会出问题的只有四处：包管理器不同、
# awk 实现不同（Debian 12 默认 mawk）、SELinux 是否 enforcing、cgroup 内存限制是否生效。
# 一律就地探测「本机有什么」，不按发行版 ID 分支 —— 麒麟各版本的 ID 并不稳定，
# 靠「有没有这个命令 / 这个内核开关」判断才可靠。
pkg_mgr(){
  if command -v apt-get >/dev/null 2>&1; then printf 'apt'
  elif command -v dnf >/dev/null 2>&1; then printf 'dnf'
  elif command -v yum >/dev/null 2>&1; then printf 'yum'
  elif command -v apk >/dev/null 2>&1; then printf 'apk'
  else printf 'none'; fi
}

# 按本机包管理器拼一条安装命令；参数是要装的包名
pkg_hint(){
  case "$(pkg_mgr)" in
    apt) printf 'apt-get update && apt-get install -y %s' "$*" ;;
    dnf) printf 'dnf install -y %s' "$*" ;;
    yum) printf 'yum install -y %s' "$*" ;;
    apk) printf 'apk add %s' "$*" ;;
    *)   printf '（未识别包管理器）请手工安装：%s' "$*" ;;
  esac
}

# 宿主机架构 → docker 镜像架构命名（x86_64→amd64，aarch64→arm64）
host_arch(){
  case "$(uname -m 2>/dev/null)" in
    x86_64|amd64)  printf 'amd64' ;;
    aarch64|arm64) printf 'arm64' ;;
    *)             uname -m 2>/dev/null ;;
  esac
}

# 镜像架构必须与宿主机一致。
# ⚠️ docker load 不会因架构不符失败，docker run 才报 exec format error ——
#    而那时库已经建好了（第 3 步建表在第 4 步启动之前），
#    现场看到的是「装完了却起不来」，方向完全跑偏。
check_image_arch(){
  local img="$1" want got
  want="$(host_arch)"
  got="$(docker image inspect --format '{{.Architecture}}' "$img" 2>/dev/null || true)"
  if [ -z "$got" ]; then
    warn "无法读取镜像架构（$img），跳过架构校验"
    return 0
  fi
  if [ "$got" = "$want" ]; then
    ok "镜像架构匹配：$got（宿主机 $(uname -m)）"
    return 0
  fi
  err "镜像架构不符：镜像 $got，宿主机 $want（$(uname -m)）"
  err "  症状是 docker run 报 exec format error，而库此时已建好、只是服务起不来。"
  err "  处理二选一："
  err "    ① 换本机架构的包（推荐）：让打包方在 $want 机器上重新出包（版本号不变，镜像不同）"
  err "    ② 换一台架构相同的部署机"
  err "  ⚠️ 不要靠 qemu-user-static 硬跑：能起来，但 ETL 会慢几倍，夜间窗口跑不完。"
  return 1
}

# Docker 的 --memory 是否真的会生效。
# cgroup v1 的内核若没开 cgroup_enable=memory，--memory 只告警后静默忽略 ——
# 于是 ETL 撑爆宿主机、拖慢同机院方数据库，正是方案 §3.5.3 要防的那一件事。
cgroup_memory_ok(){
  if [ -f /sys/fs/cgroup/cgroup.controllers ]; then
    grep -qw 'memory' /sys/fs/cgroup/cgroup.controllers 2>/dev/null && return 0
    return 1
  fi
  [ -f /sys/fs/cgroup/memory/memory.limit_in_bytes ] && return 0
  return 1
}

# SELinux（麒麟 / RHEL 系）enforcing 时，未打标签的宿主机目录挂进容器会被拒。
# 现象是 entrypoint 报「application.yml 未挂载」（它的判据是 [ -f ]），
# 与真实原因（SELinux 标签不匹配）完全对不上，故挂载时自动加 :z。
selinux_z(){
  if [ -r /sys/fs/selinux/enforce ] && [ "$(cat /sys/fs/selinux/enforce 2>/dev/null)" = "1" ]; then
    printf ',z'
  fi
}

# 直连模式的 JVM 参数（Dockerfile 里那一串只对容器生效）。
# 基线照方案 §16.1.5：容器 4g → 堆 60% = 2560m；宿主机内存不足 4g 时按实测下调。
# 原来直连模式一个参数都不传，堆上限跟着物理内存自动算，ETL 大结果集会挤掉院方库。
heap_default(){
  local mem_mb=0 budget=4096 heap=0
  if [ -r /proc/meminfo ]; then
    mem_mb="$(sed -n 's/^MemTotal:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo | head -1)"
  fi
  case "$mem_mb" in
    ''|*[!0-9]*) mem_mb=0 ;;
    *) mem_mb=$((mem_mb / 1024)) ;;
  esac
  if [ "$mem_mb" -gt 0 ] && [ "$mem_mb" -lt "$budget" ]; then budget="$mem_mb"; fi
  # 取 5/8（62.5%）与 Dockerfile 的 -Xmx2560m（4g 的 62.5%）一致：
  # 两处取值不同时，同一台机器上「容器模式」与「直连模式」的堆上限不一样，
  # 出问题时很难解释为什么换种部署方式内存行为就变了。
  heap=$((budget * 5 / 8))
  if [ "$heap" -lt 1024 ]; then heap=1024; fi
  if [ "$heap" -gt 2560 ]; then heap=2560; fi
  printf '%s' "-Xmx${heap}m -XX:MaxMetaspaceSize=512m -XX:+UseG1GC -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"
}

# ---------- 外部依赖预检 ----------
# 缺什么、缺了会怎样、怎么装，一次说清。
# Debian 精简安装里 unzip 经常不在，而缺 unzip 的表现是「无可用数据库通道」——
# 现场完全看不出是自己少装了一个解压工具，只会怀疑包坏了或账号错了。
DEP_PKGS=""; DEP_NOTES=""
dep_note(){ DEP_NOTES="$DEP_NOTES
    - $1"; DEP_PKGS="$DEP_PKGS $2"; }

dep_check(){
  local hard=""
  DEP_PKGS=""; DEP_NOTES=""
  if ! command -v awk >/dev/null 2>&1; then
    hard="awk"
    dep_note "awk 缺失：配置的读取与补写全部依赖它，缺了每一步都会读不到值" "gawk"
  elif ! awk 'BEGIN{sq=sprintf("%c",39); s="x" sq "y"; gsub(sq, sq sq, s); exit (s == "x" sq sq "y") ? 0 : 1}' 2>/dev/null; then
    # awk 实现要能跑通本项目用到的写法（sprintf("%c") 与动态 gsub）。
    # 版本嗅探不可靠（busybox/mawk/gawk 的输出格式各不相同），直接跑最小用例判定。
    hard="awk"
    dep_note "awk 实现不支持本项目用到的 sprintf/gsub 写法，补写配置会把口令写坏" "gawk"
  fi
  if ! command -v unzip >/dev/null 2>&1 && ! command -v jar >/dev/null 2>&1; then
    dep_note "unzip 与 jar 都缺失：无法从 app.jar 解出 JDBC 驱动，本机无客户端时建不了库" "unzip"
  fi
  command -v timeout >/dev/null 2>&1 || \
    dep_note "timeout 缺失：探测/建表没有超时上限，撞上元数据锁会一直挂住" "coreutils"
  command -v curl >/dev/null 2>&1 || \
    dep_note "curl 缺失：健康检查降级为端口探测（起了进程 ≠ 服务可用）" "curl"
  command -v openssl >/dev/null 2>&1 || \
    dep_note "openssl 缺失：脱敏密钥改由 /dev/urandom 生成（可用，少一道密码学保证）" "openssl"
  command -v sha256sum >/dev/null 2>&1 || \
    dep_note "sha256sum 缺失：无法校验交付包与 jar 的完整性" "coreutils"

  if [ -n "$DEP_NOTES" ]; then
    warn "本机缺少或不适配以下工具，部分安装通道会受影响：${DEP_NOTES}"
    warn "  安装命令（按本机包管理器生成）："
    # 去重：coreutils / unzip 等会被多条检查重复记入，直接拼会得到 coreutils coreutils
    _pkgs=""
    for _p in $DEP_PKGS; do
      case " $_pkgs " in *" $_p "*) ;; *) _pkgs="$_pkgs $_p" ;; esac
    done
    warn "    $(pkg_hint $_pkgs)"
  else
    ok "外部依赖齐全（awk / unzip / timeout / curl / openssl）"
  fi
  if [ -n "$hard" ]; then
    err "缺少必需工具：$hard（安装命令见上），配置生成不可靠，在此停止。"
    exit 1
  fi
}

# 生成十六进制随机串（密钥用）。优先 openssl，退到 /dev/urandom，
# 两者都没有就直接报错停手 —— 绝不回退到固定串，那等于又把默认密钥写回去了。
rand_hex(){
  local n="${1:-32}" out=""
  if command -v openssl >/dev/null 2>&1; then
    out="$(openssl rand -hex "$n" 2>/dev/null || true)"
  fi
  if [ -z "$out" ] && [ -r /dev/urandom ]; then
    out="$(head -c "$n" /dev/urandom | od -An -tx1 | tr -d ' \n')"
  fi
  if [ -z "$out" ]; then
    err "无法生成随机密钥（openssl 与 /dev/urandom 均不可用）"
    exit 1
  fi
  printf '%s' "$out"
}

# ---------------- 命令行参数 ----------------
# 参数可任意顺序，不再是「只能放第一个」
SKIP_DB="no"; FORCE_FULL_INIT="no"; DO_START="yes"; ALLOW_PROMPT="yes"
FORCE_MODE=""
ENVFILE_ARG=""
for _arg in "$@"; do
  case "$_arg" in
    --skip-db)   SKIP_DB="yes" ;;
    --init-db)   FORCE_FULL_INIT="yes" ;;
    --no-start)  DO_START="no" ;;
    --no-prompt) ALLOW_PROMPT="no" ;;
    # 强制部署方式。原来没有这个开关，注释里也承认「部署方式由自动探测决定」——
    # 后果是：机器上有 Docker 但拉不到/建不出镜像、而宿主又恰好装了 JDK 21 时，
    # 明明有一条能跑通的直连路，却被自动探测判成 docker 后堵死。
    --direct|--native) FORCE_MODE="direct" ;;
    --docker)          FORCE_MODE="docker" ;;
    # 帮助文本取「第 2 行到 set -e 之前」：写死行号的话，头部注释一加内容就会截断或多印出 set -e。
    -h|--help)   sed -n '2,/^set -e$/p' "$0" | sed '$d'; exit 0 ;;
    --env=*)     ENVFILE_ARG="${_arg#--env=}" ;;
    --env)       ENVFILE_ARG="__NEXT__" ;;
    *) warn "忽略未知参数：$_arg（可用：--skip-db / --init-db / --no-start / --no-prompt / --env=<文件> / --direct / --docker / -h）" ;;
  esac
done
# 支持 `--env <文件>` 的空格写法：上一轮标记为 __NEXT__，这里取参数串里紧跟的那个
if [ "$ENVFILE_ARG" = "__NEXT__" ]; then
  ENVFILE_ARG=""
  _prev=""
  for _arg in "$@"; do
    if [ "$_prev" = "--env" ]; then ENVFILE_ARG="$_arg"; break; fi
    _prev="$_arg"
  done
fi

# ---------- 参数文件（answer file）----------
# 一键执行的双击式用法：把库地址/账号/口令写进一个文件，脚本自己读。
# 为什么必须有这个：没有它，现场得在命令行上敲 10 多个环境变量，
# 口令含 @ # $ 时极易被 shell 吃掉，而错的口令只会表现为「连不上库」，
# 排查方向会被完全带偏。文件方式也便于院方把参数作为凭据单独保管。
# 安全约束：
#   · 只 source 显式指定的文件（默认不自动去找），不做隐式发现 —— 避免被同目录
#     上一个攻击者预置的 .env 劫持（脚本常以 root 跑）。
#   · 文件权限过宽只告警不阻断，因为院方可能用 U 盘拷贝过来，权限是 mount 决定的。
#   · 只接受 `KEY=VALUE` 形态（由 shell 自己解析）；不接受 `--env` 指向目录。
if [ -n "$ENVFILE_ARG" ]; then
  if [ ! -f "$ENVFILE_ARG" ]; then
    err "参数文件不存在: $ENVFILE_ARG"
    exit 1
  fi
  case "$ENVFILE_ARG" in
    *..*|*/proc/*|*/sys/*) err "参数文件路径不可信: $ENVFILE_ARG"; exit 1 ;;
  esac
  _perm="$(stat -c '%a' "$ENVFILE_ARG" 2>/dev/null || echo '')"
  # 判据是「组或其他人有任何权限」= 末两位不全是 0。原写法 6*|7*|*6|*7 把 600
  # （最严：仅属主可读写）也判成「较宽」——现场照着提示 chmod 600 之后仍被警告，
  # 于是这条提示彻底失去意义。
  case "$_perm" in
    ''|*00) : ;;
    *) warn "参数文件权限较宽（$_perm，组或其他人可访问），内含口令，建议：chmod 600 $ENVFILE_ARG" ;;
  esac
  # shellcheck disable=SC1090
  if ! . "$ENVFILE_ARG" 2>"$TMP_WORK/envfile.err"; then
    err "参数文件 $ENVFILE_ARG 解析失败（它必须只含 KEY=VALUE，不能有未闭合的引号）："
    sed -n '1,5p' "$TMP_WORK/envfile.err" 2>/dev/null | while IFS= read -r _l; do err "    $_l"; done || true
    # 最常见的一种，且 bash 的报错完全指不到它：值里有未加引号的 < 或 >
    # （模板里的 <HOST> / <PORT> 就是）。裸写的 `<` 会被当成重定向，
    # 报的是 syntax error near unexpected token，看起来像引号没配平。
    _bad="$(grep -nE '^[A-Za-z_][A-Za-z0-9_]*=.*[<>]' "$ENVFILE_ARG" 2>/dev/null | head -3 || true)"
    if [ -n "$_bad" ]; then
      err "  可疑行（值里的 < > 未加引号，bash 会把 < 当成重定向）："
      printf '%s\n' "$_bad" | while IFS= read -r _l; do err "    $_l"; done || true
      err "  改法：整个值用单引号包住，如 ICU_URL='jdbc:dm://<DM_HOST>:<DM_PORT>'"
      err "        或直接填真实地址（填了真实值也就没有尖括号了）"
    fi
    exit 1
  fi
  info "已加载参数文件 $ENVFILE_ARG"
  # 回显「到底读到了什么」。没有这行，缺一个 RESEARCH_URL 要等第 2 步生成出一份
  # 空配置、第 3 步才报「连接串为空」——中间隔着一整段输出，人容易以为参数是对的。
  # 口令只说「已填」，不打印任何内容。
  # ⚠️ 不看 DB_DIALECT：它允许不填（脚本会从已有配置反推），列进「未填」只会制造噪音。
  _set=""; _empty=""; _ph=""
  # ⚠️ 不用 `[ -n "$x" ] && cmd` 收尾：set -e 下 AND-list 整体返回非 0 会让脚本直接退出。
  # 取值用 bash 的间接展开 ${!k}，不用 eval：口令里带 `"` 或 `$` 时 eval 会把字符串拆坏。
  for _k in ICU_URL DOC_URL RESEARCH_URL RESEARCH_USER RESEARCH_PWD \
            ICU_USER ICU_PWD DOC_USER DOC_PWD PERSIST_DIR; do
    _v="${!_k:-}"
    if [ -z "$_v" ]; then
      _empty="$_empty $_k"
    else
      # 非空但仍是 <HOST> 占位符：既不能算「已填」（那样人看到「已填」就不再管了），
      # 也不能算「未填」（值确实在文件里，只是没替换）。单列一类，指向具体行。
      case "$_v" in
        *'<'*|*'>'*) _ph="$_ph $_k"; continue ;;
      esac
      case "$_k" in
        *_PWD) _set="$_set $_k=***" ;;
        *)     _set="$_set $_k=$_v" ;;
      esac
    fi
  done
  if [ -n "$_set" ]; then info "  已填:${_set}"; fi
  if [ -n "$_ph" ]; then
    warn "  仍是占位符（尖括号没替换）:${_ph}"
    warn "    这些行有值但等于是没填，第 2 步会按空地址写进配置。改成真实地址即可。"
  fi
  if [ -n "$_empty" ]; then
    warn "  未填:${_empty}"
  fi
  # 只有库地址缺失才算「必然失败」；账号/口令/PERSIST_DIR 缺失是常见且可接受的
  # （口令可以走环境变量，PERSIST_DIR 不设就跟着包目录走），不在这里制造噪音。
  # 占位符已经在上面的 _ph 里单独报过，这里只补「后果」这一句，不重复列名字。
  _urlmiss=""
  for _k in ICU_URL DOC_URL RESEARCH_URL; do
    _v="${!_k:-}"
    if [ -z "$_v" ]; then _urlmiss="$_urlmiss $_k"; fi
  done
  if [ -n "$_urlmiss" ] || [ -n "$_ph" ]; then
    warn "  第 3 步要 research，服务启动要 icu/doc —— 库地址缺任一项必然失败。"
    warn "  对照模板补齐：ccr-install.conf.example（形如 RESEARCH_URL='jdbc:mariadb://HOST:PORT/zing_ccr_db_prod'）"
  fi
fi

if [ "$(id -u 2>/dev/null)" != "0" ]; then
  warn "当前不是 root（建议 sudo bash $0 运行）：写 /opt 目录、chown 数据卷等步骤可能因权限失败"
fi

printf "\n${C_BOLD}重症科研数据库（CCR）  一键安装部署${C_RESET}\n"
rule
kv "部署路径" "$ROOT"
kv "部署方式" "自动探测：有 Docker 则容器，否则 java -jar 直连"
printf "\n"

# 项目常量（与 application.example.yml / deploy/sql 保持一致，改这里也要改那里）
TARGET_DB="zing_ccr_db_prod"        # 单库方案：四层共库，靠表名前缀区分
APP_PORT="2003"
# jar 位置有三种真实形态，全部要认：
#   1) app/app.jar                          规范早期写法
#   2) app/zing-ccr-platform-v1.0.0.jar     《打包与版本管理规范》§2.3 的正式交付命名
#   3) target/app.jar                       源码仓库直接构建
# ⚠️ 第 2 种必须支持：规范要求包内 jar 带版本号，而这里原来只找 app.jar，
#    照规范打的包会被判成「缺少后端产物」—— 打包方式与脚本判据不一致，
#    现场看到的是「包明明是好的，脚本却说没有」。
JAR=""
for _c in "$ROOT/app/app.jar" "$ROOT/target/app.jar"; do
  if [ -f "$_c" ]; then JAR="$_c"; break; fi
done
if [ -z "$JAR" ] && [ -d "$ROOT/app" ]; then
  # 按版本号降序取最新，而非字典序第一个——v1.2.0 字典序排在 v1.0.1 后面，
  # 取第一个会导致升级后仍启动旧版本（2026-11-07 部署事故）。
  # 先按「v<主>.<次>.<补丁>」三段数字排序，再回退到文件名兜底。
  _latest=""
  _latest_ver=""
  for _c in "$ROOT/app/zing-ccr-platform-"*.jar "$ROOT/app/"*.jar; do
    [ -f "$_c" ] || continue
    # 提取版本号：zing-ccr-platform-v1.2.0.jar → 1.2.0
    _v="$(basename "$_c" | sed -n 's/.*v\([0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\).*/\1/p')"
    if [ -n "$_v" ]; then
      # 版本号比较：主.次.补丁 逐段比，返回最大者
      if [ -z "$_latest_ver" ] || [ "$(printf '%s\n%s\n' "$_latest_ver" "$_v" | sort -t. -k1,1n -k2,2n -k3,3n | tail -1)" = "$_v" ]; then
        _latest_ver="$_v"
        _latest="$_c"
      fi
    elif [ -z "$_latest" ]; then
      # 无版本号的 jar 只在没有任何带版本号 jar 时兜底
      _latest="$_c"
    fi
  done
  [ -n "$_latest" ] && JAR="$_latest"
fi
[ -n "$JAR" ] || JAR="$ROOT/app/app.jar"   # 都没有时保留交付包路径用于报错提示
# 建表后复核用的关键表清单：每份脚本各取一张有代表性的表，
# 每一项对应一份脚本 —— 漏执行任何一份都会少一张，于是能精确指认「哪份没跑成」。
# 刻意不只数「表总数≥N」：那种判法在脚本新增/删减表时会失真，
# 而这里每项都绑定了具体脚本，将来脚本变动只需同步这份清单。
# ⚠️ 新增脚本时必须同时改三处：这里、下面的 SQL_FILES、以及 tools/pack.js 的 expected。
#    只改其中一处会出现「脚本执行了但复核不查」或「打包时判定缺脚本」两种不一致。
KEY_TABLES="map_patient,job_etl_task,dim_stay,fact_observation,derived_sofa,stg_observe_module_item_record,stg_patient_info_lis_item,stg_advice_execute,stg_doc_record_score,job_etl_checkpoint,job_table_stat,fact_medication,job_sys_user,fact_observation_revision,research_project,research_dataset,research_export,job_etl_watermark,derived_fluid,research_dataset_manifest,research_pack_task,research_project_member,research_dataset_acl,job_audit_log,stg_diagnosis,fact_diagnosis,research_project_step,research_topic,research_topic_tag,research_topic_tag_rel,research_topic_project,research_topic_achievement,job_notify_message,job_notify_rule,job_notify_channel,job_datasource,job_home_pref,job_home_saved_search,job_home_content,job_notify_pref,research_tag_bind,research_topic_dataset,job_etl_task_ctrl,research_variable_def,research_literature,research_project_ethic_revision,job_etl_gateway_mapping,job_etl_gateway_run,research_data_entry,research_baseline_snapshot"
KEY_TOTAL=50
# 46 份建表脚本，按编号顺序执行（顺序 = 依赖顺序，不要随意调整）
# ⚠️ 这个数字由 SqlManifestTest 断言与数组实际长度一致——新增脚本时忘了改它就会红。
#    写死数字而不是让它只存在于 ${#SQL_FILES[@]} 里，是因为现场断电中断后运维要靠
#    「应该跑了 20 份」和日志里「已跑 12 份」对账；文档里搜不到的数字没法对账。
SQL_FILES=(
  "001_schemas.sql"
  "002_p1_identity.sql"
  "003_etl_queue.sql"
  "004_p1_dims.sql"
  "005_p2_facts.sql"
  "006_p3_derived.sql"
  "007_stg_events.sql"
  "008_stg_pipeline_lab.sql"
  "009_stg_advice_tube_patient.sql"
  "010_stg_score.sql"
  "011_etl_checkpoint.sql"
  "012_table_stat.sql"
  "013_sys_user.sql"
  "014_fact_revision.sql"
  "015_research_project.sql"
  "016_research_export.sql"
  # 019 是增量抽取的水位线表。**必须在建表清单里**：
  # STG 抽取每次启动都要读写它，缺表则第一次增量抽取直接失败；
  # 而它曾是「新建了但没登记」，部署路径下静默不建表，install-all.sql 路径下却有——
  # 两条部署路径装出来的库不一致，属于最难查的一类现场问题。
  "019_etl_watermark.sql"
  # 021 是数据集快照 manifest。**必须自动建**：
  # 不加这句时，manifest 取证会静默降级为「无证据链」——
  # 数据集照建、导出照出，只是每个数据集都没有 evidence_status，
  # 而研究者不会去查库，他会在投稿时才发现「无法证明用的是哪版算法」。
  # 纯建表、不重建任何既有表、不改数据，故没有任何理由延迟执行。
  "021_dataset_manifest.sql"
  # 022 是研究包出包任务表。**必须自动建**，理由与 021 同构：
  # 缺表不会让出包「报错」，而是让它的状态机无处落库——
  # 于是任务停在内存里，进程一重启用户就看到「已生成 18 / 24」永远不动，
  # 而库里连一条可重新生成的任务记录都没有。
  # 纯建表、不重建任何既有表、不改数据，故延迟执行没有任何好处。
  "022_research_pack_task.sql"
  # 023 给 research_dataset / research_dataset_manifest 加 snapshot_batch。
  # **必须自动执行**，理由与 021/022 不同，更硬：
  # 加列之后 DatasetBuilderService 的 INSERT 会显式写这一列，
  # 不跑 023 则建数据集直接失败（列不存在）——不是证据缺失，是功能不可用。
  # 反向的代价也同样存在：跑 023 而不升应用，旧代码的 SELECT * 不受影响，
  # 故这是一次**可以先行**的加列迁移，唯一要求是别把顺序反过来。
  # 重复执行安全：DbInit 对 ADD COLUMN 先查列存在再执行（见文件头第 32 行的幂等说明）。
  "023_dataset_snapshot_batch.sql"
  # 025_stg_diagnosis 是诊断的 STG 表（源 patient_info_diagnosis）。
  # **必须自动建**：诊断一直在源库里，但 007~024 从未镜像它，于是队列检索里
  # diagnosis 硬编码为 null、页面显示「—」——医生看到的是「这个人没有诊断」，
  # 而真相是「我们没搬」。缺表时 STG 抽取通道会在执行期才报「表不存在」，
  # 而队列页照旧正常显示（只是诊断列全空），属于最难发现的一类缺失。
  # 纯建表、不重建既有表、不改数据，故没有任何理由延迟执行。
  "025_stg_diagnosis.sql"
  # 026_fact_diagnosis 是诊断事实表。
  # **必须自动建**：FactDiagnosisLoader 的 REPLACE INTO 显式写全部列，
  # 缺表时事实装载通道在执行期直接失败（不是证据缺失，是功能不可用）。
  # 与 025 是「源表镜像 + 事实落地」一组，必须一起就位：
  # 只有 025 没有 026，队列页的诊断列照旧全空，看起来像「源库没诊断」。
  # 纯建表、不重建既有表、不改数据，故没有任何理由延迟执行。
  "026_fact_diagnosis.sql"
  # 027 是权限管理的三张实体表：课题成员、数据集授权、操作审计。
  # **必须自动建**，理由比 021/022 更硬：应用侧的 UserService 一启动就会读
  # job_sys_user 并 JOIN 成员表；缺表不是「功能缺失」而是登录后第一屏就报错，
  # 而登录页是唯一入口，现场会表现为「进不去系统」。
  # 纯建表、不重建既有表、不改数据，故没有任何理由延迟执行。
  # 序列里缺 024 不是漏登记：024 含 UPDATE（数据纠正），按下面「可选脚本」一段
  # 确立的规矩登记在 OPTIONAL_SQL_FILES。清单内一律按编号升序——
  # 顺序即依赖顺序，一旦乱序，「按编号升序执行」这条约定就没人能靠阅读验证。
  "027_rbac.sql"
  # 028 是科研主题的五张表：主题树、标签字典、主题↔标签、主题↔课题、成果。
  # **必须自动建**：主题页在缺表时走 degraded 降级（不崩），但「降级」意味着
  # 首次打开看到的是一句「表不可读」的提示，而不是「还没有主题」——
  # 现场会先怀疑是功能坏了，再来查脚本，白跑一趟。
  # 纯建表 + 种子数据（3 个一级方向、5 个常用标签），不碰任何既有表。
  "028_topics.sql"
  # 029 是课题五步的证据表（research_project_step）。
  # **必须自动建**：课题工作台的「定变量 / 出表 / 出包」三步的完成状态
  # 此前只存在浏览器 localStorage 里——换台机器就没了，两个研究者看到的
  # 进度还不一样。缺表不会让页面报错（ProjectService 会降级返回 degraded），
  # 而是让这三步静默退回自报，正是我们要消掉的那类「看起来有进度」。
  # 纯建表、不重建既有表、不改数据，故没有任何理由延迟执行。
  "029_project_step.sql"
  # 030 是通知与提醒的三张表：站内通知、提醒规则、通知通道。
  # **必须自动建**：站内通知在侧栏没有角标，缺表时页面显示空收件箱，
  # 用户会以为「本来就没有通知」——那是静默失效，比报错难发现。
  # 种子含站内/短信/邮件三条通道与四条常用规则；短信通道 dry_run=1（演练），
  # 不配 endpoint 就不会有任何外发，所以默认建出来是安全的。
  "030_notify.sql"
  # 031 是多数据库连接配置的登记表（job_datasource）。
  # **必须自动建**：设置页的「数据源配置」区块一进页面就查这张表。
  # 缺表时该区块显示「配置表不可读」，而运行态与部署约束照常显示 ——
  # 一条局部错误出现在一个看起来正常运行的页面上，最容易被当成小问题搁置。
  # 纯建表 + 一行本实例的留存记录，不参与任何实际连接。
  "031_datasource.sql"
  # 032 给课题的队列快照补 snapshot_batch 与 cohort_bind_time 两列。
  # **必须自动建**：这两列是「用课题快照出表/出图」可复现的唯一依据 ——
  # 不建列，ProjectService.get 的查询会直接报 Unknown column，课题工作台与
  # 所有口径条一起打不开（不像 029 那样能降级）。而它只是两列可空列，
  # 不重建表、不动数据，自动执行没有风险。
  "032_project_cohort_batch.sql"
  # 033 是首页三件套：用户偏好、保存的检索条件、管理员运营内容。
  # **必须自动建**：缺表时首页与设置页都走 degraded（不崩），
  # 但「降级」意味着个性化设置一律保存失败，而用户看到的是"点了没反应"——
  # 这类静默失效比报错难发现，也最容易让甲方判定"这条需求没做"。
  # 纯建表 + 一条公告种子（说明该区域由谁维护），不碰任何既有表。
  "033_home.sql"
  # 034 是通知引擎的三件落地件：回执四列、用户偏好表、账号联系方式两列，
  # 外加两条里程碑规则种子。**必须自动执行**：回执四列一旦缺，
  # NotifyEngine 落库的 INSERT 会直接报 Unknown column（不是降级，是投递全失败）；
  # 而偏好表与 mobile/email 列缺失会让「关掉的短信还在发」「取不到号就静默丢弃」重现。
  # 三件事都是加列/建表 + 两条规则种子，可重复执行由 DbInit 的列存在检查保证。
  "034_notify.sql"
  # 035 是标签三类对象（主题/课题/数据集）与主题↔数据集关联。
  # **必须自动建**：TopicService 的标签读写已切到新表，缺表时主题页的
  # 「标签」与「数据集」两块会整块降级 —— 主题树本身还能看，但打标一律失败，
  # 而打标的失败提示只有一句「保存失败」，现场会当成偶发问题重试。
  # 纯建表 + 一段老表迁移（NOT EXISTS，可重复执行），不 DROP 老表。
  "035_tags.sql"
  # 036 是 ETL 运行控制：任务级启停表 + 研究步骤的计划日期列。
  # **必须自动执行**：缺 job_etl_task_ctrl 时 ETL 控制页显示「不可读」，
  # 而暂停/恢复是运维在源库维护期间的唯一刹车；缺 plan_date 时
  # 里程碑扫描与工作台的排期输入都无从落库（会报 Unknown column）。
  # 纯建表 + 一条可空列 + 一个索引，不改既有列。
  "036_etl_ctrl.sql"
  # ---------- 并行线补登：自助图件纳入研究包 ----------
  # 037 不是本批次（T06–T09）的产物，是并行「自助可视化 → 研究包」线留下的
  # 孤儿脚本：文件已落盘（mysql + dm 两份），但没登记进本清单，
  # SqlManifestTest.noOrphanScripts 因此必红 —— 那个断言的作用正是
  # 「脚本存在但不会被执行」，现场表现是 GET /api/pack/tasks 报
  # Unknown column 'extra_figures_json'，而新装库一切正常。
  # 这里只做登记（一条可空 ALTER，无新表），不改脚本内容；
  # 若并行线自己补登，两边会各插一行同名项 —— 需由主理人合并时去重。
  # ⚠️ 数组元素之间用空白分隔，**不能写逗号**。加了逗号后 bash 会把
  #    037_pack_extra_figures.sql, 整个当成文件名（逗号成了元素内容的一部分，
  #    不是分隔符），于是 check_sql_manifest 判它「不存在」、部署在第 3 步硬失败。
  #    B 院现场就撞过这一条：SQL 文件明明在包里，却报「SQL 清单里登记的脚本不存在」。
  "037_pack_extra_figures.sql"
  # 038 是变量字典覆盖层（research_variable_def）：只覆盖 dim_item 已有变量的
  # 显示名/单位/分组/排序/是否启用，不新增变量、不改任何既有表。
  # 缺这张表不会 500 —— VariableDefService 会降级成「按代码内置口径」，
  # 变量字典页与升级前完全一致。但那意味着「运营改过的名字一个都不生效」，
  # 而页面上没有任何东西提示这件事，故必须自动执行。
  "038_variable_def.sql"
  # 040 是文献库（research_literature）：离线导入的文献元数据。
  # **必须自动建**：新装库装完就该有这个模块的入口，而不是让管理员先发现
  # 「上传报错」再去翻文档找脚本。纯建表，不含任何 INSERT，跑空库也安全。
  # 表空时页面显示「库中暂无文献，请联系管理员导入」，不是 500。
  # 种子数据（041_literature_seed.sql）**不在本清单**：722 条 INSERT 属于
  # 内容而非结构，且各院要导入的学科范围不同，必须由管理员按需执行。
  "040_literature.sql"
  # 042 是课题伦理字段（research_project 加 7 列 + 一条索引）。
  # **必须自动执行**：伦理状态是课题的合规属性，缺了它课题页保存会 400
  # （ProjectService 会因列不存在而报错），而不是「降级成没有伦理信息」。
  # 纯 ALTER ADD COLUMN 带 DEFAULT，存量行不需要回填，跑旧库也安全；
  # 末尾那条 UPDATE 只把「已有批件号且从未被人工改过」的课题推断为 approved，
  # 其余保持 not_submitted 由人工核对（见脚本内注释）。
  "042_project_ethics.sql"
  # 043 是课题伦理与方案修订记录（research_project_ethic_revision）。
  # **必须自动执行**：伦理变更要留痕，缺这张表则「改过两版」与「改过一版」
  # 在库里长得一样 —— 而那正是审计要回答的问题。
  # 纯建表 + 一条唯一键，不含 INSERT，跑空库也安全。
  "043_ethic_revision.sql"
  "044_etl_gateway.sql"
  "045_gateway_record_key.sql"
  "046_research_data_entry.sql"
  # 047 修正 RULE-DQ-ALERT 的收件人（@owner → @admins）。
  # **必须自动执行**：030 的规则种子是 INSERT ... WHERE NOT EXISTS，
  # 已经装过 030 的库不会重跑种子，只改种子等于「新库对、老库照旧」。
  # 而老库上这条规则是真死的：DqRunner 的 ctx 没有 projectCode，
  # @owner 永远解析为空、通知一条都发不出去（无异常、只多一条 warn）。
  # 纯 UPDATE + WHERE 带旧值条件，可重复执行。
  "047_notify_fix_dq_receivers.sql"
  # 048 是伦理批件到期提醒规则（RULE-ETHIC-DUE / RULE-ETHIC-OVERDUE）。
  # **必须自动执行**：伦理批件过期后继续做研究属于违规，而全仓此前没有任何
  # 扫描器看 ethic_expire_date —— 过期了没人知道。EthicScanner 每日 08:00 扫。
  # 纯 INSERT + UPDATE（幂等），不建表。
  "048_ethic_notify_rules.sql"
  # 049 把里程碑临期提醒按剩余天数分三档（4-7 天 INFO / 1-3 天 WARN / 今天到期 WARN+兜底）。
  # **必须自动执行**：分档前「还有 7 天」与「明天到期」同级同事件，紧迫度没有梯度；
  # 而 030/034 的种子对已部署库不生效，不执行这条老库仍是单档。
  # 纯 INSERT + UPDATE（幂等），不建表。
  "049_milestone_tiers.sql"
  # 052 追平 fact_diagnosis 两个主要诊断标志的列注释（2026-12 口径改造）。
  # **必须自动执行**：它只改列注释，无结构变更、无数据变更、可重复执行，
  # 所以延迟执行没有任何好处，而漏跑会让旧注释（「is_primary = 源 diag_type_name
  # 为主要诊断」）留在库里——那句在 B 院已经不成立（该取值 0 行），
  # 下一个人会照着它去「修」一个不存在的判据，正好把 bug 装回来。
  # ⚠ 它**不改**任何 flag 的值：存量库的 is_primary_final 重算必须清空消费水位线
  #   后重跑装载，见 docs/1.11.0-升级作业单-主要诊断口径.md。
  # 不进 KEY_TABLES：052 不建表。
  "052_diag_primary_semantics.sql"
  "053_baseline_snapshot.sql"
  "054_study_examples.sql"
)
# 可选脚本：**刻意不放进 SQL_FILES**，部署时绝不自动执行。
#
# 017_perf_index.sql 是查询侧索引补丁。它会在大表上建索引 ——
# fact_observation 是 1,812 万行 / 8 GB，CREATE INDEX 本身是一次
# 全表扫描 + 排序，在部署时段跑会长时间占满 I/O；
# 更关键的是「加索引是否划算」取决于该院实际的查询/装载频率比，
# 不是安装时能判断的事。故必须由运维在低峰期显式执行并对比吞吐。
#
# 若将来某份脚本既安全又必需，仍应加入 SQL_FILES 并同步 KEY_TABLES
# 与 tools/pack.js 的 expected 清单。
OPTIONAL_SQL_FILES=(
  "017_perf_index.sql"
  # 051 是方向 C（消费水位线区间取数）配套的索引补丁。
  # 为什么必须随包交付：13 张 STG 表里只有 LIS 表有 (load_batch, id) 索引，
  # 其余 12 张的唯一键是 (src_record_id, load_batch) —— load_batch 在第二列，
  # 用不上。改成区间取数后，每次装载会有 3 次全表扫
  # （统计 / 清理本批 / 读本批），观测表 1,753 万行上必然顶穿
  # JDBC 的 socketTimeout=15000。LIS 当年缺此索引就是「第一批就 Socket error」。
  # 为什么仍不自动执行：与 017 同理 —— 大表 CREATE INDEX 是一次全表扫 + 排序，
  # 且「是否划算」取决于该院查询/装载频率比，必须运维在低峰期
  # 逐条执行并对比装载吞吐。
  # ⚠ 与 017 的关键差别：017 是「可选优化」，051 是「方向 C 生效的前提」。
  #    不跑 051，功能是对的，但每次装载都会全表扫，现场表现为超时失败。
  "051_etl_batch_index.sql"
  # 018 是一次性数据修复，内含真实 DELETE 语句（清理跨批次重复行）。
  # 绝不自动执行：它是否该跑、在哪些表上跑，取决于该院的重复形态，
  # 属于需要运维先看预演结果再决定的操作。随包交付仅为留档与复发时重跑。
  "018_factor_batch_dedup.sql"
  # 020 是**存量库升级**脚本：把 7 张事实表的主键去掉 load_batch。
  # 不自动执行有三个理由：
  #   ① 全新库不需要 —— 005 建表时主键已不含 load_batch，跑了只是白重建一遍表；
  #   ② 要重建整张表（合计 2,700,084 行 / 2.4 GB），必须在维护窗口内、并先停 ETL；
  #   ③ 必须先确认业务键重复为 0，否则 ADD PRIMARY KEY 会失败。
  # 但「不自动执行」不等于「可以忘」：漏跑会让 REPLACE INTO 按含批号的旧主键判重，
  # 跨批重复静默回归。StartupVerifier 已加主键自检，未迁移会拒绝启动。
  "020_fact_pk_drop_batch.sql"
  # 024 是一次**数据纠正**，故不进 SQL_FILES：
  # 它把 dim_stay.is_planned / is_readmit_48h 的默认值从 '0' 改成 NULL，
  # 并把存量那 6,623 行的 '0' 置空（这两列装载器从未写过，全是建表默认值）。
  # 含 UPDATE，按本文件「可选脚本」一段确立的规矩，DML 一律由运维看过预演再跑。
  # 不跑不会让功能报错，但宽表导出会继续把「未知」当成「否」。
  "024_stay_flags_unknown.sql"
  # 039 是 **v1.4.8 升级到 B 院专用的一次性处置**：清掉旧口径留下的
  # 12 条 id 类型水位线 + 13 张 STG + CORE/DERIVED 层，让新游标从零全量重搬。
  #
  # **绝不能自动执行**——它含 30 条 TRUNCATE：
  #   ① 全新库不需要：表本来就是空的，跑了只是白空转；
  #   ② 存量库跑了会**删数据**：若某个已上线的库不清水位线、直接重跑，
  #      这份脚本会把它的 STG 与事实层清空，只能靠重搬恢复（数小时）；
  #   ③ 是否该跑取决于「水位线是不是旧口径留下的」这个判断，
  #      而那个判断要人对照 039 脚本头部的取证 SQL 逐条看，装不出来。
  #
  # 但它又不能不出现在包里：v1.4.7 及更早的现场必然带着错误水位线，
  # 升级到 v1.4.8 时 read() 会因 watermark_type 由 id 变 time_id 而
  # 抛「类型不符，拒绝续跑」——这正是设计意图（宁可停下也不静默错位），
  # 必须有一份配套脚本告诉现场「该清哪些、清完怎么核对」。
  #
  # 只有 dm 侧有这一份：MySQL 侧（A 院）的源 id 是 BIGINT 自增，
  # 没有 UUID 混入问题，游标口径不变。
  "039_v148_full_reload_prep.sql"
  # 041 是文献库的种子数据（722 条真实文献，Europe PMC 抓取）。
  #
  # **绝不能自动执行**——它不是建表，是 722 条 INSERT：
  #   ① 全新库跑了，管理员第一次打开文献页就会看到 722 条别人挑的文献，
  #      而他会以为是本院的数据，分不清哪些是「平台带的样例」；
  #   ② 各院要导入的学科范围不同（有的做脓毒症、有的做 AKI、有的只做
  #      COVID 后遗症），铺一批通用文献只会让「先删掉再导自己的」变成第一步；
  #   ③ 它 2.7 MB / 722 条语句，装机日志会被淹掉，而这一步本来是「可选」的。
  #
  # 那为什么还要随包交付：内网没有出网通道，抓取脚本跑不了。
  # 若完全不带数据，管理员装完只能看到一个空库，而「空库」与
  # 「导入通道坏了」在页面上长得一样。带上它，现场才有东西可试通流程。
  # 正确用法写在这份脚本的文件头：管理员按需 `DbInit --exec`，
  # 或干脆走页面上传（推荐，会留导入批次号）。
  "041_literature_seed.sql"
  # 050 是 ETL 搁浅的**只读诊断**脚本（6 条判据），不含任何 DDL/DML。
  #
  # **不自动执行**：它只 SELECT，跑不出"诊断结果"给谁看——装机时没有搁浅数据，
  # 跑完只会打印一堆 0 行，然后被当成"已检查、没问题"。
  # 它的正确用法是**故障时手工执行**：现场出现"样本量明显变小"时，
  # 由运维对着输出逐条判读（判据 1/4 不为 0 就是有问题）。
  #
  # 为什么仍要随包交付：内网没有出网通道，也没法临时拷文件进去。
  # 现场出问题时，若包里没有这份脚本，运维只能凭记忆手写 SQL ——
  # 而这里每条判据的口径（尤其判据 4 只数非 stg_ 通道、判据 6 看值不看 type）
  # 都是踩过坑才定下来的，凭记忆写必然走样。
  "050_stranded_check.sql"
)

# ---------- 1. 环境检查 ----------
step "环境检查（Java / 数据库 / 部署方式）"

# jar 是部署的核心产物，缺了后面全都白走
if [ ! -f "$JAR" ]; then
  err "缺少后端产物（找过 app/app.jar 与 target/app.jar）"
  err "  交付包应包含 app/app.jar；若从源码构建，请先在源码目录执行 mvn clean package"
  exit 1
fi
info "后端产物: $JAR（$(du -h "$JAR" 2>/dev/null | cut -f1)）"

# 外部依赖预检：缺 awl/unzip 等工具的表现是「无可用通道」「配置读不到值」，
# 与真实原因对不上，故在部署方式判定之前就报出来（见 dep_check）。
dep_check

# 部署方式自动探测：有 Docker 则用容器（限流更可控），否则 java -jar 直连。
# ⚠️ 必须排在 Java 版本检查之前：容器模式下服务由镜像内的 JRE 21 运行，
#    宿主机装的是 Java 8 也不影响启动。原先把 Java 检查放在前面，
#    现场某台已装 Docker、但宿主 Java 只有 8 的机器会被直接拦死，
#    而那台机器本来走容器就能装成 —— 拦错的代价比放行大。
DOCKER_USABLE="no"
DOCKER_OK="no"
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  DOCKER_OK="yes"
fi

# 容器模式是否真的可行：Docker 可用只是必要条件，还得有镜像。
#
# ⚠️ 现场实测（NWSC-ICU-04）暴露过一个选错路的问题：
#    这台机器 Docker 可用、包里却**没有** image/*.tar，而包内自带的 JRE 21
#    刚刚已经解压成功、直连完全可用。但原来的判定只看「有没有 Docker」，
#    于是选了容器模式，一路走到第 4 步才报「本地不存在镜像」——
#    把一条本来能跑通的路自己堵死，还白绕了一圈。
#    故这里必须把「镜像从哪来」一并算进去：
#      本地已有该镜像        -> 容器模式可行
#      包内带 image/*.tar     -> 容器模式可行（启动时导入）
#      两者都没有            -> 容器模式不可行，不要选它
#    唯一的例外是用户显式 --docker：那是明确指令，按用户说的做。
IMG_READY="no"
if [ "$DOCKER_OK" = "yes" ]; then
  # 版本号就地读 VERSION.txt，不引用后面的 IMAGE_TAG ——
  # 那个变量在容器分支里才赋值，此处提前用会退化成写死的版本号，
  # 版本一升就把「镜像已在本地」误判成「没有镜像」。
  _tag="$(sed -n 's/^version[[:space:]]*=[[:space:]]*//p' "$ROOT/VERSION.txt" 2>/dev/null | head -1)"
  if [ -n "$_tag" ] && docker image inspect "zing-ccr-platform:v$_tag" >/dev/null 2>&1; then
    IMG_READY="local"
  elif ls -1 "$ROOT"/image/*image*.tar "$ROOT"/image/*.tar >/dev/null 2>&1; then
    IMG_READY="package"
  fi
fi

if [ "$FORCE_MODE" = "direct" ]; then
  MODE="direct"
  warn "已按 --direct 强制直连部署（java -jar），不使用 Docker"
  if [ "$DOCKER_OK" = "yes" ]; then
    warn "  本机 Docker 可用，但被显式跳过；容器化的限流（--memory 4g --cpus 2）不会生效"
  fi
elif [ "$DOCKER_OK" = "yes" ] && [ "$IMG_READY" = "no" ] && [ "$FORCE_MODE" != "docker" ]; then
  # Docker 有、镜像没有：不要选容器模式。这正是 NWSC-ICU-04 遇到的情形。
  MODE="direct"
  warn "Docker 可用，但本机没有镜像、包内也没带 image/*.tar —— 容器模式走不通，改用直连（java -jar）"
  warn "  这不是降级：包内自带 JRE 21，直连能正常跑起来，功能完全一致。"
  warn "  若之后想改回容器模式，把基础镜像 docker load 进来并构建镜像即可。"
elif [ "$DOCKER_OK" = "yes" ]; then
  DOCKER_USABLE="yes"
  MODE="docker"
  if [ "$IMG_READY" = "package" ]; then
    ok "Docker 可用，将使用容器部署（包内带镜像文件，启动前会先导入）"
  else
    ok "Docker 可用，将使用容器部署（--memory 4g --cpus 2 限流）"
  fi
  # 容器重启后不自愈的前提是 docker 服务本身随开机启动。
  # 手工起过 dockerd、或用 podman 兼容层的机器很常见，这里只提示不改系统。
  if command -v systemctl >/dev/null 2>&1; then
    if ! systemctl is-enabled docker >/dev/null 2>&1; then
      warn "docker 服务未设为开机启动：服务器重启后容器不会自动拉起"
      warn "  处理：systemctl enable --now docker"
    fi
  fi
  # cgroup 内存限制是否真的生效（麒麟 ARM / 手改内核参数的机器高发）
  if cgroup_memory_ok; then
    info "cgroup memory 子系统可用，--memory 4g 会真正生效"
  else
    warn "内核未启用 cgroup memory：--memory 4g 会被静默忽略（只告警不加限）"
    warn "  ETL 可能撑爆宿主机并拖慢同机院方数据库（方案 §3.5.3）。"
    warn "  cgroup v1：/etc/default/grub 加 cgroup_enable=memory swapaccount=1 后重启；"
    warn "  cgroup v2：确认 systemd.unified_cgroup_hierarchy=1 且 docker 使用 v2。"
  fi
else
  MODE="direct"
  if [ "$FORCE_MODE" = "direct" ]; then
    :   # 已在上面提示过，此处不重复
  elif command -v docker >/dev/null 2>&1; then
    warn "检测到 docker 命令但无法连接守护进程，改用内网直连部署（java -jar）"
  elif command -v podman >/dev/null 2>&1 || command -v isula >/dev/null 2>&1; then
    # 信创环境常只给 podman / iSulad（麒麟自带），它们不是 docker 的等价替代：
    # 本项目的 run.sh / install.sh 用的是 docker CLI 语义（--memory --cpus --env-file）。
    warn "检测到 podman / iSulad 但没有可用的 docker：本项目按 docker CLI 编写，不做自动转换"
    warn "  （--memory/--cpus/--env-file 的语义与容器的重启策略在两者上并不一致，"
    warn "   自动转换出的容器往往「起来了但限流没生效」，比装不上更难发现）"
    warn "  二选一：① 装 docker-ce/docker.io，重跑本脚本；② 确认宿主机有 Java 21 后走直连"
  else
    warn "未安装 Docker，改用内网直连部署（java -jar）"
  fi
  warn "直连模式无法限流：请自行确认本机内存与 CPU 余量，ETL 会与院方数据库抢同一台机器"
fi

# ---------- 系统体检（NTP / 防火墙 / KySec / locale） ----------
# 这四项都是「不影响本次启动，但会在夜里 ETL 跑挂后让数据静默错误」的问题。
# 全是只读探测，不修改系统。

# 1) 时钟同步。ETL 窗口 01:00–06:00 按本地时钟，时钟漂移 > 几分钟时，
#    「补数」「按天去重」「时序指标的对齐」都会错位，而数据本身看不出异常。
if command -v timedatectl >/dev/null 2>&1; then
  if ! timedatectl show -p NTPSynchronized --value 2>/dev/null | grep -q '^yes$'; then
    warn "系统时钟未开启 NTP 同步：ETL 窗口按本地时钟，漂移会让时序数据错位"
    warn "  处理：timedatectl set-ntp true（若医院内网有 NTP 服务器，先改 /etc/systemd/timesyncd.conf）"
  fi
fi

# 2) 防火墙放行 2003。麒麟默认 firewalld 拦一切，Debian 默认无规则 ——
#    「服务起了但浏览器连不上」是现场最常见的报障。只探测，不改规则。
if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
  if ! firewall-cmd --list-ports 2>/dev/null | grep -qw "${APP_PORT}/tcp"; then
    warn "firewalld 运行中，且 ${APP_PORT}/tcp 未在放行列表：外部可能连不上"
    warn "  放行：firewall-cmd --permanent --add-port=${APP_PORT}/tcp && firewall-cmd --reload"
  fi
fi

# 3) KySec 执行控制（麒麟特有）。开启后可能拦「从非白名单路径执行 java -cp /tmp/...」，
#    使本机无客户端时 DbInit 的 JDBC 兜底通道失效，报错却只是「无可用通道」。
if [ -f /sys/kernel/security/kysec/status ] 2>/dev/null; then
  _kysec="$(cat /sys/kernel/security/kysec/status 2>/dev/null || true)"
  case "$_kysec" in
    *enforc*|*Enforc*|1)
      warn "检测到 KySec 执行控制已开启（$_kysec）：本机无 mysql/disql 客户端时，"
      warn "  DbInit 兜底通道用 java -cp 从临时目录执行，可能被 KySec 静默拦截。"
      warn "  处理：把 $ROOT 加入 KySec 白名单，或先装好客户端（mysql / disql）。"
      ;;
  esac
fi

# 4) locale 必须是 UTF-8 系。disql 读含中文注释的 SQL 时按客户端 locale 转码，
#    缺 zh_CN.UTF-8 时建表注释会变成乱码（数据正确、注释错），极难排查。
if ! locale 2>/dev/null | grep -qiE 'utf-?8'; then
  warn "系统 locale 不是 UTF-8 系（当前 LANG=${LANG:-未设置}）：达梦 disql 执行含中文的 SQL 可能乱码"
  warn "  处理：export LANG=zh_CN.UTF-8（或 C.UTF-8）后重跑本脚本"
fi

# ---------- Java 版本检查 ----------
# 解析 `java -version` 的主版本号。注意 Java 8 及更早用 "1.8.0_402" 形式，
# 主版本号在**第二段**；只取第一个数字段会把 1.8 判成 1。
#   "1.8.0_402" -> 8    "11.0.20" -> 11    "21.0.2" -> 21
java_major(){
  local raw ver first rest major
  # JAVA_CMD 可显式指定 java 可执行文件：现场常有多个 JDK，
  # 默认 PATH 里的 java 是 8，而 21 装在 /opt 或 /usr/lib/jvm 下没进 PATH。
  # 不改系统切换（update-alternatives 会影响机器上其他服务），只让本脚本用 21。
  raw="$("${JAVA_CMD:-java}" -version 2>&1 | head -1)"
  # 先取出引号内的整串（可能带 -ea / -LTS 后缀），再按 . 切分。
  # 不在这一步用字符类限制：字符类写 [0-9._-] 时 - 会被当成范围，
  # 且 "1.8.0_402-ea" 里的字母会直接被排除导致匹配不到。
  ver="$(printf '%s' "$raw" | sed -n 's/.*"\([^"]*\)".*/\1/p')"
  [ -n "$ver" ] || return 1
  # 只保留开头的数字/点段（去掉 -ea 之类后缀，避免污染后续判断）
  ver="$(printf '%s' "$ver" | sed -n 's/^\([0-9][0-9.]*\).*/\1/p')"
  [ -n "$ver" ] || return 1
  first="${ver%%.*}"
  if [ "$first" = "1" ]; then
    # Java 1.x 形式：主版本号在第二段（1.8.0_402 -> 8）
    rest="${ver#*.}"
    major="${rest%%.*}"
  else
    major="$first"
  fi
  case "$major" in
    ''|*[!0-9]*) return 1 ;;
  esac
  printf '%s' "$major"
}

# ---------- 包内自带的 JDK 21（离线现场的兜底） ----------
# 【为什么要带一份 JRE 进交付包】
# 现场可能是这样的：没有外网、本机所有镜像里的 Java 都是 1.8、
# 宿主机也没装 JDK 21。此时容器模式（要拉基础镜像）与直连模式（要 Java 21）
# 会同时堵死，而这不是操作问题，是环境里根本没有可用的 21。
# 包里带一份官方 Temurin 21 JRE 只需 +50 MB，解压即可用 ——
# 不装进系统路径、不改默认 java、不影响机器上其他服务。
#
# 只在「确实没有 21」时才解压并使用；本机已有 21 就完全不碰它，
# 避免在正常环境里白白多展开 200 MB。
bundle_java(){
  local d name f bin cur
  for d in "$ROOT/jre"; do
    [ -d "$d" ] || continue
    # 优先按 JRE.txt 的登记名，避免升级换文件名后找不到
    name=""
    if [ -f "$d/JRE.txt" ]; then
      name="$(sed -n 's/^file=//p' "$d/JRE.txt" 2>/dev/null | head -1)"
    fi
    if [ -n "$name" ] && [ -f "$d/$name" ]; then
      f="$d/$name"
    else
      f="$(ls -1 "$d"/*.tar.gz 2>/dev/null | head -1)"
    fi
    [ -n "${f:-}" ] || continue

    # 解压到包内 .jre/（与包同卷，避免 /tmp 空间不足 —— JRE 展开约 160 MB）
    # 判「是否已解压」用 -f 而不是 -x：某些解压工具（含从 Windows 拷来的 tar）
    # 不保留权限位，用 -x 判断会把「已解压但没执行位」当成没解压，反复重解；
    # 更糟的是解压后仍无执行位，后续直接跑会报 Permission denied。
    if [ ! -f "$d/.jre/bin/java" ]; then
      info "本机无 Java 21，正在解压包内自带的 JDK 21（约 160 MB，仅首次）..."
      mkdir -p "$d/.jre"
      if ! tar -xzf "$f" -C "$d/.jre" --strip-components=1 2>/dev/null; then
        warn "包内 JRE 解压失败：$f（文件可能不完整，校验：sha256sum -c sha256.txt）"
        return 1
      fi
    fi

    bin="$d/.jre/bin/java"
    [ -f "$bin" ] || { warn "包内 JRE 解压后找不到 bin/java"; return 1; }
    # 无条件补执行位：即使 tar 保住了权限，这一步也无害；
    # 权限丢失时（U 盘拷贝、Windows 中转）则正好把问题修掉。
    chmod +x "$bin" 2>/dev/null || true

    # 版本判定优先读 release 文件，而不是执行 java -version。
    # 理由：release 是 JDK 自带的权威元数据（内容形如 JAVA_VERSION="21.0.13"），
    # 读它不受「能否执行」影响 —— noexec 挂载、跨平台拷包、误改权限等情况下，
    # 执行会失败但 release 仍读得到，据此能给出准确判断而不是误报「不是 21」。
    # 执行式探测仍保留为兜底：release 缺失（被裁剪过的 JRE）时才用它。
    cur=""
    if [ -f "$d/.jre/release" ]; then
      cur="$(sed -n 's/^JAVA_VERSION="\([0-9]*\).*/\1/p' "$d/.jre/release" 2>/dev/null | head -1)"
    fi
    if [ -z "$cur" ]; then
      cur="$(java_major "$bin" 2>/dev/null || true)"
    fi

    if [ -n "$cur" ] && [ "$cur" -ge 21 ] 2>/dev/null; then
      ok "使用包内自带的 JDK $cur（$bin）"
      # 把已确认的版本回传给调用方：调用方不必再用 java -version 复判。
      # 复判会在 noexec / 跨平台等情况下失败，从而把刚确认好的 21 又判成「没有」。
      BUNDLE_JAVA_VER="$cur"
      return 0
    fi
    warn "包内 JRE 实测版本为 ${cur:-未知}，不是 21，忽略它"
    return 1
  done
  return 1
}

JAVA_VER=""
# 先看显式指定的 JAVA_CMD，再看 PATH 上的 java。
# 注意：容器模式下也要探测 —— DbInit 的 JDBC 通道靠它，且若宿主机有 21，
# 就能在「镜像建不出来」时给出直连这条真实可用的路。
if [ -n "${JAVA_CMD:-}" ] && [ -x "${JAVA_CMD}" ]; then
  if JAVA_VER="$(java_major)"; then
    ok "使用指定的 JDK：$JAVA_CMD（Java $JAVA_VER）"
  else
    warn "无法从 $JAVA_CMD 解析出版本，继续"
  fi
elif command -v java >/dev/null 2>&1; then
  if ! JAVA_VER="$(java_major)"; then
    warn "无法解析 Java 版本，继续（若启动报 UnsupportedClassVersionError 请升级到 21）"
  fi
fi

# 宿主机没有 21（或压根没有 java）时，用包内自带的那份。
# 这一步是把「没 21 就装不上」变成「没 21 也能装」的关键。
if [ -z "$JAVA_VER" ] || [ "$JAVA_VER" -lt 21 ] 2>/dev/null; then
  if bundle_java; then
    JAVA_CMD="$ROOT/jre/.jre/bin/java"
    # 采用 bundle_java 已确认的版本号，不再复判：
    # 复判要执行 java -version，在 noexec 挂载或跨平台解压后会失败，
    # 于是刚确认好的 21 又被判成「没有」，后面直接报「装不上」。
    JAVA_VER="${BUNDLE_JAVA_VER:-21}"
    ok "包内 JDK 已就绪：Java $JAVA_VER（$JAVA_CMD）"
  fi
fi

if [ -z "$JAVA_VER" ]; then
  # 走到这里 = 本机无 java、且包里也没带 JRE。
  if [ "$MODE" = "direct" ]; then
    err "未找到可用的 Java。直连模式要求 JDK/JRE 21（jar 以 Java 21 编译）。"
    err "  本包内也没有自带 JRE（image/ 与 jre/ 都空）—— 这份包不完整。"
    err "  二选一："
    err "    ① 装一个 JDK 21（只需解压，不必动系统默认 java）："
    err "         tar -xzf <jdk21.tar.gz> -C /opt && bash $0 --direct JAVA_CMD=/opt/<解出的目录>/bin/java"
    err "    ② 找打包方要带 jre/ 的完整包"
    exit 1
  fi
  warn "宿主机未安装 java，包内也没带 JRE。容器模式不影响服务启动（镜像内已含 JRE 21），"
  warn "  但数据库初始化的 JDBC 兜底通道（tools/db-init）不可用，需靠本机 mysql/disql 客户端。"
elif [ "$JAVA_VER" -lt 21 ]; then
  # 容器模式：服务由镜像内的 JRE 21 运行，宿主机版本不影响。
  if [ "$MODE" = "direct" ]; then
    err "Java 版本为 $JAVA_VER，直连模式要求 21（低版本会报 UnsupportedClassVersionError）。"
    err "  本包内也没有自带 JRE 可用。处理二选一："
    err "    ① 装 OpenJDK 21 后用 --direct JAVA_CMD=<路径>/bin/java 指定它"
    err "    ② 装 Docker 改走容器模式（镜像内已含 JRE 21）"
    err "  若机器上其实装了 21 但不在 PATH，先跑：sh $ROOT/find-java21.sh"
    exit 1
  fi
  warn "宿主机 Java 版本为 $JAVA_VER（低于 21）。容器模式服务不受影响（镜像内已含 JRE 21）。"
  if [ "$JAVA_VER" -lt 8 ]; then
    warn "  Java 低于 8，数据库初始化的 JDBC 兜底通道不可用（DbInit 以 Java 8 目标编译）。"
    warn "  建表只能靠本机 mysql 客户端 / 达梦 disql；两者都没有时第 3 步会停手并给手工指引。"
  else
    info "  JDBC 兜底通道可用（DbInit 已按 Java 8 目标编译，$JAVA_VER 可运行）。"
  fi
else
  ok "Java 版本 $JAVA_VER"
fi

# ---------- 2. 生成外挂配置与密钥 ----------
step "生成外挂配置与脱敏密钥"

# ---------- 包内参数文件：问一次就够 ----------
# 交互式答过的项写回 $ROOT/ccr-install.conf，重跑自动读取，不必再敲一遍。
# 能放在包内是因为交付包的顶层目录固定叫 zing-ccr（规范 §2.4）：升级时
# `unzip -o` 覆盖到同一个目录，这个文件不会被丢；而带版本号的旧目录会。
# 文件名与 setup.sh、ccr-install.conf.example 保持一致，现场只需认一个名字。
# 只读本脚本自己写的这一个文件，不去扫描目录里任意 .env：脚本常以 root 跑，
# 不能因为同目录存在某个可疑文件就把它 source 进来。
ANSWER_FILE="$ROOT/ccr-install.conf"
# 兼容历史位置，避免「已经从包里填过、升级后又要重填一遍」：
#   ① 上一版写在包内：<ROOT>/install.conf
#   ② 上一版写在包外上一级：<父目录>/ccr-install.conf
#   ③ 带版本号旧目录：与 zing-ccr 平级（也在 <ROOT>/ 下面，取决于解压方式）
#      ⚠️ 旧目录是 zing-ccr 的**兄弟**（都是解压到同一父目录得到的），
#         所以必须同时找 <父目录>/zing-ccr-platform-v*，只找 <ROOT>/ 下的会漏。
_ans_files="$ANSWER_FILE"
_ans_files="$_ans_files $ROOT/install.conf $(dirname "$ROOT")/ccr-install.conf"
for _f in "$ROOT"/zing-ccr-platform-v*/install.conf \
          "$ROOT"/zing-ccr-platform-v*/ccr-install.conf \
          "$(dirname "$ROOT")"/zing-ccr-platform-v*/install.conf \
          "$(dirname "$ROOT")"/zing-ccr-platform-v*/ccr-install.conf; do
  [ -f "$_f" ] && _ans_files="$_ans_files $_f"
done
for _f in $_ans_files; do
  [ -f "$_f" ] || continue
  [ -z "$ENVFILE_ARG" ] || break
  # shellcheck disable=SC1090
  if . "$_f"; then
    info "已读取保存的安装参数 $_f（要改用别的文件请传 --env=<文件>）"
    # 从旧位置读到就搬回固定位置，下次不用再找；失败不阻断（能读就够了）
    if [ "$_f" != "$ANSWER_FILE" ]; then
      cp "$_f" "$ANSWER_FILE" 2>/dev/null && chmod 600 "$ANSWER_FILE" 2>/dev/null || true
    fi
    break
  fi
  warn "保存的参数文件 $_f 无法解析，忽略它"
done

# ---------- 写配置之前，先把必填项问清楚 ----------
# 库地址 / 账号 / 口令只存在于院方环境，交付包里不可能预填，这点无法回避。
# 但「先写一份空配置、走到第 3 步才报连接串为空」是完全可以避免的：
# 现场那时已经等了几十秒，看到的只有一个「失败」；更糟的是那份空配置会被
# 下一次运行判成「沿用已有配置」，于是补什么参数都卡在同一处 —— 连跑两次
# 都停在这里就是这个原因。故改为在生成配置之前当场问，答完写回 ANSWER_FILE。
prompt_on(){ [ "$ALLOW_PROMPT" = "yes" ] && [ -t 0 ]; }

ask_line(){   # ask_line 提示 默认值 → 结果写 stdout，提示写 stderr（避免被 $( ) 吃进去）
  local _ans=""
  if [ -n "${2:-}" ]; then printf '    %s [%s]: ' "$1" "$2" >&2
  else printf '    %s: ' "$1" >&2; fi
  IFS= read -r _ans || _ans=""
  _ans="${_ans%$'\r'}"          # 从 Windows 终端粘贴过来会带 CR
  if [ -n "$_ans" ]; then printf '%s' "$_ans"; else printf '%s' "${2:-}"; fi
}

ask_yn(){     # ask_yn 提示 [默认值] → 输出 y 或 n
  case "$(ask_line "$1" "${2:-Y}")" in
    y|Y|yes|YES|是|好) printf 'y' ;;
    *) printf 'n' ;;
  esac
}

ask_pwd(){    # ask_pwd 提示 → 静默读，不回显
  local _ans=""
  printf '    %s: ' "$1" >&2
  IFS= read -rs _ans || _ans=""
  printf '\n' >&2
  _ans="${_ans%$'\r'}"
  printf '%s' "$_ans"
}

scheme_of(){  # 依 DB_DIALECT 设 JDBC_SCHEME / URL_DB_SUFFIX
  case "$1" in
    mysql) JDBC_SCHEME="jdbc:mariadb://"; URL_DB_SUFFIX="/$TARGET_DB" ;;
    dm)    JDBC_SCHEME="jdbc:dm://";      URL_DB_SUFFIX="" ;;
  esac
}

# 达梦 URL 的必需查询参数（见 config/application.b-dm.yml 的逐项取舍说明）。
# ⚠️ 这些**不是可选项**，缺一项就是「能连上但跑不对」甚至「连不上」：
#   schema=<库>                 达梦用 schema 代替库名，缺了会落到账号默认 schema，
#                               建表建到别处，或直接报「模式不存在」
#   compatibleMode=mysql        库已开 MySQL 兼容模式；不声明驱动按 Oracle 语法走，
#                               本项目 SQL 是按 MySQL 风格写的，会大面积语法错
#   clobAsString=1              CLOB 按字符串读，否则 getString 拿到定位器，写不进目标表
#   ignoreCase=true             达梦标识符默认大小写敏感，缺了会报「无效列名」
#   zeroDateTimeBehavior=convertToNull  达梦零日期(0000-00-00)转 null，否则驱动抛异常
#   keyWords=model              院方把 model 注册为保留字（本项目 SQL 不用它，保留无副作用）
# 原先脚本的达梦分支只拼到 host:port，这些参数一个都没带 —— 等于生成的配置
# 必然是错的，而现场只会看到「连不上」或「跑起来抽 0 行」，很难定位到这里。
DM_URL_PARAMS=""

# 给达梦 URL 补齐必需参数（缺失才补，已有值不覆盖）。
# 只在 DB_DIALECT=dm 时调用；输入形如 jdbc:dm://h:p 或已带部分参数的串。
dm_url_with_params(){
  local u="$1" schema="$2" sep="?" add="" k v cur
  [ "$DB_DIALECT" = "dm" ] || { printf '%s' "$u"; return 0; }
  [ -n "$u" ] || { printf '%s' "$u"; return 0; }
  case "$u" in jdbc:dm://*) ;; *) printf '%s' "$u"; return 0 ;; esac
  # 去掉尾部续行符（参数文件从 Windows 粘贴过来常带 CR）
  u="${u%$'\r'}"
  case "$u" in *\?*) sep="&" ;; esac
  # schema 优先用连接串里已经写好的，其次用传入的 schema 名
  [ -n "$schema" ] || schema="$TARGET_DB"
  # 逐个检查：只在「该参数不存在」时补，现场已手填的值一律不覆盖
  if printf '%s' "$u" | grep -q 'schema='; then :; else
    [ -n "$schema" ] && add="$add${add:+&}schema=$schema"
  fi
  for k in compatibleMode=mysql clobAsString=1 ignoreCase=true \
           zeroDateTimeBehavior=convertToNull keyWords=model; do
    if printf '%s' "$u" | grep -q "${k%%=*}="; then continue; fi
    add="$add${add:+&}$k"
  done
  [ -n "$add" ] && u="$u$sep$add"
  printf '%s' "$u"
}

# 去掉连接串里的 schema= 参数，得到一个「不预设默认模式」的引导连接串。
#
# 【为什么必须有这个东西】
# 达梦驱动在**连接阶段**就校验 schema 是否存在，不存在直接抛
#   「无效的模式名[zing_ccr_db_prod]」
# 连 TCP 握手都不算数，是建连失败。而 001_schemas.sql 的职责正是「把模式建出来」——
# 于是删库重建、全新空库这两条路上出现死锁：
#   连接串带 schema= → 模式不存在 → 连不上 → 001 的 CREATE SCHEMA 跑不到 → 模式永远不存在
# 这个死锁在 MySQL 侧不存在：那边连库时不带 -D（脚本里已专门注明），库不存在也能连。
#
# 只在「建模式那一步」用这个串，建完立刻切回带 schema= 的正常串：
# 运行期有 SQL 是靠默认模式定位的（如 AuthService 的 FROM job_sys_user 不带前缀），
# 所以 schema= 不能从最终配置里删掉 —— 那是另一个坑，会让登录直接失败。
dm_url_strip_schema(){
  local u="${1:-}"
  [ -n "$u" ] || return 0
  u="${u%$'\r'}"
  # 快速路径：完全不含 schema= 就原样返回（绝大多数字符串走这条）。
  # ⚠️ 这里必须同时认大小写：只判小写会让手写的 SCHEMA= 提前返回，
  #    后面的过滤逻辑根本没机会执行 —— 连接仍带 schema → 模式不存在 → 又是那个死锁。
  case "$u" in
    *schema=*|*SCHEMA=*|*Schema=*|*sChema=*) ;;
    *) printf '%s' "$u"; return 0 ;;
  esac
  # 逐个参数过滤，保留其余参数（compatibleMode / clobAsString / ignoreCase 等都不能丢，
  # 丢了会让达梦按 Oracle 语法解析本项目按 MySQL 风格写的 SQL，表现是「能连上但抽 0 行」）
  local base query part kept="" sep=""
  base="${u%%\?*}"
  case "$u" in
    *\?*) query="${u#*\?}" ;;
    *)    printf '%s' "$u"; return 0 ;;
  esac
  local IFS='&'
  # shellcheck disable=SC2086
  set -- $query
  local p
  for p in "$@"; do
    [ -n "$p" ] || continue
    # 键名不区分大小写：达梦驱动两者都认，只认小写会漏掉手写的 SCHEMA=，
    # 漏掉的后果正是这一步要避免的那个死锁（连接仍带 schema → 模式不存在连不上）。
    case "$(printf '%s' "${p%%=*}" | tr 'A-Z' 'a-z')" in
      schema) continue ;;
    esac
    kept="$kept$sep$p"
    sep="&"
  done
  if [ -n "$kept" ]; then
    printf '%s?%s' "$base" "$kept"
  else
    printf '%s' "$base"
  fi
}

unset_url(){  # 空值或尖括号占位符都算「没填」
  case "${1:-}" in
    ''|*'<'*|*'>'*) return 0 ;;
    *) return 1 ;;
  esac
}

url_norm(){   # url_norm 原始值 库名后缀 → 规范化后的连接串；非法返回 1
  local u="$1" sfx="${2:-}" rest
  u="${u%$'\r'}"
  case "$u" in
    *'<'*|*'>'*|'') return 1 ;;
    jdbc:*) ;;
    # 只给 host:port 也接受 —— 现场最常给的就是这个形态，硬要写全反而容易敲错
    *) u="$JDBC_SCHEME$u" ;;
  esac
  case "$u" in
    jdbc:mariadb://*|jdbc:mysql://*)
      if [ "$DB_DIALECT" != "mysql" ]; then return 1; fi
      u="jdbc:mariadb://${u#jdbc:*://}" ;;
    jdbc:dm://*)
      if [ "$DB_DIALECT" != "dm" ]; then return 1; fi ;;
    *) return 1 ;;
  esac
  # MySQL 的连接串必须带库名：漏了会连到服务器默认库上，建表建错地方。
  if [ "$DB_DIALECT" = "mysql" ]; then
    rest="${u#jdbc:*://}"
    case "$rest" in
      */*) ;;
      '')  return 1 ;;
      *)   u="$u$sfx" ;;
    esac
  fi
  printf '%s' "$u"
}

_need_ask="no"
case "${DB_DIALECT:-}" in
  mysql|dm) ;;
  *) _need_ask="yes" ;;
esac
for _k in ICU_URL DOC_URL RESEARCH_URL; do
  if unset_url "${!_k:-}"; then _need_ask="yes"; fi
done
# --skip-db 且不启动时并不需要连库，不拦人
if [ "$SKIP_DB" = "yes" ] && [ "$DO_START" = "no" ]; then _need_ask="no"; fi

if [ "$_need_ask" = "yes" ]; then
  if prompt_on; then
    info "以下必填项无法预填，请按院方环境确认（直接回车取方括号里的默认值）"

    while :; do
      case "${DB_DIALECT:-}" in
        mysql|dm) break ;;
      esac
      _d="$(ask_line '源库类型（mysql = MySQL/MariaDB，dm = 达梦）' 'mysql')"
      case "$_d" in
        mysql|dm) DB_DIALECT="$_d" ;;
        *) warn "只能填 mysql 或 dm" ;;
      esac
    done

    ICU_SCHEMA="${ICU_SCHEMA:-zing_icu_db_prod}"
    DOC_SCHEMA="${DOC_SCHEMA:-zing_doctor_db_prod}"
    scheme_of "$DB_DIALECT"
    if [ "$DB_DIALECT" = "mysql" ]; then
      _sfx_icu="/$ICU_SCHEMA"; _sfx_doc="/$DOC_SCHEMA"; _sfx_res="$URL_DB_SUFFIX"
    else
      _sfx_icu=""; _sfx_doc=""; _sfx_res=""
    fi

    # 三库同实例是最常见形态：只问一次 host:port，三个连接串自动拼出来。
    if unset_url "${ICU_URL:-}" || unset_url "${DOC_URL:-}" || unset_url "${RESEARCH_URL:-}"; then
      _hp="$(ask_line '数据库服务器地址 host:port（三库同实例只填这个；分机部署直接回车）' '')"
      if [ -n "$_hp" ]; then
        _hp="${_hp#jdbc:*://}"      # 有人会把整串粘进来，这里容错
        if [ "$DB_DIALECT" = "mysql" ]; then
          _r_icu="$JDBC_SCHEME$_hp$_sfx_icu"
          _r_doc="$JDBC_SCHEME$_hp$_sfx_doc"
          _r_res="$JDBC_SCHEME$_hp$_sfx_res"
        else
          _r_icu="$JDBC_SCHEME$_hp"
          _r_doc="$JDBC_SCHEME$_hp"
          _r_res="$JDBC_SCHEME$_hp"
        fi
        if unset_url "${ICU_URL:-}";      then ICU_URL="$_r_icu"; fi
        if unset_url "${DOC_URL:-}";      then DOC_URL="$_r_doc"; fi
        if unset_url "${RESEARCH_URL:-}"; then RESEARCH_URL="$_r_res"; fi
      fi
    fi

    while unset_url "${ICU_URL:-}"; do
      _u="$(ask_line "ICU 源库连接串（ICU_SCHEMA=$ICU_SCHEMA；可只填 host:port）" '')"
      if _x="$(url_norm "$_u" "$_sfx_icu")"; then ICU_URL="$_x"; else
        warn "格式不对，应形如 ${JDBC_SCHEME}<HOST>:<PORT>${_sfx_icu}"
      fi
    done
    while unset_url "${DOC_URL:-}"; do
      _u="$(ask_line "医生决策库连接串（DOC_SCHEMA=$DOC_SCHEMA；可只填 host:port）" '')"
      if _x="$(url_norm "$_u" "$_sfx_doc")"; then DOC_URL="$_x"; else
        warn "格式不对，应形如 ${JDBC_SCHEME}<HOST>:<PORT>${_sfx_doc}"
      fi
    done
    while unset_url "${RESEARCH_URL:-}"; do
      _u="$(ask_line "科研库 $TARGET_DB 连接串（可只填 host:port）" '')"
      if _x="$(url_norm "$_u" "$_sfx_res")"; then RESEARCH_URL="$_x"; else
        warn "格式不对，应形如 ${JDBC_SCHEME}<HOST>:<PORT>${_sfx_res}"
      fi
    done

    # 达梦的连接串必须带 schema= 等参数，缺了就是「能连上但跑不对」。
    # 交互时人通常只填 host:port，故在这里统一补齐（已有值不覆盖）。
    if [ "$DB_DIALECT" = "dm" ]; then
      ICU_URL="$(dm_url_with_params "$ICU_URL" "$ICU_SCHEMA")"
      DOC_URL="$(dm_url_with_params "$DOC_URL" "$DOC_SCHEMA")"
      RESEARCH_URL="$(dm_url_with_params "$RESEARCH_URL" "$TARGET_DB")"
      info "已在达梦连接串上补齐必需参数（schema/compatibleMode/clobAsString/ignoreCase 等）"
    fi

    if [ -z "${ICU_USER:-}" ]; then
      ICU_USER="$(ask_line 'ICU 源库只读账号' '')"
    fi
    if [ -z "${ICU_PWD:-}" ]; then
      ICU_PWD="$(ask_pwd 'ICU 源库口令（不回显）')"
    fi
    if [ -z "${DOC_USER:-}" ] || [ -z "${DOC_PWD:-}" ]; then
      if [ "$(ask_yn '医生决策库沿用上面同一只读账号？')" = "y" ]; then
        DOC_USER="${DOC_USER:-$ICU_USER}"
        DOC_PWD="${DOC_PWD:-$ICU_PWD}"
      else
        [ -n "${DOC_USER:-}" ] || DOC_USER="$(ask_line '医生决策库只读账号' '')"
        [ -n "${DOC_PWD:-}"  ] || DOC_PWD="$(ask_pwd '医生决策库口令（不回显）')"
      fi
    fi
    if [ -z "${RESEARCH_USER:-}" ]; then
      RESEARCH_USER="$(ask_line "科研库 $TARGET_DB 读写账号" 'ccr_rw')"
    fi
    if [ -z "${RESEARCH_PWD:-}" ]; then
      RESEARCH_PWD="$(ask_pwd '科研库读写账号口令（不回显）')"
    fi
    if [ -z "${DEPLOY_MODE:-}" ]; then
      if [ "$(ask_yn '三库在同一台数据库服务器上？')" = "y" ]; then
        DEPLOY_MODE="colocated"
      else
        DEPLOY_MODE="separated"
      fi
    fi

    # ---------- LIS 三项编码：必须现场实测给出 ----------
    # ⚠️ 这里刻意**不给默认值**，与代码层保持一致：
    #    datasources.icu.lis-sofa-codes 默认空列表，空着会被 StartupVerifier 拒绝启动。
    #    原先脚本在这里塞了 A 院的 502227/502330/502338，结果是：
    #    B 院部署时只要漏传，配置就不是空的 —— 启动自检看到「有 3 个值」直接放行，
    #    服务正常起来，而 LIS 一行都抽不到（8125 万行表按 scope 过滤后为 0）。
    #    更糟的是对账会报「通过 0 = 0」，等式闭合、全绿灯，直到有人发现
    #    fact_lab 为空、SOFA 凝血/肝/肾三项全缺。
    #    「默认值能跑起来」比「缺配置起不来」危险得多，所以宁可让它在生成配置前停下。
    if [ -z "${LIS_PLT_CODE:-}" ] || [ -z "${LIS_BIL_CODE:-}" ] || [ -z "${LIS_CRT_CODE:-}" ]; then
      info "LIS 三项编码必须按本院实测填写（两院编码体系完全不同，且没有推导规律）"
      info "  参考：A 院 血小板 502227 / 总胆红素 502330 / 肌酐 502338"
      info "        B 院 血小板 200050 / 总胆红素 100010 / 肌酐 100210"
      info "  注意易混的邻近编码：502227 血小板计数 ≠ 502228 血小板比容；"
      info "                    502330 总胆红素 ≠ 502331 直接胆红素 / 502332 间接胆红素"
      info "  选错不会报错，只会静默取到另一个指标的值。请在源库 config_lis_item 里核对名称。"
    fi
    while [ -z "${LIS_PLT_CODE:-}" ]; do
      LIS_PLT_CODE="$(ask_line 'LIS 血小板计数项目编码' '')"
      [ -n "$LIS_PLT_CODE" ] || warn "不能留空：留空会导致检验数据一行都抽不到"
    done
    while [ -z "${LIS_BIL_CODE:-}" ]; do
      LIS_BIL_CODE="$(ask_line 'LIS 总胆红素项目编码' '')"
      [ -n "$LIS_BIL_CODE" ] || warn "不能留空：留空会导致检验数据一行都抽不到"
    done
    while [ -z "${LIS_CRT_CODE:-}" ]; do
      LIS_CRT_CODE="$(ask_line 'LIS 肌酐项目编码（KDIGO 与 APACHE II 都用它）' '')"
      [ -n "$LIS_CRT_CODE" ] || warn "不能留空：留空会导致检验数据一行都抽不到"
    done

    if [ -z "${PERSIST_DIR:-}" ]; then
      # 默认就放在包目录里：交付包的顶层目录固定为 zing-ccr（规范 §2.4），
      # 升级时 unzip -o 覆盖到同一目录，配置与密钥自然延续，不需要额外目录。
      # 想放别处（比如集中到 /data/zing-ccr/persist）仍可在这里填绝对路径。
      _def_pd="$ROOT"
      if [ -f "$ROOT/conf/ccr.env" ]; then
        info "检测到已有密钥 $ROOT/conf/ccr.env，将直接沿用（不重新生成）"
      fi
      PERSIST_DIR="$(ask_line '配置与密钥目录（回车 = 包目录，升级覆盖不动）' "$_def_pd")"
    fi

    # 把答案落盘：下次重跑直接读，不用再敲一遍。
    # 显式传了 --env 就写回那个文件（现场通常已经把它交给院方保管，另起一份会分叉）；
    # 否则写到默认位置。
    _ans_out="${ENVFILE_ARG:-$ANSWER_FILE}"
    ( umask 077
      {
        printf '# 由 install.sh 交互式生成（%s）\n' "$(date '+%F %T')"
        printf '# 含数据库口令；重跑本脚本会自动读取，也可 --env=<文件> 指定别的文件。\n'
        printf 'DB_DIALECT=%s\n'    "$(printf '%q' "$DB_DIALECT")"
        printf 'DEPLOY_MODE=%s\n'   "$(printf '%q' "${DEPLOY_MODE:-colocated}")"
        printf 'PERSIST_DIR=%s\n'   "$(printf '%q' "$PERSIST_DIR")"
        printf 'ICU_URL=%s\n'       "$(printf '%q' "$ICU_URL")"
        printf 'DOC_URL=%s\n'       "$(printf '%q' "$DOC_URL")"
        printf 'RESEARCH_URL=%s\n'  "$(printf '%q' "$RESEARCH_URL")"
        printf 'ICU_SCHEMA=%s\n'    "$(printf '%q' "$ICU_SCHEMA")"
        printf 'DOC_SCHEMA=%s\n'    "$(printf '%q' "$DOC_SCHEMA")"
        printf 'ICU_USER=%s\n'      "$(printf '%q' "${ICU_USER:-}")"
        printf 'ICU_PWD=%s\n'       "$(printf '%q' "${ICU_PWD:-}")"
        printf 'DOC_USER=%s\n'      "$(printf '%q' "${DOC_USER:-}")"
        printf 'DOC_PWD=%s\n'       "$(printf '%q' "${DOC_PWD:-}")"
        printf 'RESEARCH_USER=%s\n' "$(printf '%q' "${RESEARCH_USER:-}")"
        printf 'RESEARCH_PWD=%s\n'  "$(printf '%q' "${RESEARCH_PWD:-}")"
        # 三项此处必然非空（上面 while 循环保证），故直接写实值，不再兜默认号码
        printf 'LIS_PLT_CODE=%s\n'  "$(printf '%q' "${LIS_PLT_CODE:-}")"
        printf 'LIS_BIL_CODE=%s\n'  "$(printf '%q' "${LIS_BIL_CODE:-}")"
        printf 'LIS_CRT_CODE=%s\n'  "$(printf '%q' "${LIS_CRT_CODE:-}")"
      } > "$_ans_out"
    )
    chmod 600 "$_ans_out" 2>/dev/null || true
    ok "参数已保存到 $_ans_out（权限 600，含口令），下次重跑无需再填"
  else
    # 没有终端可问（cron / CI / ssh 跑命令但无 tty / --no-prompt）：
    # 在写配置之前就停下。绝不再写一份空配置再等第 3 步失败。
    _m=""
    case "${DB_DIALECT:-}" in
      mysql|dm) ;;
      *) _m="$_m DB_DIALECT" ;;
    esac
    for _k in ICU_URL DOC_URL RESEARCH_URL; do
      if unset_url "${!_k:-}"; then _m="$_m $_k"; fi
    done
    # LIS 三项编码同样是必填：原先给 A 院默认值，导致 B 院漏传也能"成功"装出一个
    # 抽不到任何检验数据的库（详见生成配置那段的长注释）。一并纳入必填检查。
    for _k in LIS_PLT_CODE LIS_BIL_CODE LIS_CRT_CODE; do
      if unset_url "${!_k:-}"; then _m="$_m $_k"; fi
    done
    err "缺少必填项:${_m}"
    err "  当前无法交互提问（stdin 不是终端，或指定了 --no-prompt），配置未生成。"
    err "  两种补法任选其一："
    err "    ① 直接在终端里执行本脚本，会逐项询问并记住答案：bash $0"
    err "    ② 写一个参数文件再用 --env 指定，内容形如："
    err "         DB_DIALECT=mysql          # 达梦填 dm"
    # ⚠️ 示例里用 <HOST> 占位，不要写具体内网地址：仓库门禁的内网 IP 规则会
    #    把提示文案里的示例 IP 判成阻断项（本该拦真实地址，却拦住了说明文字）。
    err "         ICU_URL='jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod'"
    err "         DOC_URL='jdbc:mariadb://<HOST>:<PORT>/zing_doctor_db_prod'"
    err "         RESEARCH_URL='jdbc:mariadb://<HOST>:<PORT>/zing_ccr_db_prod'"
    err "         ICU_USER='<只读账号>'    ICU_PWD='<口令>'"
    err "         DOC_USER='<只读账号>'    DOC_PWD='<口令>'"
    err "         RESEARCH_USER='<读写账号>' RESEARCH_PWD='<口令>'"
    err "         LIS_PLT_CODE='<血小板>' LIS_BIL_CODE='<总胆红素>' LIS_CRT_CODE='<肌酐>'"
    err "       LIS 三项必须在源库 config_lis_item 里核对名称后填，选错不会报错、只会取错指标"
    err "       然后：chmod 600 <文件>; bash $0 --env=<文件>"
    exit 1
  fi
fi

# ⚠️ 配置与密钥的落点。默认跟着包目录走（$ROOT），因为交付包顶层目录固定为
#    zing-ccr（规范 §2.4），升级时 unzip -o 覆盖到同一目录，配置与密钥自然延续。
#    但老现场可能已经解压到带版本号的目录（zing-ccr-platform-v1.0.0），
#    那里的 config/ 与 conf/ 才是「已建库时用的密钥」—— 不把它接过来，
#    新目录会重新生成一把密钥，已入库的患者标识全部对不上，而这种错
#    只在查历史数据时才暴露。故下面按「新→旧」顺序找，找到就整份沿用。
#    PERSIST_DIR 仍可指定绝对路径（如 /data/zing-ccr/persist），行为不变。
if [ -n "${PERSIST_DIR:-}" ]; then
  CONFIG_DIR="$PERSIST_DIR/config"
  CONF_DIR="$PERSIST_DIR/conf"
  info "配置与密钥目录改为指定路径：$PERSIST_DIR"
else
  CONFIG_DIR="$ROOT/config"
  CONF_DIR="$ROOT/conf"
fi
ENV_FILE="$CONF_DIR/ccr.env"
mkdir -p "$CONFIG_DIR" "$CONF_DIR" "$ROOT/data"

# 旧位置接管：把带版本号目录里的密钥/配置搬到当前位置，只在新位置还没有时搬。
# 顺序很重要 —— 先看父目录里的 persist/ 与同级的旧版本目录，都是「先建库那一次」的产物。
if [ ! -f "$ENV_FILE" ] || [ ! -f "$CONFIG_DIR/application.yml" ]; then
  for _old_root in "$(dirname "$ROOT")"/persist \
                   "$(dirname "$ROOT")"/zing-ccr-platform-v* \
                   "$ROOT"/zing-ccr-platform-v*; do
    [ -d "$_old_root" ] || continue
    [ "$_old_root" = "$ROOT" ] && continue
    _old_env="$_old_root/conf/ccr.env"
    if [ ! -f "$ENV_FILE" ] && [ -f "$_old_env" ]; then
      if cp "$_old_env" "$ENV_FILE" 2>/dev/null; then
        chmod 600 "$ENV_FILE" 2>/dev/null || true
        ok "已从旧目录沿用脱敏密钥：$_old_env"
        info "  （密钥建库后不可更换，这一份才是历史患者标识能继续关联的依据）"
      fi
    fi
    _old_cfg="$_old_root/config/application.yml"
    if [ ! -f "$CONFIG_DIR/application.yml" ] && [ -f "$_old_cfg" ]; then
      if cp "$_old_cfg" "$CONFIG_DIR/application.yml" 2>/dev/null; then
        ok "已从旧目录沿用配置：$_old_cfg"
        # 旧配置里 logging.file.name 是旧目录的绝对路径。照搬后新目录的日志
        # 会继续往旧目录写，而旧目录可能已被删除 —— 表现为「日志没了」，
        # 排查时第一反应是「程序没起来」，方向完全跑偏。就地改成当前目录。
        if grep -q "name: $_old_root/logs/app.log" "$CONFIG_DIR/application.yml" 2>/dev/null; then
          sed -i "s|name: $_old_root/logs/app.log|name: $ROOT/logs/app.log|" \
            "$CONFIG_DIR/application.yml" 2>/dev/null || true
          info "  日志路径已改为当前目录：$ROOT/logs/app.log"
        fi
      fi
    fi
  done
fi

# 包内 conf/ccr.env 里的旧密钥要「搬」到当前位置，不能让它重新生成。
# 指定了 PERSIST_DIR 之后，新位置必然没有密钥，若不搬就会新生成一把 ——
# 库里已按旧密钥算过的患者标识从此对不上，而这一步当时完全看不出问题。
# 只在目标位置还没有密钥时才搬：已有就以目标那份为准，避免两份互相覆盖。
if [ -f "$ROOT/conf/ccr.env" ] && [ "$ENV_FILE" != "$ROOT/conf/ccr.env" ] && [ ! -f "$ENV_FILE" ]; then
  if cp "$ROOT/conf/ccr.env" "$ENV_FILE" 2>/dev/null; then
    chmod 600 "$ENV_FILE" 2>/dev/null || true
    ok "已把包内旧密钥迁移到 $ENV_FILE（沿用原密钥，未重新生成）"
    info "  包内原文件保留未动：$ROOT/conf/ccr.env"
  else
    warn "迁移包内旧密钥失败，将从零生成新密钥（若库已建过，患者标识会无法关联）"
  fi
fi

# 密钥：一旦建库就不可更换（换掉会让 map_patient 里已生成的哈希全部对不上，
# 等于历史数据的患者标识失去关联能力）。故写入文件后永久复用。
if [ -f "$ENV_FILE" ]; then
  # shellcheck disable=SC1090
  . "$ENV_FILE"
  info "沿用已有密钥文件 $ENV_FILE（升级请保留，换掉会让历史患者标识无法关联）"
fi
if [ -z "${CCR_DEID_KEY:-}" ]; then
  CCR_DEID_KEY="$(rand_hex 32)"
  umask 077
  {
    echo "CCR_DEID_KEY=$CCR_DEID_KEY"
    echo "# 该密钥用于患者标识 HMAC 脱敏，至少 32 字节，建库后不可更换"
  } > "$ENV_FILE"
  chmod 600 "$ENV_FILE" 2>/dev/null || true
  ok "已生成脱敏密钥（存于 conf/ccr.env，权限 600，建库后不可更换）"
else
  ok "脱敏密钥已就绪（来自已有的 conf/ccr.env）"
fi

# 口令：走环境变量，不落配置文件
ICU_PWD="${ICU_PWD:-}"
DOC_PWD="${DOC_PWD:-}"
RESEARCH_PWD="${RESEARCH_PWD:-}"
if [ -z "$ICU_PWD" ]; then
  warn "未提供 ICU_PWD（源库只读账号口令），配置文件里将留空 —— 服务启动会因此自检失败"
fi

# ---------- 方言必须先确定（供后续所有步骤共用）----------
# ⚠️ 方言不能只在「生成配置文件」分支里赋值：那样在「配置文件已存在」
#    走沿用分支时 DB_DIALECT 是空的，于是 SQL_DIR 拼成 sql//，
#    全部脚本被判成「不存在」—— 一个假错误，且方向完全相反。
#    已有配置时从配置里的 JDBC 前缀反推，反推不出来才回退到环境变量。
DB_DIALECT="${DB_DIALECT:-}"
APPCFG="$CONFIG_DIR/application.yml"
if [ -z "$DB_DIALECT" ] && [ -f "$APPCFG" ]; then
  if grep -q 'jdbc:dm://' "$APPCFG" 2>/dev/null; then
    DB_DIALECT="dm"
    info "从已有配置推得方言: dm（jdbc:dm://）"
  elif grep -q 'jdbc:mariadb://' "$APPCFG" 2>/dev/null; then
    DB_DIALECT="mysql"
    info "从已有配置推得方言: mysql（jdbc:mariadb://）"
  fi
fi
if [ -z "$DB_DIALECT" ]; then
  warn "未指定 DB_DIALECT=mysql|dm，默认为 mysql（A 院 MariaDB）。"
  warn "  B 院达梦请重跑：DB_DIALECT=dm bash $0"
  DB_DIALECT="mysql"
fi
case "$DB_DIALECT" in
  mysql) JDBC_SCHEME="jdbc:mariadb://"; URL_DB_SUFFIX="/$TARGET_DB" ;;
  # 达梦的连接串不带库名：DM8 的库就是实例/schema，URL 只到 host:port
  # （见 config/application.b-dm.yml）。照 MariaDB 的样子补 /zing_ccr_db_prod 会连不上。
  dm)    JDBC_SCHEME="jdbc:dm://";      URL_DB_SUFFIX="" ;;
  *) err "DB_DIALECT=$DB_DIALECT 非法，只能是 mysql 或 dm"; exit 1 ;;
esac

# ---------- 方言与已有配置的一致性 ----------
# ⚠️ 这是本脚本最容易「改对了也不生效」的一处：
#    已有 application.yml 若写着另一种方言（例如达梦现场之前误按 mysql 装过，
#    配置里全是 jdbc:mariadb://），而本次 DB_DIALECT 已改成 dm，
#    下面的「沿用已有配置」分支会原样保留那份 mysql 配置 —— 第 3 步却按 dm 去连，
#    于是连的根本不是同一套地址；更糟的是启动后按 mysql 语法访问达梦，报一堆语法错。
#    故这里显式比对：不一致就把旧配置改名留证并重建，绝不静默沿用。
if [ -f "$CONFIG_DIR/application.yml" ]; then
  _cfg_dialect=""
  if grep -q 'jdbc:dm://' "$CONFIG_DIR/application.yml" 2>/dev/null; then
    _cfg_dialect="dm"
  elif grep -q 'jdbc:mariadb://\|jdbc:mysql://' "$CONFIG_DIR/application.yml" 2>/dev/null; then
    _cfg_dialect="mysql"
  fi
  if [ -n "$_cfg_dialect" ] && [ "$_cfg_dialect" != "$DB_DIALECT" ]; then
    _dd_bak="$CONFIG_DIR/application.yml.dialect-$_cfg_dialect-$(date +%Y%m%d%H%M%S)"
    if mv "$CONFIG_DIR/application.yml" "$_dd_bak" 2>/dev/null; then
      warn "已有配置的方言是 $_cfg_dialect，与本次 DB_DIALECT=$DB_DIALECT 不一致，已整份重建"
      warn "  原文件留证：$_dd_bak"
      warn "  旧配置里的库地址/账号/口令不会自动搬过来，本次需要重新填"
    else
      err "已有配置方言为 $_cfg_dialect，与 DB_DIALECT=$DB_DIALECT 不一致，且无法备份移走"
      err "  请手工处理后重跑：mv $CONFIG_DIR/application.yml $CONFIG_DIR/application.yml.old"
      exit 1
    fi
  fi
fi

# ---------- 已有配置里的空地址 ----------
# 「配置已存在就沿用」保护的是现场配好的地址。但如果那份配置里 url 是空的，
# 它保护的就是一个永远连不上库的空壳：第 3 步读不出连接串直接停手。
# 处理方式刻意不是「整份重建」——重建会把现场手改过的东西一起冲掉：
# deployment.mode（B 院 separated）、pool 大小、logging、手写的 hmac-key。
# 那种数据丢失比连不上库更难发现。故只补空着的那几行 url，其余原样保留。
cfg_url(){
  [ -f "$APPCFG" ] || return 0
  awk -v want="$1" '
    /^[[:space:]]*(icu|doctor|research):[[:space:]]*$/ {
      cur = $1; sub(/:.*/, "", cur); next
    }
    /^[[:space:]]*url:[[:space:]]*/ {
      if (cur != want) next
      v = $0
      sub(/^[[:space:]]*url:[[:space:]]*/, "", v)
      sub(/[[:space:]]*#.*$/, "", v)
      gsub(/"/, "", v)
      gsub(/[[:space:]]/, "", v)
      # 模板占位符（<HOST> / <PORT>）不算已填：否则第 3 步会拿着 <HOST> 去连，
      # 报错方向变成「连不上 <HOST>」，人就去查 DNS / 防火墙了。
      if (v ~ /[<>]/) v = ""
      print v; exit
    }' "$APPCFG"
}

# 只改指定 datasource 段里的 url 行；该段没有 url 行时补在段头下一行。
# 其余行（注释、顺序、其它键）一律不动。
# 补在段头而不是段末：段末插入要判断「段在哪里结束」，一旦判断偏了，地址就会被
# 挂到下一个顶格键下面（如 deid:），YAML 解析错位而输出里看起来是「补成功了」。
# 写死「段头下一行」没有这个问题。
patch_url(){
  local ds="$1" val="$2" tmp
  tmp="$APPCFG.patch.$$"
  awk -v want="$ds" -v val="$val" '
    /^[[:space:]]*(icu|doctor|research):[[:space:]]*$/ {
      inblk = 0
      hdr = $1; sub(/:.*/, "", hdr); sub(/^[[:space:]]*/, "", hdr)
      print
      if (hdr == want) { print "    url: \"" val "\""; inblk = 1 }
      next
    }
    # 目标段里原有的 url 行丢掉（已被上面新写的那行取代），避免出现两个 url。
    inblk && /^[[:space:]]*url:[[:space:]]*/ { next }
    # 顶格键或下一个 datasource 段 = 目标段结束。
    /^[^[:space:]#]/ { inblk = 0 }
    { print }
  ' "$APPCFG" > "$tmp" || { rm -f "$tmp"; return 1; }
  mv "$tmp" "$APPCFG"
}

# 读指定 datasource 段里的某个键（username / password）。取不到就输出空。
cfg_kv(){
  [ -f "$APPCFG" ] || return 0
  awk -v want="$1" -v key="$2" '
    # 单引号一律用字符码拼出来：awk 脚本整体被 shell 单引号包住，
    # 正文里直接写单引号会提前结束引号，报出的语法错落在几十行之后，难查根源。
    BEGIN { sq = sprintf("%c", 39); dq = sprintf("%c", 34) }
    /^[[:space:]]*(icu|doctor|research):[[:space:]]*$/ {
      cur = $1; sub(/:.*/, "", cur); sub(/^[[:space:]]*/, "", cur); next
    }
    cur == want && $0 ~ ("^[[:space:]]*" key ":[[:space:]]*") {
      v = $0
      sub(("^[[:space:]]*" key ":[[:space:]]*"), "", v)
      # 单引号标量：唯一的转义是 两个单引号 表示一个单引号，反斜杠等按字面量。
      # 先还原它，才能和参数文件里的原值逐字比较（否则每次都判成不一致而反复重写）。
      if (substr(v, 1, 1) == sq && substr(v, length(v), 1) == sq) {
        v = substr(v, 2, length(v) - 2)
        gsub(sq sq, sq, v)
        print v; exit
      }
      # 兼容历史配置的双引号写法
      if (substr(v, 1, 1) == dq && substr(v, length(v), 1) == dq) {
        v = substr(v, 2, length(v) - 2)
        gsub(/\\\\/, "\001", v); gsub(/\\"/, "\"", v); gsub(/\001/, "\\", v)
        print v; exit
      }
      sub(/[[:space:]]*#.*$/, "", v)
      gsub(dq, "", v)
      print v; exit
    }
  ' "$APPCFG"
}

# 只改指定 datasource 段里的 username / password 行（传空表示该项不动）。
#
# 【为什么必须有这个函数】现场最常见的抱怨是「我在参数文件里改了口令，重跑却没生效」。
# 原因是配置已存在时脚本走「沿用已有配置」分支，那条分支原先只补 url ——
# 账号与口令留在旧值。于是：
#   · docker 模式读的是 application.yml 里的口令（容器只挂 --env-file 里的密钥）→ 用旧口令连库
#   · java -jar 直连模式走环境变量 → 用新口令
# 同一份参数文件，两种部署方式行为不一致，排查时几乎想不到是这里。
# 所以：参数文件里给了值、且与配置里的不同，就把配置里那两行同步过来。
patch_auth(){
  local ds="$1" u="$2" p="$3" tmp
  tmp="$APPCFG.patchauth.$$"
  # 用环境变量传值而不是 awk -v：-v 会把口令里的 \n \t 等转义序列解释掉，
  # 口令含反斜杠时会被悄悄改写成一个不同的口令（改完还是连不上）。
  PATCH_U="$u" PATCH_P="$p" awk -v want="$ds" '
    # 用 YAML 单引号标量，不用双引号：
    # 双引号里反斜杠是转义符，口令含反斜杠时必须精确转义，写错就是「YAML 语法错
    # → Spring 起不来」或「口令被悄悄改写 → 仍认证失败」，两种都极难看出来。
    # 单引号里唯一规则是连写两个单引号代表一个，反斜杠与美元符全按字面量，
    # 正好适合存口令。
    # 单引号用 \047 拼，不写字面量：awk 脚本被 shell 单引号包着，
    # 正文里出现单引号会提前结束引号，报出的语法错落在几十行之后，难查。
    function yq(s) { sq = sprintf("%c", 39); gsub(sq, sq sq, s); return sq s sq }
    BEGIN { u = ENVIRON["PATCH_U"]; p = ENVIRON["PATCH_P"] }
    /^[[:space:]]*(icu|doctor|research):[[:space:]]*$/ {
      inblk = 0
      hdr = $1; sub(/:.*/, "", hdr); sub(/^[[:space:]]*/, "", hdr)
      print
      if (hdr == want) inblk = 1
      next
    }
    inblk && /^[[:space:]]*username:[[:space:]]*/ {
      if (u == "") { print; next }
      if (!wu) { print "    username: " yq(u); wu = 1 }
      next
    }
    inblk && /^[[:space:]]*password:[[:space:]]*/ {
      if (p == "") { print; next }
      if (!wp) { print "    password: " yq(p); wp = 1 }
      next
    }
    /^[^[:space:]#]/ { inblk = 0 }
    { print }
  ' "$APPCFG" > "$tmp" || { rm -f "$tmp"; return 1; }
  mv "$tmp" "$APPCFG"
}

CONFIG_EMPTY=""
if [ -f "$APPCFG" ]; then
  for _ds in icu doctor research; do
    [ -n "$(cfg_url "$_ds")" ] || CONFIG_EMPTY="$CONFIG_EMPTY $_ds"
  done
fi

# 三个地址全空 = 这份配置是上一轮「参数缺失」时生成的空壳，里面不可能有
# 任何现场手改内容（连库都连不上，改不动）。沿用它有两个真问题：
#   ① 它的 LIS 编码是生成时那次的默认值（A 院），B 院沿用会整片抽到 0 行而不报错；
#   ② 每次重跑都走「沿用」分支，补什么参数都只往下补 url，其它字段永远是旧的。
# 故空壳一律整份重建（原文件先备份留证）；只要有一个地址是真的，就仍然沿用。
CONFIG_HOLLOW="no"
if [ -f "$APPCFG" ]; then
  [ -z "$(cfg_url icu)" ] && [ -z "$(cfg_url doctor)" ] && [ -z "$(cfg_url research)" ] && CONFIG_HOLLOW="yes"
fi
if [ "$CONFIG_HOLLOW" = "yes" ]; then
  _hollow_bak="$APPCFG.hollow-$(date +%Y%m%d%H%M%S)"
  if mv "$APPCFG" "$_hollow_bak" 2>/dev/null; then
    warn "已有配置的三个库地址全为空（上一轮参数缺失留下的空壳），已整份重建"
    info "  原文件留证：$_hollow_bak"
  else
    warn "无法移走空壳配置 $APPCFG，将就地补写 url（其余字段可能仍是旧值）"
    CONFIG_HOLLOW="no"
  fi
  CONFIG_EMPTY=""
fi

# 配置文件：已存在则不覆盖（避免重装把现场配好的地址清掉）
if [ -f "$APPCFG" ]; then
  info "沿用已有配置 $APPCFG（本次不覆盖；如需重配请先备份再删除该文件）"
  # 空着的 url 若本次参数里有值，就只补那几行 —— 让「补了参数重跑」真的生效。
  # 备份只做一次（多次 cp 到同一时间戳会互相覆盖，等于没有保底）。
  _bak=""
  for _ds in ${CONFIG_EMPTY:-}; do
    _want=""
    case "$_ds" in
      icu)      _want="$ICU_URL" ;;
      doctor)   _want="$DOC_URL" ;;
      research) _want="$RESEARCH_URL" ;;
    esac
    case "$_want" in
      ''|*'<'*|*'>'*) continue ;;
    esac
    if [ -z "$_bak" ]; then
      _bak="$APPCFG.bak-$(date +%Y%m%d%H%M%S)"
      cp "$APPCFG" "$_bak" 2>/dev/null || _bak=""
    fi
    if patch_url "$_ds" "$_want"; then
      ok "已把本次参数里的 $_ds 地址补进配置"
    else
      warn "补写 $_ds 地址失败，请手工编辑 $APPCFG"
    fi
  done
  # ---------- 账号与口令同步：让「在参数文件里改口令」真的生效 ----------
  # 只补 url 是不够的。现场改口令走的正是参数文件（RESEARCH_PWD 就在里面），
  # 而配置已存在时那些 username/password 行仍是旧值 —— docker 模式读配置里的旧口令，
  # 表现为「改了、重跑了、还是认证失败」，而脚本一路打印成功。
  # 这里只同步「参数文件里给了值且与配置不同」的那几项，不给值的一律不动。
  for _ds in icu doctor research; do
    case "$_ds" in
      icu)      _u="${ICU_USER:-}";  _p="${ICU_PWD:-}" ;;
      doctor)   _u="${DOC_USER:-}";  _p="${DOC_PWD:-}" ;;
      research) _u="${RESEARCH_USER:-}"; _p="${RESEARCH_PWD:-}" ;;
    esac
    _changed=""
    if [ -n "$_u" ] && [ "$_u" != "$(cfg_kv "$_ds" username)" ]; then _changed="$_changed 账号"; fi
    if [ -n "$_p" ] && [ "$_p" != "$(cfg_kv "$_ds" password)" ]; then _changed="$_changed 口令"; fi
    [ -n "$_changed" ] || continue
    if [ -z "$_bak" ]; then
      _bak="$APPCFG.bak-$(date +%Y%m%d%H%M%S)"
      cp "$APPCFG" "$_bak" 2>/dev/null || _bak=""
    fi
    if patch_auth "$_ds" "$_u" "$_p"; then
      ok "已用本次参数更新配置里的 $_ds${_changed}（参数文件优先于配置，重跑才算真生效）"
    else
      warn "更新 $_ds${_changed} 失败，请手工编辑 $APPCFG"
    fi
  done
  if [ -n "$_bak" ]; then
    info "  补写前的原文件已备份为 $_bak"
  fi
  if [ -n "$CONFIG_EMPTY" ]; then
    _still=""
    for _ds in ${CONFIG_EMPTY:-}; do
      [ -n "$(cfg_url "$_ds")" ] || _still="$_still $_ds"
    done
    if [ -n "$_still" ]; then
      warn "配置里这些库地址仍为空：${_still# }（文件：$APPCFG）"
    fi
  fi
else
  ICU_URL="${ICU_URL:-}"
  DOC_URL="${DOC_URL:-}"
  RESEARCH_URL="${RESEARCH_URL:-}"
  # 达梦连接串补齐必需参数：无论 URL 来自参数文件还是命令行，都要过这一道。
  # 少了 schema= / compatibleMode=mysql 等参数，达梦侧会落到默认 schema 并按 Oracle
  # 语法解析本项目（按 MySQL 风格写的）SQL，表现是「能连上但抽 0 行」或语法报错。
  if [ "$DB_DIALECT" = "dm" ] && ! unset_url "${ICU_URL:-}"; then
    ICU_URL="$(dm_url_with_params "$ICU_URL" "${ICU_SCHEMA:-zing_icu_db_prod}")"
    DOC_URL="$(dm_url_with_params "$DOC_URL" "${DOC_SCHEMA:-zing_doctor_db_prod}")"
    RESEARCH_URL="$(dm_url_with_params "$RESEARCH_URL" "$TARGET_DB")"
    info "已在达梦连接串上补齐必需参数（schema/compatibleMode/clobAsString/ignoreCase 等）"
  fi
  # 参数文件模板里留着 <HOST> / <PORT> 占位符时，不能当「已填」用：
  # 那样脚本会拿着 jdbc:mariadb://<HOST>:<PORT>/... 去连，报的是「连不上 <HOST>」，
  # 方向完全跑偏（人会去查 DNS / 防火墙）。一律按空处理，落到下面的空址告警。
  case "$ICU_URL" in
    *'<'*|*'>'*) warn "ICU_URL 仍是模板占位符（含 < >），按未填处理"; ICU_URL="" ;;
  esac
  case "$DOC_URL" in
    *'<'*|*'>'*) warn "DOC_URL 仍是模板占位符（含 < >），按未填处理"; DOC_URL="" ;;
  esac
  case "$RESEARCH_URL" in
    *'<'*|*'>'*) warn "RESEARCH_URL 仍是模板占位符（含 < >），按未填处理"; RESEARCH_URL="" ;;
  esac
  ICU_SCHEMA="${ICU_SCHEMA:-}"
  DOC_SCHEMA="${DOC_SCHEMA:-}"
  # ---------- LIS 三项编码：缺一不可，绝不兜默认值 ----------
  # 两院编码体系完全不同（A 院 502227/502330/502338，B 院 200050/100010/100210），
  # 既无交集也无规律可推。
  #
  # 【原先这里塞的是 A 院默认值，是个真缺陷，2026-11 已移除】
  # 旧写法 `LIS_PLT="${LIS_PLT_CODE:-502227}"` 的后果：
  #   B 院部署时漏传这三项 → 配置里被填成 A 院编码 → 配置「不是空的」→
  #   StartupVerifier 只校验「有没有 3 个值」，于是启动自检放行 →
  #   服务正常起来，但 LIS 按 502227 在 B 院库里过滤，一行都取不到。
  # 而失败是静默的：scope 机制让对账报「通过 0 = 0」（范围外 2282 万行如实报告，
  # 等式确实闭合），看板一路绿灯，直到有人发现 fact_lab 为空、
  # SOFA 的凝血/肝/肾三项全缺、KDIGO 与 APACHE II 的肌酐项变成缺项。
  # 「有个默认值所以能跑起来」远比「缺配置起不来」危险 —— 后者一眼可见。
  #
  # 故此处改为：三项必须由现场给出，缺任何一项就拒绝生成配置。
  # 这与代码层 DataSourceProperties#lisSofaCodes 默认空列表、
  # StartupVerifier 强制 3 个值的设计保持一致（脚本不再私自替现场做主）。
  LIS_PLT="${LIS_PLT_CODE:-}"
  LIS_BIL="${LIS_BIL_CODE:-}"
  LIS_CRT="${LIS_CRT_CODE:-}"
  _lis_missing=""
  [ -n "$LIS_PLT" ] || _lis_missing="$_lis_missing LIS_PLT_CODE"
  [ -n "$LIS_BIL" ] || _lis_missing="$_lis_missing LIS_BIL_CODE"
  [ -n "$LIS_CRT" ] || _lis_missing="$_lis_missing LIS_CRT_CODE"
  if [ -n "$_lis_missing" ]; then
    err "缺少 LIS 项目编码:${_lis_missing}，配置未生成"
    err "  这三项决定从 8125 万行的检验表中取哪三项指标，无法由脚本代为设定："
    err "    血小板计数 / 总胆红素 / 肌酐 —— 两院编码体系完全不同，且无推导规律。"
    err "  参考实测值："
    err "    A 院  LIS_PLT_CODE=502227  LIS_BIL_CODE=502330  LIS_CRT_CODE=502338"
    err "    B 院  LIS_PLT_CODE=200050  LIS_BIL_CODE=100010  LIS_CRT_CODE=100210"
    err "  ⚠️ 易混的邻近编码（选错不报错，只会静默取到另一个指标的值）："
    err "      502227 血小板计数 ≠ 502228 血小板比容"
    err "      502330 总胆红素   ≠ 502331 直接胆红素 / 502332 间接胆红素"
    err "  核对方法：在源库执行 SELECT item_code,item_name FROM config_lis_item，"
    err "           确认名称与上面三项一致后再填。"
    err "  两种补法：① 直接跑 bash $0 让脚本逐项询问；"
    err "           ② 在参数文件里补上这三行后 --env=<文件> 重跑。"
    exit 1
  fi
  # 观测取数口径开关（datasources.icu.observe-source）已于 2026-11 删除：
  # 两院逐表实测确认 5 张模块表的 _record 均带业务键唯一键、本身就是当前值，
  # 而 _history 缺 item_unit / del_flag，去重键也无法执行。
  # 故不再有「选 record 还是 history-dedup」这个决策，模块表统一取 _record。
  # 此处不再生成该配置项 —— 留着会让现场以为还要填一个代码已不认的参数。

  # 口令值一律转成 YAML 单引号标量再写进模板。
  #
  # 【现场事故 A院 debianzjzz，2026-11-04】
  #   模板原先写 password: "${ICU_PWD}"（双引号）。YAML 双引号里反斜杠是转义符，
  #   而口令经 printf %q 已变成 \$、\\ 这类形态；两层转义叠加后，写进配置的
  #   已经不是原始口令。日志表现是 Access denied ... (using password: YES)
  #   —— 口令确实发出去了，但发出的是一个被改写过的口令，而人对着自己
  #   输入的口令怎么试都是错的，极难联想到是配置文件把口令改了。
  #   单引号标量里除单引号外全是字面量（反斜杠、$、@ 都不转义），
  #   只需把内部单引号写成两个。这正是存口令该用的形式。
  yq_pwd(){ printf "'%s'" "$(printf '%s' "$1" | sed "s/'/''/g")"; }

  # 直接用 heredoc 写入而非 sed 替换：占位符替换一旦漏一处，就是「跑起来但连错库」
  cat > "$APPCFG" <<EOF
# 由 install.sh 生成（${DB_DIALECT} 方言）。改这里不等于改代码，重装不会覆盖已有文件。
server:
  port: ${APP_PORT}

spring:
  application:
    name: zing-ccr-platform
  main:
    web-application-type: servlet

management:
  endpoints:
    web:
      exposure:
        include: health,info
  endpoint:
    health:
      show-details: always

logging:
  level:
    com.ccr: INFO
  file:
    name: $ROOT/logs/app.log
  logback:
    rollingpolicy:
      max-file-size: 100MB
      total-size-cap: 2GB

deployment:
  # 三库同机填 colocated，分机填 separated。启动自检会用实例指纹交叉校验，
  # 填错会拒绝启动 —— 那是对的，错着跑会走错抽取路径。
  mode: ${DEPLOY_MODE:-colocated}

datasources:
  icu:
    url: "${ICU_URL}"
    username: "${ICU_USER:-}"
    password: $(yq_pwd "${ICU_PWD}")
    schema: "${ICU_SCHEMA}"
    readonly: true
    lis-sofa-codes:
      - "${LIS_PLT}"
      - "${LIS_BIL}"
      - "${LIS_CRT}"
    # 模块表统一取 _record（2026-11 实测后删除 observe-source 开关，见上方说明）
    pool:
      max-size: 4
      min-idle: 1
      connection-timeout-ms: 10000

  doctor:
    url: "${DOC_URL}"
    username: "${DOC_USER:-}"
    password: $(yq_pwd "${DOC_PWD}")
    schema: "${DOC_SCHEMA}"
    readonly: true

  research:
    url: "${RESEARCH_URL}"
    username: "${RESEARCH_USER:-}"
    password: $(yq_pwd "${RESEARCH_PWD}")
    schemas:
      # 单库方案：四层取同一个值。填成四个不同值会被启动自检拒绝（那是四库分家的半改状态）。
      stg: ${TARGET_DB}
      core: ${TARGET_DB}
      derived: ${TARGET_DB}
      research: ${TARGET_DB}
    readonly: false

deid:
  hmac-key: "\${CCR_DEID_KEY:}"

etl:
  concurrency: 1
  batch-size: 50000
  window:
    start: "01:00"
    end: "06:00"
EOF
  chmod 0644 "$APPCFG" 2>/dev/null || true
  ok "已生成配置 $APPCFG（${DB_DIALECT} 方言；请核对库地址与账号后再启动）"
  # 判据看「刚写出来的文件」而不是环境变量：这样与第 3 步 read_research_url 读的是
  # 同一份东西，不会出现「这里说填好了、那里读不到」的自相矛盾。
  _miss=""
  for _ds in icu doctor research; do
    [ -n "$(cfg_url "$_ds")" ] || _miss="$_miss $_ds"
  done
  if [ -n "$_miss" ]; then
    # 说清「填在哪」而不是「去改 application.yml」：配置是本脚本的产物，
    # 让人去改产物，下次重跑就会被参数改写或被判成空壳，来回反复。
    warn "生成的配置里这些库地址为空：${_miss# }"
    warn "  请补在这些位置（当前生效的参数文件：${ENVFILE_ARG:-未使用参数文件，走环境变量}）："
    # 库名后缀各取各的：ICU / DOC 不是 TARGET_DB，照抄会把地址指到科研库。
    # 达梦的 URL 不带库名（DM8 库即 schema），后缀为空。
    if [ "$DB_DIALECT" = "dm" ]; then
      _sfx_icu=""; _sfx_doc=""; _sfx_res=""
    else
      _sfx_icu="/${ICU_SCHEMA:-<ICU_SCHEMA>}"
      _sfx_doc="/${DOC_SCHEMA:-<DOC_SCHEMA>}"
      _sfx_res="$URL_DB_SUFFIX"
    fi
    case "$_miss" in
      *icu*)      warn "    ICU_URL=${JDBC_SCHEME}<HOST>:<PORT>$_sfx_icu" ;;
    esac
    case "$_miss" in
      *doctor*)   warn "    DOC_URL=${JDBC_SCHEME}<HOST>:<PORT>$_sfx_doc" ;;
    esac
    case "$_miss" in
      *research*) warn "    RESEARCH_URL=${JDBC_SCHEME}<HOST>:<PORT>$_sfx_res" ;;
    esac
    warn "  三项都要填（不是只填 RESEARCH_URL）：第 3 步只要 research，但缺 icu/doc 时服务启动会自检失败。"
    warn "  补好后重跑本脚本即可：它只会把这些空着的 url 行补上，配置里其它手改内容保持不动。"
  fi
fi

# ---------- 3. 数据库初始化 ----------
step "初始化科研库 $TARGET_DB（建库 / 建表）"

# 建表脚本位置同样两种布局都认：
#   交付包  = $ROOT/sql/<方言>/
#   源码仓库 = $ROOT/deploy/sql/<方言>/
SQL_DIR=""
for _d in "$ROOT/sql/$DB_DIALECT" "$ROOT/deploy/sql/$DB_DIALECT"; do
  if [ -d "$_d" ]; then SQL_DIR="$_d"; break; fi
done
if [ -z "$SQL_DIR" ]; then
  err "缺少建表脚本目录（找过 sql/$DB_DIALECT 与 deploy/sql/$DB_DIALECT）"
  err "  交付包应包含 sql/mysql 与 sql/dm 两套（同一模型的两种方言）"
  exit 1
fi

# SQL 清单自检：清单里的文件必须真实存在；目录下不应有登记不进去的脚本。
# 漏执行的 SQL 不会报错，只会让装出来的库静默少表 —— 那是装完才发现的高代价错误。
check_sql_manifest(){
  local f base missing="" unlisted=""
  for f in "${SQL_FILES[@]}"; do
    [ -f "$SQL_DIR/$f" ] || missing="$missing $f"
  done
  for f in "$SQL_DIR"/*.sql; do
    base="$(basename "$f")"
    # OPTIONAL_SQL_FILES 里的脚本已明确登记为「按设计不自动执行」，
    # 不该再报「未登记」——那条警告的语义是「漏登记了」，
    # 而 017/018 是刻意不执行的。把两者混为一谈会让运维以为清单缺项。
    case " ${SQL_FILES[*]} ${OPTIONAL_SQL_FILES[*]} " in *" $base "*) continue ;; esac
    # install-all.sql 是打包时合成的「DBA 一次性脚本」，不是独立的一份，
    # 不该也不会被本脚本执行（列进未登记清单只会制造噪音）。
    [ "$base" = "install-all.sql" ] && continue
    unlisted="$unlisted $base"
  done
  if [ -n "$missing" ]; then
    err "SQL 清单里登记的脚本不存在:$missing"
    exit 1
  fi
  if [ -n "$unlisted" ]; then
    warn "sql/$DB_DIALECT/ 下有未登记进 SQL_FILES 的脚本:$unlisted"
    warn "  需要执行 → 加进 install.sh 的 SQL_FILES；确认不需要 → 从目录移除"
  fi
}

# ---------- db-init 工具（JDBC 通道）----------
# tools/db-init/DbInit.class 是预编译产物；若 .java 比 .class 新（改了源码没重编译就打包），
# 现场重编译，否则跑的还是旧逻辑。产物不全就回退用自带 class。
DBINIT_CP=""
# DbInit 的 class 是否成组齐全。
# ⚠️ 只判 DbInit.class 存在是不够的：内部类（DbInit$Failure 等）是 javac 单独产出的，
#    运行时才加载。缺一个时表现是「探测正常、建表跑到一半抛 NoClassDefFoundError」——
#    那一轮已经建好了若干张表，日志里还有「表已存在，跳过」，看起来离成功很近，
#    实际崩在错误处理路径上，极难定位。故这里按「有主 class 就要有同名前缀的全部 class」判。
dbinit_classes_ok(){
  local d="$1" main="$1/DbInit.class" n
  [ -f "$main" ] || return 1
  # 统计同前缀的内部类个数：`ls` 的 glob 只匹配文件名，不受目录里其它文件影响
  n=$(ls -1 "$d" 2>/dev/null | grep -c '^DbInit[$.]' || true)
  case "${n:-0}" in
    *[!0-9]*) n=0 ;;
  esac
  # 主 class 本身算一个；内部类至少应有 Failure 一个（当前源码固定如此）。
  # 这里不写死具体名字：以后新增内部类，只要随包带全，判据自动成立。
  [ "$n" -ge 2 ]
}

resolve_dbinit_cp(){
  DBINIT_CP=""
  local dir="$ROOT/tools/db-init"
  [ -d "$dir" ] || return 0
  # 优先自己在现场重编译（当 .java 比 .class 新，或 class 明显不全时）。
  # 现场有 javac 时这是最可靠的路径：一次编译必然把所有内部类一起产出。
  if command -v javac >/dev/null 2>&1 && [ -f "$dir/DbInit.java" ] \
     && { [ ! -f "$dir/DbInit.class" ] || ! dbinit_classes_ok "$dir" \
          || [ "$dir/DbInit.java" -nt "$dir/DbInit.class" ]; }; then
    info "编译 JDBC 工具（源码较新或 class 不完整）..."
    mkdir -p "$ROOT/tools/db-init-classes"
    if javac -encoding UTF-8 -d "$ROOT/tools/db-init-classes" "$dir/DbInit.java" >/dev/null 2>&1 \
       && dbinit_classes_ok "$ROOT/tools/db-init-classes"; then
      DBINIT_CP="$ROOT/tools/db-init-classes"
      return 0
    fi
    warn "javac 编译失败，回退使用交付包自带的 class"
  fi
  # 回退：必须是「成组齐全」的目录，否则宁可判为「无此通道」，
  # 让脚本在探测阶段就报「包不完整」，而不是等建表跑到一半才崩。
  if dbinit_classes_ok "$dir"; then DBINIT_CP="$dir"; return 0; fi
  if dbinit_classes_ok "$ROOT/tools/db-init-classes"; then
    DBINIT_CP="$ROOT/tools/db-init-classes"; return 0
  fi
  if [ -f "$dir/DbInit.class" ] || [ -f "$ROOT/tools/db-init-classes/DbInit.class" ]; then
    warn "DbInit 的 class 不完整（缺内部类，如 DbInit\$Failure.class）"
    warn "  缺内部类会在建表执行到一半抛 NoClassDefFoundError，故不启用 JDBC 通道。"
    warn "  有 javac 的话删掉这些 class 后重跑本脚本会自动重编译。"
  fi
  return 0
}

# 从 app.jar 解出两个 JDBC 驱动，供 DbInit 使用。
# 为什么不额外分发 driver jar：app.jar 里已经有（BOOT-INF/lib/DmJdbcDriver18-8.1.3.140.jar
# 与 mariadb-java-client-3.3.3.jar），再放一份就多一个会与版本漂移的副本。
DRIVER_DIR=""
extract_drivers(){
  DRIVER_DIR=""
  [ -f "$JAR" ] || return 1
  command -v jar >/dev/null 2>&1 || command -v unzip >/dev/null 2>&1 || return 1
  local out="$TMP_WORK/drivers"
  mkdir -p "$out"
  if command -v unzip >/dev/null 2>&1; then
    ( cd "$out" && unzip -o -q "$JAR" 'BOOT-INF/lib/*' >/dev/null 2>&1 ) || return 1
  else
    ( cd "$out" && jar xf "$JAR" BOOT-INF/lib >/dev/null 2>&1 ) || return 1
  fi
  local found=""
  local f
  for f in "$out"/BOOT-INF/lib/*.jar; do
    case "$(basename "$f")" in
      mariadb-java-client-*.jar|DmJdbcDriver*.jar) found="$found:$f" ;;
    esac
  done
  [ -n "$found" ] || return 1
  DRIVER_DIR="$out/BOOT-INF/lib"
  printf '%s' "${found#:}"
  return 0
}

# 逐文件拼接 SQL 并保证文件之间有换行分隔。
# ⚠️ 不能用 cat 直接拼接：脚本若以注释行结尾且没有末尾换行，下一个文件的首行会被并进
# 那行注释里 —— 表现为「某个脚本的首条语句凭空消失」，且不报任何错。
# 开头注入 SET NAMES utf8mb4：客户端默认字符集跟随 locale，在 LANG=C（sudo /
# 无 locale 的服务器）下会退化成 latin1。本项目脚本里没有 COMMENT '中文'，
# 但库是 utf8mb4 且中文注释广泛存在，统一声明一次代价极低、能排除一整类编码问题。
cat_sql_files(){
  local f
  printf 'SET NAMES utf8mb4;\n'
  for f in "$@"; do
    cat "$f"
    [ "$(tail -c 1 "$f" | od -An -tx1 | tr -d ' \n')" = "0a" ] || printf '\n'
  done
}

# 达梦 001 里有一处占位符：CREATE SCHEMA zing_ccr_db_prod AUTHORIZATION <RESEARCH_RW_USER>;
# ⚠️ 尖括号不是合法标识符，原样执行会直接语法报错 —— 而这是建库语句，报错即整轮失败。
# 换成当前连接用户是安全的：能连库并建 schema 的账号，就是要被授权的那一个；
# 若现场确实要授权给「别的账号」，那是 DBA 手工执行的场景（用 --skip-db），不该由脚本猜。
# 只替换这一处，其余脚本已逐份确认无占位符（全库仅 2 处，均在本行前后注释里）。
DM_SQL_DIR_MARK="<RESEARCH_RW_USER>"
cat_sql_files_dm(){
  local f
  for f in "$@"; do
    sed "s/$DM_SQL_DIR_MARK/$INIT_USER/g" "$f"
    [ "$(tail -c 1 "$f" | od -An -tx1 | tr -d ' \n')" = "0a" ] || printf '\n'
  done
}

# 探测库内是否已有业务表。结果写入全局 EXIST_COUNT（"0"/正整数/空）。
# 空 = 探测没跑成，与「确实没有」必须区分：混为一谈会把老库当空库重建。
# 三通道探测（mysql 客户端 / 达梦 disql / JDBC）：只靠客户端的话，没有客户端的现场每次都走全量初始化。
#
# 失败时额外写两个全局变量，供失败提示说清「到底试过哪条、为什么没成」：
#   PROBE_REASON  最近一条通道给不出结果的原因（一句人话）
#   PROBE_TRIED   实际尝试过的通道与结论，逐条累积
# 数据库与业务系统不在同一台机器时，探测失败几乎全是网络/认证/库名问题，
# 只说「JDBC 探测失败」等于什么都没说 —— 现场无法判断该找网络还是找 DBA。
# 「通道不可用」与「通道试了但连不上」是两种信息，价值不同：
#   后者含对端给的错（Access denied / Unknown database / Connection refused），
#   是根因；前者只说本机缺东西，是环境限制。
# 若都用 PROBE_REASON=... 覆盖，最后写的那条（往往是 JDBC 不可用）
# 会盖掉前面真正连过库那条的报错，现场看到的仍是环境限制而非根因。
# 故不可用只占空槽。
_probe_keep_reason(){ [ -n "${PROBE_REASON:-}" ] || PROBE_REASON="$1"; }

# TCP 端口可达性预检：返回 0=通 1=不通 2=无法判断（没有 bash /dev/tcp 能力）
# 为什么要单独做：数据库与本机不同机时，探测失败的两种原因性质完全不同 ——
#   ① 端口不通  → 网络/防火墙/服务未开，找网络管理员
#   ② 端口通但认证失败 → 账号/口令/库名，找 DBA
# 原先两者都压缩成「JDBC 探测失败」，现场无法判断该找谁，来回问几轮才定。
# 这里用 bash 内建的 /dev/tcp，不依赖 telnet/nc（现场常没装）。
tcp_reachable(){
  local host="$1" port="$2" to="${3:-5}"
  [ -n "$host" ] && [ -n "$port" ] || return 2
  case "$host" in *[!0-9a-zA-Z.-]*) return 2 ;; esac   # 域名/IP 之外的形态不猜
  if [ -n "${TIMEOUT_BIN:-}" ]; then
    "$TIMEOUT_BIN" "$to" bash -c "exec 3<>/dev/tcp/$host/$port" >/dev/null 2>&1
    return $?
  fi
  ( exec 3<>"/dev/tcp/$host/$port" ) >/dev/null 2>&1
}

# 连上之后对端会不会「主动说话」，用于把「TCP 通」再细分成三种情况。
# 为什么必须分开：MySQL/MariaDB 在 TCP 建连成功后立刻下发握手包（协议版本 0x0a）。
#   · 收到握手包        → 真的是数据库，问题在认证/库名/权限
#   · 收不到（超时）    → 端口通了但后端没接上：端口映射/转发/负载均衡只做了 TCP 握手，
#                         或数据库实例卡死（崩溃恢复、连接数打满、磁盘满）
#   · 收到别的东西      → 这个端口跑着别的服务（有人把 SSH/HTTP 端口当成了库端口）
# 这三种情况的处置办法完全不同，混成一句「认证问题」会让人去改口令，全是白费。
# 输出：MYSQL / NOREPLY / OTHER（OTHER 时把前几个字节写进 GREETING_HEX 备查）
tcp_greeting(){
  local host="$1" port="$2" to="${3:-6}" hex
  GREETING_HEX=""
  [ -n "$host" ] && [ -n "$port" ] || { printf 'SKIP'; return 0; }
  case "$host" in *[!0-9a-zA-Z.-]*) printf 'SKIP'; return 0 ;; esac
  # dd 只读 8 字节就退出：握手包足够长，读够即可判定，不必等整包
  local inner="exec 3<>/dev/tcp/$host/$port && dd bs=1 count=8 <&3 2>/dev/null | od -An -tx1 | tr -d ' \\n'"
  if [ -n "${TIMEOUT_BIN:-}" ]; then
    hex="$("$TIMEOUT_BIN" "$to" bash -c "$inner" 2>/dev/null || true)"
  else
    hex="$(bash -c "$inner" 2>/dev/null || true)"
  fi
  hex="$(printf '%s' "$hex" | tr -d ' \r\n')"
  GREETING_HEX="$hex"
  [ -n "$hex" ] || { printf 'NOREPLY'; return 0; }
  # MySQL 握手包前 3 字节：负载长度(1) + 序号(固定 00) + 协议版本(固定 0a)。
  # 故 hex 的第 3~4 位是 00、第 5~6 位是 0a。
  if [ "$(printf '%s' "$hex" | cut -c3-4)" = "00" ] \
     && [ "$(printf '%s' "$hex" | cut -c5-6)" = "0a" ]; then
    printf 'MYSQL'; return 0
  fi
  printf 'OTHER'
}

probe_tables(){
  EXIST_COUNT=""
  PROBE_REASON=""
  PROBE_TRIED=""
  local url="$1" user="$2" pwd="$3" schema="$4" tables="$5"
  local _host _port
  _host="$(printf '%s' "$url" | sed -n 's|.*://\([^:/]*\).*|\1|p')"
  _port="$(printf '%s' "$url" | sed -n 's|.*://[^:]*:\([0-9]*\).*|\1|p')"
  [ -n "$_host" ] || _host="(连接串里解析不出主机，检查格式)"
  # ⚠️ 端口缺失时不能留空：
  #   留空会让下面的提示打成「本机连不上 <HOST>:，」（冒号后什么都没有），
  #   而实际客户端走的是默认端口 —— 显示与实际不一致，人照着实测命令去试，
  #   试的端口和脚本连的端口根本不是同一个，排查方向直接跑偏。
  #   故这里补上默认端口，并由 INIT_PORT_DEFAULTED 在提示里标明「是默认值」。
  local _port_src=""
  if [ -z "$_port" ]; then
    if [ "$DB_DIALECT" = "dm" ]; then _port=5236; else _port=3306; fi
    _port_src="（连接串未写端口，按默认 $_port）"
  fi
  PROBE_DESC="$_host:$_port"
  # ⚠️ PROBE_HOST 必须单独存：提示里的手工验证命令（mysql -h / disql user@host）
  #    要用它。曾经只在 PROBE_DESC 里拼了 host，PROBE_HOST 一直是空 ——
  #    现场看到的命令是「mysql -h  -P 14236」（-h 后面什么都没有），
  #    照着敲当然连不上，反而让人以为是脚本读错了地址。
  PROBE_HOST="$_host"
  PROBE_PORT="$_port"
  PROBE_PORT_SRC="$_port_src"

  # 达梦客户端通道：原先这一支根本没有（只有 mysql 那支），
  # 于是只装了 disql 的现场 probe_tables 必然返回空 → fail-closed 停手。
  # 而报错文案还在提示「装 mysql / disql」，误导人以为是没装 disql。
  # 注意 db_exec 一直有 disql 分支：建表能走、探测不能走，两条路径行为不一致，这是缺陷。
  if [ "$DB_DIALECT" = "dm" ] && [ -n "$DB_DISQL" ]; then
    # IN 列表按大写构造：达梦标识符大小写敏感（本项目 ignoreCase=true），
    # 统一转大写配合 UPPER() 比较，避免因大小写差异数出 0 张。
    local inlist_dm
    inlist_dm="$(printf '%s' "$tables" | tr 'a-z' 'A-Z' | sed "s/,/','/g")"
    inlist_dm="'$inlist_dm'"
    # 输出会混 disql 的提示行（如「已连接」），故取最后一行且必须是纯数字，
    # 与 JDBC 通道同一判据：非数字一律视为「没探成」，绝不猜成 0。
    local dmout
    dmout="$(with_timeout "$DB_TIMEOUT" "$DB_DISQL" "$user/$pwd@$DM_HOST_PORT" \
        -e "SELECT COUNT(*) FROM ALL_TABLES WHERE UPPER(OWNER)=UPPER('$schema') AND UPPER(TABLE_NAME) IN ($inlist_dm)" \
        2>/dev/null < /dev/null | tr -d '\r' | tail -1 || true)"
    case "$dmout" in
      ''|*[!0-9]*)
        PROBE_TRIED="$PROBE_TRIED
disql $DM_HOST_PORT → 未取到数字（连接或查询失败）"
        PROBE_REASON="disql 探测失败（$DM_HOST_PORT）：账号/口令/端口不可用，详见下方手工验证命令"
        ;;
      *) EXIST_COUNT="$dmout"; return 0 ;;
    esac
  else
    PROBE_TRIED="$PROBE_TRIED
disql → 未找到（本机未安装达梦客户端或不在常见路径）"
  fi

  if command -v mysql >/dev/null 2>&1 && [ "$DB_DIALECT" = "mysql" ]; then
    local host port db
    host="$(printf '%s' "$url" | sed -n 's|.*mariadb://\([^:/]*\).*|\1|p')"
    port="$(printf '%s' "$url" | sed -n 's|.*mariadb://[^:]*:\([0-9]*\).*|\1|p')"
    db="$(printf '%s' "$url" | sed -n 's|.*mariadb://[^/]*/\([^?]*\).*|\1|p')"
    [ -n "$port" ] || port=3306
    [ -n "$host" ] || host=127.0.0.1
    [ -n "$db" ] || db="$schema"
    # 必须数「清单里命中了多少张」，不能只查第一张：
    # 只查第一张时，装了一半的库（第一份脚本成功、后面失败）会被判成「已完成」而跳过建表。
    local inlist
    inlist="$(printf "'%s'" "$(printf '%s' "$tables" | sed "s/,/','/g")")"
    # ⚠️ 这里刻意不带 -D <库名>：探测的目的正是判断「这个库有没有」，
    #    而全新库上 -D 会让客户端在连接阶段就报 1049 Unknown database，
    #    探测因此被判成「没探成」，进而触发 fail-closed 停手 —— 全新库永远装不上。
    #    查询走 information_schema，本来就不依赖当前库。
    local n mout
    # ⚠️ stderr 必须留下来：mysql 客户端的错误消息就在 stderr
    #    （Access denied / Can't connect to MySQL server / Unknown database）。
    #    原来写 2>/dev/null，等于把「为什么没连上」直接扔掉，
    #    现场只剩一句「无可用客户端且 JDBC 探测失败」。
    mout="$(with_timeout "$DB_TIMEOUT" env MYSQL_PWD="$pwd" mysql \
          --connect-timeout="$DB_TIMEOUT" -h "$host" -P "$port" -u "$user" -N -B -e \
        "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='$schema' AND TABLE_NAME IN ($inlist);" 2>&1 || true)"
    n="$(printf '%s' "$mout" | grep -E '^[0-9]+$' | tail -1)"
    case "$n" in
      ''|*[!0-9]*)
        local mline
        # ⚠️ 不能只取「第一行非空」：mysql 在 -N -B 下成功时只输出数字，
        #    失败时 stderr 混进来。必须先剔掉纯数字行，否则会把结果行当错误。
        mline="$(printf '%s' "$mout" | tr -d '\r' | grep -a -v '^[[:space:]]*$' \
                 | grep -a -vE '^[0-9]+$' | head -1 | sed 's/^mysql: *//; s/^\[ERROR\] *//')"
        if [ -n "$mline" ]; then
          PROBE_TRIED="$PROBE_TRIED
mysql ${host}:${port} → $mline"
          # 真正连过库的通道，其报错（Access denied / Can't connect / Unknown database）
          # 比后面「通道不可用」有价值得多，故只在这个槽还空着时才写。
          [ -n "$PROBE_REASON" ] || PROBE_REASON="$mline"
        else
          # ⚠️ 「无输出」不等于「端口不通」：端口已由 tcp_reachable 单独测过。
          #    原文案写「端口不通或被防火墙丢弃」，与上面刚打印的「端口可达」
          #    直接冲突，现场看到两句话打架，只会去怀疑哪一条是真的。
          #    真正含义是「连上了但服务端没应答（或应答被中途拦下）」。
          PROBE_TRIED="$PROBE_TRIED
mysql ${host}:${port} → 连上后无输出（服务端未应答，不是端口不通）"
          [ -n "$PROBE_REASON" ] || PROBE_REASON="mysql 客户端连上 ${host}:${port} 后收不到应答（服务端未下发握手包）"
        fi
        ;;
      *) EXIST_COUNT="$n"; return 0 ;;
    esac
  elif [ "$DB_DIALECT" = "mysql" ]; then
    PROBE_TRIED="$PROBE_TRIED
mysql → 未找到（本机未安装 mysql/mariadb 客户端）"
  fi

  if command -v java >/dev/null 2>&1; then
    resolve_dbinit_cp
    if [ -z "$DBINIT_CP" ]; then
      PROBE_TRIED="$PROBE_TRIED
JDBC → 不可用（包内缺 tools/db-init/DbInit.class）"
      _probe_keep_reason "JDBC 通道不可用：包内缺 tools/db-init/DbInit.class（交付包不完整）"
      return 0
    fi
    local cp
    cp="$(extract_drivers || true)"
    if [ -n "$cp" ]; then
      PROBE_DETAIL="JDBC"
      JDBC_DRIVER_OK="yes"
    else
      PROBE_TRIED="$PROBE_TRIED
JDBC → 不可用（从 app.jar 解不出驱动）"
      _probe_keep_reason "JDBC 通道不可用：从 app.jar 解不出驱动（jar 缺失或本机无 unzip/jar）"
      return 0
    fi
    local n jout
    # ⚠️ 必须套 with_timeout。原先是裸跑 java，JDBC 侧没有任何超时：
    #    目标库地址写错或网络不通时，驱动会一直重试而不返回，
    #    现场看到的是「卡在探测这一步，光标不动、没有输出」——
    #    既不知道在等什么，也不知道该不该 Ctrl-C。mysql 客户端那条有
    #    --connect-timeout 兜底，JDBC 这条没有，两条通道行为不一致。
    # 同时把 java 自身输出收进变量：JRE 21 以下跑 DbInit 会立刻报
    #    UnsupportedClassVersionError（class 是 65），那是「不可用」
    #    而不是「探测结果为 0」，不能静默当成「库是空的」继续建表。
    # 编码三件套不可省：DbInit 的提示是中文，而 JVM 的 stdout 编码默认跟随 locale。
    # LANG=C / POSIX（root 的 cron、部分 ssh 会话、sudo 保留环境）下 Java 8 会按
    # ANSI_X3.4-1968(ASCII) 输出，中文变成 `?`；而「失败原因」恰恰是日志里唯一
    # 能自证根因的一句，编码错位等于把它毁掉，现场只能看到一串问号。
    #   file.encoding        Java 8 用它决定 System.out 的默认编码（主力）
    #   sun.stdout.encoding  Java 8 显式指定 stdout 编码
    #   sun.stderr.encoding  同上，stderr
    # 新版本 JDK 忽略不认识的属性，无害；JDK19+ 另有 stdout.encoding，一并给出。
    jout="$(with_timeout "$DB_TIMEOUT" "${JAVA_CMD:-java}" \
              -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 \
              -Dsun.stderr.encoding=UTF-8 -Dstdout.encoding=UTF-8 \
              -cp "$cp:$DBINIT_CP" DbInit --probe \
              "$url" "$user" "$pwd" "$schema" "$tables" 2>&1 || true)"
    n="$(printf '%s' "$jout" | tail -1)"
    case "$jout" in
      *UnsupportedClassVersionError*)
        PROBE_TRIED="$PROBE_TRIED
JDBC → 不可用（本机 java 版本过低）"
        _probe_keep_reason "JDBC 通道不可用：本机 java 版本低于 DbInit 编译目标"
        return 0
        ;;
    esac
    # 只有纯数字才算探测成功；空串或任何日志都视为「没探成」。
    # ⚠️ 失败时必须把 DbInit 的原始输出留下来：它首行就是
    #    「[db-init] 失败: 网络通信异常」「Access denied」「Unknown database」
    #    这类直指根因的消息。原来这个变量被算完就丢掉，现场只看到
    #    「JDBC 探测失败」五个字 —— 数据库与业务系统不同机时，
    #    这句话恰恰把「端口不通 / 账号不对 / 库名不对 / 防火墙」全盖住了，
    #    人只能盲猜。留下来不是为了好看，是唯一能自证根因的东西。
    case "$n" in
      ''|*[!0-9]*)
        local jreason
        jreason="$(probe_failure_reason "$jout")"
        PROBE_TRIED="$PROBE_TRIED
JDBC（java -cp app.jar 内驱动）→ $jreason"
        # JDBC 是真正去连库的通道，它的报错最有价值，无条件写到槽里；
        # 若前面 mysql 通道已经拿到更具体的错，这里也不该盖掉它。
        [ -n "$PROBE_REASON" ] || PROBE_REASON="$jreason"
        ;;
      *) EXIST_COUNT="$n" ;;
    esac
  else
    PROBE_TRIED="$PROBE_TRIED
JDBC → 未尝试（本机没有 java）"
    _probe_keep_reason "本机没有 java，JDBC 兜底通道不存在"
  fi
  return 0
}

# 从 DbInit 的输出里提炼一句可读的失败原因。取第一条非空、且不是明细行的内容：
# 明细行形如「  map_patient = 缺失」，而失败消息是「[db-init] 失败: ...」。
probe_failure_reason(){
  local out="$1" line
  # ⚠️ grep 必须带 -a：DbInit 的输出若混进一个非文本字节（驱动偶尔会写出二进制片段），
  #    grep 会把整个输入判成 binary 并只回一句「Binary file (standard input) matches」——
  #    那句话会被当成「失败原因」显示给现场，比不显示更糟。
  line="$(printf '%s' "$out" | tr -d '\r' | grep -a -v '^[[:space:]]*$' \
        | grep -a -v ' = 存在$' | grep -a -v ' = 缺失$' | grep -a -v '^dialect=' | head -1)"
  if [ -z "$line" ]; then
    # 一个字都没输出：多半是被 with_timeout 杀掉（连接挂起不返回）
    if [ -n "${TIMEOUT_BIN:-}" ]; then
      printf 'JDBC 探测无任何输出（%s 秒超时或进程异常退出），通常是对端端口不通/被防火墙丢弃' "$DB_TIMEOUT"
    else
      printf 'JDBC 探测无任何输出（进程异常退出）'
    fi
    return 0
  fi
  printf '%s' "$line" | sed 's/^\[db-init\]\s*//'
}

# 给命令套一个超时上限。
# 起因：DDL 一旦撞上元数据锁就会一直等，MariaDB 的 lock_wait_timeout 默认 31536000 秒
# （一年）—— 现场看到的是「停在某一步不动，没有报错、日志也不再输出」，
# 分不清是卡死还是慢。加上限后至少能返回 124 并给出方向。
# 极简环境可能没有 coreutils 的 timeout，那就原样跑（不能用 `timeout || true` 包住，
# 那会把真正的失败也吞成成功）。
TIMEOUT_BIN="$(command -v timeout 2>/dev/null || true)"
with_timeout(){
  local secs="$1"; shift
  if [ -n "${TIMEOUT_BIN:-}" ]; then
    "$TIMEOUT_BIN" "$secs" "$@"
  else
    "$@"
  fi
}
# 短操作（探测、建库、计数）用 DB_TIMEOUT；导 SQL 是分钟级，用 SQL_TIMEOUT 兜底
DB_TIMEOUT="${DB_TIMEOUT:-60}"
SQL_TIMEOUT="${SQL_TIMEOUT:-600}"

# 达梦专属：确保目标模式已存在，不存在就先用「不带 schema= 的引导串」建出来。
#
# 【为什么这一步不能交给 001_schemas.sql 自己】
# 达梦驱动连库时就校验 schema，不存在直接「无效的模式名」——连不上。而 001 的内容
# 恰恰是 CREATE SCHEMA，它需要先连上才能执行。删库重建 / 全新空库必然撞上这个死锁，
# 表现为：install.sh 第 3 步报「无效的模式名」，且提示把人引向「账号/口令」，
# 现场查口令永远查不出问题。
#
# 【为什么不干脆把 schema= 从配置里去掉】
# 运行期有 SQL 依赖默认模式定位（AuthService 的 FROM job_sys_user 不带前缀）。
# 去掉 schema= 会把「连不上」换成「登录失败」，是拿一个问题换另一个。
# 所以只在建模式这一步用引导串，建完立刻回到带 schema= 的正常串。
#
# 返回 0=模式已就绪（原本就有 / 刚建成功）1=建不出来（此时如实报错，不硬往下走）
ensure_dm_schema(){
  [ "$DB_DIALECT" = "dm" ] || return 0
  [ -n "${INIT_URL:-}" ] || return 0

  local boot_url
  boot_url="$(dm_url_strip_schema "$INIT_URL")"
  # schema= 本来就没写：说明连接串不预设模式，建模式交给 001，无需特殊处理
  if [ "$boot_url" = "$INIT_URL" ]; then
    return 0
  fi

  # 先查一次：已有模式就什么都不做（绝大多数升级场景走这条，零额外开销）
  local exist_sql="SELECT COUNT(*) FROM SYS.SYSOBJECTS WHERE TYPE\$ = 'SCH' AND UPPER(NAME) = UPPER('$TARGET_DB')"
  local cnt="" boot_log="$LOG_DIR/zing-ccr-schema-boot.log"

  # 【通道选择：JDBC 优先，disql 次之】
  # 不能只依赖 disql：本项目包内自带 DbInit + 达梦驱动，而现场常常没有
  # 达梦客户端。只走 disql 的话，没装客户端的机器上这一步静默放行，
  # 随后建表必然因「无效的模式名」失败 —— 等于没修。
  # 探测连接串用「无 schema=」的引导串：模式不存在时 JDBC 也能连上查系统视图。
  _dm_boot_sql(){
    # $1 = 要执行的 SQL。成功返回 0，输出写到 stdout。
    local q="$1"
    # 自己解析一次 DbInit 的 classpath：不能指望别的分支先调用过 resolve_dbinit_cp
    # （探测在模式建好之前就失败了，那条路径根本走不到）。
    if [ -z "${DBINIT_CP:-}" ]; then resolve_dbinit_cp || true; fi
    if [ -n "${DBINIT_CP:-}" ]; then
      local cp
      cp="$(extract_drivers || true)"
      if [ -n "$cp" ]; then
        printf '%s\n' "$q" > "$TMP_WORK/_boot_one.sql"
        with_timeout "$DB_TIMEOUT" "${JAVA_CMD:-java}" \
            -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 \
            -Dsun.stderr.encoding=UTF-8 -Dstdout.encoding=UTF-8 \
            -cp "$cp:$DBINIT_CP" DbInit --exec \
            "$boot_url" "$INIT_USER" "$INIT_PWD" "$TMP_WORK/_boot_one.sql" 2>&1
        return $?
      fi
    fi
    if [ -n "${DB_DISQL:-}" ]; then
      with_timeout "$DB_TIMEOUT" "$DB_DISQL" "$INIT_USER/$INIT_PWD@$DM_HOST_PORT" -e "$q" 2>&1 </dev/null
      return $?
    fi
    return 2
  }

  # 查模式是否存在。JDBC 的 --exec 不打印结果集（只跑不回显），
  # 故这里用 disql 走查询；没有 disql 时无法先判断，直接尝试建（建失败再报错）。
  if [ -n "${DB_DISQL:-}" ]; then
    cnt="$(with_timeout "$DB_TIMEOUT" "$DB_DISQL" "$INIT_USER/$INIT_PWD@$DM_HOST_PORT" \
        -e "$exist_sql" 2>/dev/null </dev/null | tr -d '\r' | tail -1 || true)"
    case "$cnt" in
      ''|*[!0-9]*) cnt="" ;;
    esac
  fi

  if [ "$cnt" = "0" ] || [ -z "$cnt" ]; then
    # cnt 为空 = 没 disql 查不了，或查询失败 —— 两种情况都要尝试建，
    # 因为「已存在」时 CREATE SCHEMA 会报「模式已存在」，那是无害的。
    info "确保目标模式 $TARGET_DB 存在（用不带 schema= 的引导连接）"
    local crc=0 _out=""
    _out="$(_dm_boot_sql "CREATE SCHEMA $TARGET_DB AUTHORIZATION $INIT_USER;")" || crc=$?
    printf '%s\n' "$_out" > "$boot_log"
    if [ "$crc" != "0" ]; then
      # 模式已存在不算失败：重复执行到这里（例如上一次已经建过）属于正常
      case "$_out" in
        *已存在*|*already*exist*|*EXISTS*) : ;;
        *)
          err "建不出目标模式 $TARGET_DB（详见 $boot_log）"
          err "  这一步用不带 schema= 的连接串执行 CREATE SCHEMA，与建表走的是同一账号："
          err "    ${INIT_USER}@${DM_HOST_PORT}"
          err "  常见原因：该账号没有 CREATE SCHEMA 权限（需 DBA 授予），或模式归属另有约定。"
          err "  手工执行这一句后重跑本脚本即可："
          err "    CREATE SCHEMA $TARGET_DB AUTHORIZATION $INIT_USER;"
          return 1
          ;;
      esac
    else
      ok "目标模式 $TARGET_DB 已就绪（归属 $INIT_USER）"
    fi
  fi
  return 0
}

# 执行若干 SQL 文件：客户端 → JDBC 工具。返回 0=成功 1=执行报错 2=无可用通道 124=超时
db_exec(){
  local logfile="$1"; shift
  local files=("$@")
  # 连接参数一律从全局 INIT_* 读：调用点使用 `${files[@]}` 展开，
  # 若这里再按位置取参数，会把第一个 .sql 文件名当成连接串。

  # a) 本机客户端
  if [ "$DB_DIALECT" = "mysql" ] && command -v mysql >/dev/null 2>&1; then
    # ⚠️ 绝不带 -D "$INIT_DB"：001 的职责就是建这个库，库此刻还不存在，
    #    客户端会在连接阶段报 1049 Unknown database，001 里的 CREATE DATABASE 根本跑不到。
    #    本项目各份脚本全部用「库名全限定」写法（CREATE TABLE zing_ccr_db_prod.xxx），
    #    不依赖当前库，所以不带 -D 完全安全 —— 这一点已逐条核对过 37 条语句。
    # 客户端超时走 --connect-timeout（连不上时别干等），整体时长走 with_timeout
    cat_sql_files "${files[@]}" | with_timeout "$SQL_TIMEOUT" \
        env MYSQL_PWD="$INIT_PWD" mysql --connect-timeout="$DB_TIMEOUT" \
        -h "$INIT_HOST" -P "$INIT_PORT" -u "$INIT_USER" >"$logfile" 2>&1
    return $?
  fi
  if [ "$DB_DIALECT" = "dm" ] && [ -n "$DB_DISQL" ]; then
    # 达梦走 cat_sql_files_dm：001 的 AUTHORIZATION <RESEARCH_RW_USER> 必须替换，
    # 否则建库语句语法错误，整轮直接失败。
    cat_sql_files_dm "${files[@]}" | with_timeout "$SQL_TIMEOUT" \
        "$DB_DISQL" "$INIT_USER/$INIT_PWD@$DM_HOST_PORT" >"$logfile" 2>&1
    return $?
  fi

  # b) JDBC 工具
  if command -v java >/dev/null 2>&1; then
    resolve_dbinit_cp
    local cp
    cp="$(extract_drivers || true)"
    if [ -n "$DBINIT_CP" ] && [ -n "$cp" ]; then
      # JDBC 通道同样要先替换达梦占位符：DbInit 直接读原始文件，不做替换。
      # 为此把替换后的内容写进临时文件再交给它 —— 不能指望工具自己知道方言占位符。
      local exec_files=("${files[@]}")
      if [ "$DB_DIALECT" = "dm" ]; then
        local vf="$TMP_WORK/sql-dm-fixed.sql" _f
        : > "$vf"
        cat_sql_files_dm "${files[@]}" > "$vf"
        exec_files=("$vf")
        info "达梦占位符已替换（$DM_SQL_DIR_MARK -> $INIT_USER）"
      fi
      # 同样带编码三件套：这里写的是建表日志，
      # 而「[db-init] 失败: 用户名或密码错误」正是日志里唯一能自证根因的一句，
      # 编码错位后它变成问号，现场无从判断。
      with_timeout "$SQL_TIMEOUT" java \
          -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 \
          -Dsun.stderr.encoding=UTF-8 -Dstdout.encoding=UTF-8 \
          -cp "$cp:$DBINIT_CP" DbInit --exec \
          "$INIT_URL" "$INIT_USER" "$INIT_PWD" "${exec_files[@]}" >"$logfile" 2>&1
      return $?
    fi
  fi
  return 2
}

# ---------- 达梦 disql 定位 ----------
DB_DISQL=""
detect_disql(){
  local p
  # ⚠️ 全部用 if 而非 `cmd && var=...`：脚本开头有 set -e，
  # `cmd && var=...` 在 cmd 失败时整条 AND-list 返回非 0，会让 install.sh 直接退出。
  if command -v disql >/dev/null 2>&1; then DB_DISQL="disql"; fi
  if [ -z "$DB_DISQL" ]; then
    for p in /opt/dmdbms/bin/disql /dm8/bin/disql /opt/dm8/bin/disql /dmdbms/bin/disql \
             /home/dmdba/dmdbms/bin/disql /usr/local/dmdbms/bin/disql \
             /data/dmdbms/bin/disql /app/dmdbms/bin/disql /usr/local/bin/disql; do
      if [ -x "$p" ]; then DB_DISQL="$p"; break; fi
    done
  fi
  if [ -z "$DB_DISQL" ]; then
    DB_DISQL="$(timeout 3 find / -name disql -type f 2>/dev/null | head -1 || true)"
  fi
}
detect_disql

# 从配置里读出 research 连接串（避免要求用户重复输入）
# 复用 cfg_url 的解析：原实现 grep -A6 '^  research:'，一旦 research 段里
# 先出现别的键（如 pool）或间距变化就取不到 —— 与上面判空壳用的是同一份解析，
# 避免「判空壳时能读到、这里读不到」这种自相矛盾。
read_research_url(){
  [ -f "$APPCFG" ] || return 1
  local v
  v="$(cfg_url research)"
  [ -n "$v" ] || return 1
  printf '%s' "$v"
}
RESEARCH_URL_RESOLVED="${RESEARCH_URL:-$(read_research_url || true)}"

# ---------- 应用登录口令：环境变量优先 ----------
# 013_sys_user.sql 里的 admin 摘要只是**默认值**（交付包内公开，任何拿到包的人都知道）。
# CCR_ADMIN_PASS 非空时，建库后用同一个 SHA-256 算法覆盖它；
# 明文不进命令行、不进 SQL 文件、不进日志 —— SQL 里只出现 64 位十六进制摘要。
# 注意这里的口令是**应用登录**口令；数据库 research 账号口令 RESEARCH_PWD 是另一回事，
# 两者不能混用（改错对象会导致下一次连库直接失败）。
ADMIN_PASS_APPLIED="no"

admin_pass_hash(){
  local plain="${CCR_ADMIN_PASS:-}" hex="" rc=0
  [ -n "$plain" ] || return 1
  if command -v sha256sum >/dev/null 2>&1; then
    hex="$(printf '%s' "$plain" | sha256sum)" && hex="${hex%% *}" || rc=2
  elif command -v openssl >/dev/null 2>&1; then
    hex="$(printf '%s' "$plain" | openssl dgst -sha256)" && hex="${hex##* }" || rc=2
  elif command -v python3 >/dev/null 2>&1; then
    hex="$(CCR_PLAIN="$plain" python3 -c 'import hashlib,os,sys; sys.stdout.write(hashlib.sha256(os.environ["CCR_PLAIN"].encode("utf-8")).hexdigest())')" || rc=2
  else
    rc=2
  fi
  [ "$rc" = 0 ] || return "$rc"
  # 摘要必须先验形状再拼进 SQL：64 位十六进制之外的一律拒绝，杜绝引号/反斜杠注入。
  case "$hex" in ''|*[!0-9a-fA-F]*) return 2 ;; esac
  [ "${#hex}" = 64 ] || return 2
  printf '%s' "$hex"
}

# 只在 init_db() 内调用：这里 INIT_* 连接参数已就绪，且三通道（mysql / disql / JDBC）
# 都复用现成的 db_exec，不必写第二套连接逻辑。
apply_admin_pass(){
  [ -n "${CCR_ADMIN_PASS:-}" ] || return 0
  local hash rc=0 logfile="$LOG_DIR/admin-pass.log" sqlfile="$TMP_WORK/admin-pass.sql"
  hash="$(admin_pass_hash)" || rc=$?
  if [ "$rc" != 0 ]; then
    err "已设置 CCR_ADMIN_PASS，但本机算不出 SHA-256 摘要（需 sha256sum / openssl / python3 之一）。"
    err "  不能跳过——跳过就意味着部署后仍是交付包里公开的默认口令 zing@123。"
    exit 1
  fi
  printf "UPDATE zing_ccr_db_prod.job_sys_user\n   SET pwd_hash = '%s', update_time = CURRENT_TIMESTAMP\n WHERE username = 'admin';\n" "$hash" > "$sqlfile"
  db_exec "$logfile" "$sqlfile" || rc=$?
  if [ "$rc" != 0 ]; then
    err "按 CCR_ADMIN_PASS 覆盖 admin 口令失败（rc=$rc，详见 $logfile）。"
    err "  库里的 admin 仍是默认口令，请勿对外提供服务；修好数据库通道后重跑本脚本。"
    exit 1
  fi
  ADMIN_PASS_APPLIED="yes"
  ok "admin 口令已按 CCR_ADMIN_PASS 覆盖（SQL 与日志中均无明文）"
}

init_db(){
  check_sql_manifest
  local files=()
  local f
  for f in "${SQL_FILES[@]}"; do files+=("$SQL_DIR/$f"); done
  local logfile="$LOG_DIR/zing-ccr-dbinit.log"

  # 连接参数：以 research（唯一可写库）为准
  INIT_URL="$RESEARCH_URL_RESOLVED"
  INIT_USER="${RESEARCH_USER:-}"
  INIT_PWD="$RESEARCH_PWD"
  INIT_DB="$TARGET_DB"
  INIT_HOST="$(printf '%s' "$INIT_URL" | sed -n 's|.*://\([^:/]*\).*|\1|p')"
  INIT_PORT="$(printf '%s' "$INIT_URL" | sed -n 's|.*://[^:]*:\([0-9]*\).*|\1|p')"
  # 达梦 disql 的连接串要 host:port 形式（不带 jdbc:dm:// 前缀，也不带 ?参数）
  DM_HOST_PORT="$(printf '%s' "$INIT_URL" | sed 's|jdbc:dm://||; s|?.*||')"
  INIT_PORT_DEFAULTED=""
  if [ -z "$INIT_PORT" ]; then
    if [ "$DB_DIALECT" = "dm" ]; then INIT_PORT=5236; else INIT_PORT=3306; fi
    INIT_PORT_DEFAULTED="yes"
  fi

  # ⚠️ 连接串有两个来源，且**参数文件优先**：RESEARCH_URL（来自 ccr-install.conf 或命令行）
  #    压过配置文件里的 datasources.research.url。这是刻意的（参数文件用来覆盖现场配置），
  #    但现场极易踩坑：手改 application.yml 里改成 :14236，脚本却仍连 3306 ——
  #    因为 ccr-install.conf 里存着一条没有端口的旧串，而它优先，且缺失端口时
  #    脚本按默认 3306 兜底，于是「改了个寂寞」，而且看不出为什么。
  #    故这里显式比对两处取值，不一致就当场报出来，让人知道该改哪一边。
  _cfg_url="$(read_research_url || true)"
  if [ -n "$_cfg_url" ] && [ "$_cfg_url" != "$INIT_URL" ]; then
    local _cfg_port
    _cfg_port="$(printf '%s' "$_cfg_url" | sed -n 's|.*://[^:]*:\([0-9]*\).*|\1|p')"
    warn "连接串来源不一致，本次使用的是参数文件里的那一条："
    warn "  实际使用（优先级高）: $INIT_URL"
    warn "  配置文件里写着        : $_cfg_url   ($APPCFG)"
    warn "  参数文件里的值永远压过配置文件。若配置里那条才是对的，请改这两处之一："
    warn "    ① 改参数文件：$ANSWER_FILE 里的 RESEARCH_URL（推荐，一处改完即生效）"
    warn "    ② 或删掉参数文件里那一行 RESEARCH_URL，让脚本回退去读配置文件"
    if [ -n "$_cfg_port" ] && [ -n "$INIT_PORT_DEFAULTED" ]; then
      warn "  ⚠️ 参数文件那条没写端口，脚本按默认 $INIT_PORT 去连；"
      warn "     而配置文件里写的是端口 $_cfg_port —— 这两个端口很可能不是同一个库。"
    fi
  fi

  if [ -z "$INIT_URL" ]; then
    err "无法确定 research 连接串（配置里 datasources.research.url 为空）"
    err "  取值顺序是：命令行/参数文件里的 RESEARCH_URL → $APPCFG 的 research.url，两处都空。"
    if [ -n "$ENVFILE_ARG" ]; then
      err "  参数文件 $ENVFILE_ARG 里请确认这一行存在且已填真实地址："
      err "    RESEARCH_URL=${JDBC_SCHEME}<HOST>:<PORT>$URL_DB_SUFFIX"
      err "  形如 RESEARCH_URL= 的空赋值、或仍是 <HOST> 占位符，都算没填。"
    fi
    err "  填好后重跑本脚本（带同一个 --env 参数文件）：bash $0 ${ENVFILE_ARG:+--env=$ENVFILE_ARG}"
    exit 1
  fi

  # 端口可达性只用于「提前给出人话级提示」，不参与任何判断：
  # 建表成不成，由后面真正连库的结果说了算。
  PROBE_TCP=""
  PROBE_GREETING=""
  if [ -n "$INIT_HOST" ] && [ -n "$INIT_PORT" ]; then
    if tcp_reachable "$INIT_HOST" "$INIT_PORT" 5; then
      PROBE_TCP="通"
      PROBE_GREETING="$(tcp_greeting "$INIT_HOST" "$INIT_PORT" 6 || true)"
      if [ "$PROBE_GREETING" = "MYSQL" ]; then
        info "端口可达：$INIT_HOST:$INIT_PORT 连通，已收到数据库握手包"
      else
        info "端口可达：$INIT_HOST:$INIT_PORT 连通（握手特征未判定，继续尝试连接）"
      fi
    else
      PROBE_TCP="不通"
      info "端口不可达：$INIT_HOST:$INIT_PORT 连不上（查防火墙/安全组/服务监听）"
    fi
  fi


  # 【必须先于 probe_tables 执行】
  # 探测同样走带 schema= 的连接串，模式不存在时它会一并失败，
  # 于是「探测没探成」与「模式没建」混在一起，现场无法区分。
  # 先把模式落实，后面的探测/建表/主键检查才都有意义。
  ensure_dm_schema || exit 1

  # ⚠️ 探测只是「先看看要不要跑」的优化，不再是「跑不跑得成」的前提。
  #    建表由 DbInit 幂等执行（对象存在就跳过），所以探测没结果也能安全往下跑：
  #    全新库 → 全部创建；已有库 → 全部跳过；半成品库 → 缺什么补什么。
  #    这正是不用写一大段诊断文案的原因 —— 早先 SQL 不可重跑，探测失败就必须停手，
  #    停手就得解释为什么、怎么办，于是提示越写越长。
  probe_tables "$INIT_URL" "$INIT_USER" "$INIT_PWD" "$TARGET_DB" "$KEY_TABLES"
  if [ -n "$EXIST_COUNT" ] && [ "$EXIST_COUNT" -gt 0 ] 2>/dev/null; then
    info "检测到 $TARGET_DB 已有业务表（$EXIST_COUNT/$KEY_TOTAL 张关键表命中）"
    info "  仍会执行建表脚本：已存在的对象自动跳过，缺的表/索引/列会补上（幂等，可重复执行）"
  elif [ -z "$EXIST_COUNT" ]; then
    # 探测已经拿到了具体原因（如「用户名或密码错误」）时，直接把账号摆出来。
    # 早先只写「探测没跑成，但建表幂等，继续执行」，语气是「没关系，往下走」；
    # 而真实情况是必然失败 —— 浪费一轮建表等待，最后还是停在同一处。
    case "${PROBE_REASON:-}" in
      *用户名或密码错误*|*认证*|*1045*|*Access*denied*|*password*)
        warn "探测已明确失败：${PROBE_REASON}（账号 ${INIT_USER:-<空>}）"
        warn "  这不是「探测的小毛病」，建表也一定会失败在同一个账号上。"
        warn "  先改 $ANSWER_FILE 里的 RESEARCH_USER / RESEARCH_PWD，再重跑。"
        if [ "${INIT_USER}" = "SYADBA" ]; then
          warn "  ⚠️ 账号名疑似笔误：达梦超级管理员是 SYSDBA（D 在前），不是 SYADBA。"
        fi
        ;;
      *)
        warn "探测没跑成${PROBE_REASON:+（$PROBE_REASON）}，但建表是幂等的，继续执行不会有副作用"
        ;;
    esac
  else
    info "目标库内暂无业务表，按全新库执行 ${#SQL_FILES[@]} 份建表脚本..."
  fi

  local rc=0
  db_exec "$logfile" "${files[@]}" || rc=$?
  if [ "$rc" = "2" ]; then
    err "无任何可用的数据库通道（既无 mysql 客户端 / disql，也无 DbInit 工具）"
    err "  手动执行方式（在能连库的机器上，按 001~014 顺序逐份执行）："
    err "    mysql -h <HOST> -P <PORT> -u <USER> < sql/mysql/001_schemas.sql"
    err "  注意不要加 -D $TARGET_DB：001 的职责是建这个库，加上会报 1049 Unknown database。"
    err "  执行完再跑：bash $0 --skip-db"
    exit 1
  fi
  if [ "$rc" = "124" ]; then
    err "建表执行超时（${SQL_TIMEOUT} 秒未返回），已中止（详见 $logfile）"
    err "  多半是数据库端在等元数据锁。另开窗口查谁在等锁："
    err "    SHOW FULL PROCESSLIST;   -- 关注 State 含 Waiting 的行"
    err "  超时只意味着「这一轮没跑完」，库不会因此变成半成品 —— 建表是幂等的，"
    err "  锁放掉之后直接重跑本脚本即可，已建成的对象会被跳过。"
    exit 1
  fi
  if [ "$rc" != "0" ]; then
    # ⚠️ 失败分两种，提示必须分开 —— 混在一起会把人引到错误的方向：
    #   ① 连不上库（账号/口令/网络）：日志里只有一句「[db-init] 失败: ...」，
    #      一条 SQL 都没执行，**没有 FAILED 行**。此时让人去 grep FAILED，
    #      只会得到"什么都没有"，反而以为是日志没写出来。
    #   ② 连上了但某些语句失败：日志里有「共执行 N 条语句」「FAILED ...」。
    # 判据是「共执行」那一行：只有真正跑过语句才会打印它。
    err "建表执行失败（rc=$rc，详见 $logfile）"
    if grep -q '共执行' "$logfile" 2>/dev/null; then
      err "  已连上库，但有语句执行失败。日志里的 FAILED 行给出了具体是哪一条、什么错："
      err "    grep -n 'FAILED' $logfile"
      err "  改掉对应问题后直接重跑本脚本 —— 建表是幂等的，已建成的表/索引/列会被跳过，"
      err "  不会重复创建，也不需要 DROP 库。"
    else
      # 连库就失败。这一类里**不止**账号/口令/网络一种原因，必须按错误原文分流 ——
      # NWSC-ICU-04 删库重建时踩过：达梦报「无效的模式名」，脚本却一律说
      # 「问题在账号/口令/网络」，现场照着去查口令，查不出所以然。
      # 驱动在连接阶段就校验 schema，模式不存在 = 建连失败，与口令毫无关系。
      _errline="$(tail -5 "$logfile" 2>/dev/null | tr -d '\r' | grep -a -v '^[[:space:]]*$' | tail -1)"
      case "$_errline" in
        *无效的模式名*|*模式名*无效*|*Invalid*schema*|*invalid*schema*)
          err "  连库就失败，但**不是账号或口令问题**：目标模式不存在。"
          err "    使用账号: ${INIT_USER:-<空>}"
          err "    目标实例: ${INIT_HOST:-?}:${INIT_PORT:-?}"
          err "    错误原文: $_errline"
          err ""
          err "  达梦驱动在连接阶段就校验 schema，模式不在就连不上 —— 与口令无关。"
          err "  建表脚本 001 的职责正是建这个模式，但它需要先连上才能执行，于是卡死。"
          err "  处理：用能连库的客户端（disql / DM 管理工具）手工建一次，再重跑本脚本："
          err "    CREATE SCHEMA $TARGET_DB AUTHORIZATION ${INIT_USER:-<user>};"
          err "  注意这句**不能**带 schema= 参数的连接去执行，否则同样连不上。"
          ;;
        *)
          err "  没连上库，一条 SQL 都没执行 —— 问题在账号/口令/网络，不在建表语句。"
          err "    使用账号: ${INIT_USER:-<空>}"
          err "    目标实例: ${INIT_HOST:-?}:${INIT_PORT:-?}"
          err "    错误原文: ${_errline}"
          err ""
          err "  改这里（参数文件优先于配置，改完重跑即生效）："
          err "    $ANSWER_FILE  里的 RESEARCH_USER / RESEARCH_PWD"
          if [ "${INIT_USER}" = "SYADBA" ]; then
            # 这不是猜测：本项目 tools/dm-probe/README.md 里记录过同一个笔误。
            err ""
            err "  ⚠️ 检测到账号名是 SYADBA —— 达梦的超级管理员是 **SYSDBA**（D 在前）。"
            err "     SYADBA 是常见笔误，报错恰好就是「用户名或密码错误」。"
          fi
          err ""
          err "  先确认账号口令本身对不对（在**数据库所在**的机器上执行）："
          if [ "$DB_DIALECT" = "dm" ]; then
            err "    ${DB_DISQL:-disql} ${INIT_USER:-<user>}/<口令>@127.0.0.1:${INIT_PORT:-5236}"
          else
            err "    mysql -h 127.0.0.1 -P ${INIT_PORT:-3306} -u ${INIT_USER:-<user>} -p -e 'SELECT 1'"
          fi
          err "  本机能连、这台连不上 → 账号来源 IP 限制或网络；本机也连不上 → 口令或账号名不对。"
          ;;
      esac
    fi
    exit 1
  fi
  ok "建表脚本执行完成（$logfile）"

  # 这里刻意不写死数字，而是逐项复核 KEY_TABLES：
  # 只数「表总数≥N」在脚本新增/删减表时会失真，也无法指认是哪一份没跑成。
  local missing_list=""
  local t
  for t in $(printf '%s' "$KEY_TABLES" | tr ',' ' '); do
    # 用探测函数单独查每一张：命中数就是存在的张数，缺的能直接列出名字
    probe_tables "$INIT_URL" "$INIT_USER" "$INIT_PWD" "$TARGET_DB" "$t"
    if [ "$EXIST_COUNT" = "0" ] 2>/dev/null; then
      missing_list="$missing_list $t"
    fi
  done
  if [ -n "$missing_list" ]; then
    err "建表后复核不通过：以下表不存在（详见 $logfile）"
    for t in $missing_list; do err "    缺表: $t"; done
    err "  缺表时应用启动会在「schema 校验」或首次 ETL 时才失败，届时更难定位。"
    err "  处理：查日志里这几张表对应的建表语句为何失败，修好后重跑本脚本（幂等）"
    exit 1
  fi
  ok "建表后复核通过（$KEY_TOTAL 张代表性表均存在，${#SQL_FILES[@]} 份脚本都已生效）"

  # ---------- 事实表主键口径预检（020 迁移是否已做）----------
  # 【为什么必须在这里查，而不是等应用启动时自检】
  # 020 是「存量库升级」脚本，按设计不自动执行。而它管的是 7 张事实表的主键：
  # 存量库建表时 CREATE TABLE 整条被跳过（幂等设计），主键仍是含 load_batch 的旧口径。
  # 应用启动时的 StartupVerifier 会硬拦（这是对的），但那时人已经在等「健康检查」，
  # 报错落在「服务起不来」的语境里，提示列的六条常见原因又全是配置项 ——
  # 运维照着一条条查，六项都是好的。B 院现场就是这么卡了 120 秒。
  #
  # 而这里刚连过库、刚做完全表复核，是唯一能把它说在点上的位置：
  # 「库结构不对、要跑 020、脚本在这个路径」。
  # 应用侧的自检继续保留 —— 直接 java -jar 绕过本脚本的人仍会被拦住（纵深防御）。
  check_fact_pk

  # 建库/复核都过了再覆盖口令：口令改成功才算这次部署收口；
  # CCR_ADMIN_PASS 为空时什么也不做，沿用 013 的默认摘要。
  apply_admin_pass
}

# 7 张事实表：与 005_p2_facts.sql 建表清单、020 迁移清单、
# FactPrimaryKeyGuard.FACT_TABLES 三处保持一致。
FACT_TABLES="fact_observation,fact_lab,fact_bloodgas,fact_score,fact_input,fact_output,fact_medication"

# 从 check_fact_pk 收集到的 $bad 里挑出**具体表名**，供报错时逐表给处置。
# 【为什么需要单独抽一层】$bad 有两种形态，只有一种带表名：
#   JDBC 通道（--pkcheck）：逐行 "fact_input = STAY_ID,...  ← 含 load_batch"
#   disql   通道            ：只有一句 "（disql 检出 3 张事实表主键仍含 load_batch）"
# 混着当表名用会把整句当表名塞进下面的循环，于是打印出「（disql 检出... → 第 节」。
# 认不出来就返回空串，让调用方退回「整体指引」—— 宁可少给一步细节，
# 也不能给一条照着做会出错的命令。
_fact_pk_bad_tables(){
  printf '%s\n' "$1" | awk '
    /^[[:space:]]*fact_[a-z_]+[[:space:]]*=/ {
      line = $0
      sub(/^[[:space:]]*/, "", line)
      sub(/[[:space:]]*=.*$/, "", line)
      print line
    }'
}

# 表名 → 020 脚本里对应的小节号（如 fact_input → 1.5）。
# 【为什么解析脚本而不是在 shell 里写死映射】写死一份 7 行的对照表，就等于
# 在 020 脚本之外多了一个真相来源；日后脚本增删表、重排小节，这里会静默错位，
# 而错位的后果是「让人去跑错的那一节的 ALTER」—— 迁移错表比不迁移更糟。
# 解析不到就返回空，调用方退回「第 1 节中该表对应的小节」这种不含数字的说法。
_fact_pk_section(){
  local t="$1" f="$SQL_DIR/020_fact_pk_drop_batch.sql"
  [ -n "$t" ] || return 0
  [ -f "$f" ] || return 0
  # 两种方言的写法不同，但都以一行 `ALTER TABLE <schema>.<表>` 开头：
  #   DM8  ：ALTER TABLE s.fact_input DROP CONSTRAINT pk_fact_input;
  #   MySQL：ALTER TABLE s.fact_input
  #              DROP PRIMARY KEY,
  #              ADD PRIMARY KEY (...);
  # 故只锚「该表的第一个 ALTER TABLE 行」，不锚后面的 DROP/ADD 关键字。
  # 表名后必须跟空白或行尾，否则 fact_input 会误匹配到 fact_input_xxx。
  awk -v tbl="$t" '
    /^-- 1\.[0-9]/ { sec = $2 }
    $0 ~ ("^ALTER TABLE [^ ]*\\." tbl "([[:space:]]|$)") { print sec; exit }
  ' "$f"
}

# 020 作业单在**当前这套布局**里的真实路径。
# 【为什么不能像原来那样写 $(dirname "$SQL_DIR")/…】
# 两种布局里 SQL_DIR 的上级目录含义不同：
#   源码仓库：SQL_DIR=<repo>/deploy/sql/dm  → 上级是 deploy/，作业单确实在 deploy/ 下 ✔
#   交付包  ：SQL_DIR=<pkg>/sql/dm          → 上级是 <pkg>/，而作业单在 <pkg>/docs/ 下 ✘
# 原来那一行只对源码仓库成立。NWSC-ICU-04 现场照着报错去找，得到「文件不存在」——
# 而这份单子恰好写着预检、窗口、回滚，缺了它这次迁移就只剩报错里那两句。
# 按存在性探测，两种布局都对；都不在就明说包不完整，而不是印一个假路径。
# （ROOT 在两种布局里已经各指其根：仓库根 / 包根，故下面两条足以覆盖，不需要再用 SQL_DIR 拼。）
_fact_pk_doc(){
  local c
  for c in "$ROOT/docs/020主键迁移作业单.md" \
           "$ROOT/deploy/020主键迁移作业单.md"; do
    if [ -f "$c" ]; then printf '%s' "$c"; return 0; fi
  done
  printf '%s' "交付包缺少 020主键迁移作业单.md（应在 docs/ 下），请向交付方索取"
}

# 查事实表主键有没有 load_batch。失败（未迁移）时给出可直接执行的处置指引。
# 三通道与 probe_tables 一致：db_init --pkcheck / 达梦 disql / MySQL 客户端。
check_fact_pk(){
  local bad="" out rc=0

  # a) JDBC 工具（装机器上没有 disql 时唯一可用的通道，B 院就是这种）
  if command -v java >/dev/null 2>&1; then
    resolve_dbinit_cp
    local cp
    cp="$(extract_drivers || true)"
    if [ -n "$DBINIT_CP" ] && [ -n "$cp" ]; then
      out="$(with_timeout "$DB_TIMEOUT" "${JAVA_CMD:-java}" \
          -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 \
          -cp "$cp:$DBINIT_CP" DbInit --pkcheck \
          "$INIT_URL" "$INIT_USER" "$INIT_PWD" "$TARGET_DB" "$FACT_TABLES" 2>&1)" || rc=$?
      # rc=0 通过；rc=1 有表未迁移；其它（超时/连不上）不在这里下结论，
      # 交给启动自检 —— 把「没查成」当成「有问题」会误拦能装的机器。
      case "$rc" in
        0) printf '%s\n' "$out" | grep -E '← 已迁移' >/dev/null 2>&1 || true; return 0 ;;
        1)
          bad="$(printf '%s\n' "$out" | grep -E '← 含 load_batch' | sed 's/^  //')"
          ;;
        *) return 0 ;;
      esac
    fi
  fi

  # b) 达梦 disql（与 probe_tables 同一套取数判据：只认末行纯数字，
  #    拿不到数字就放行 —— 把「没查成」当成「有问题」会误拦本来能装的机器，
  #    真正的兜底在应用启动自检那里）
  if [ -z "$bad" ] && [ "$DB_DIALECT" = "dm" ] && [ -n "$DB_DISQL" ]; then
    local q dmout
    q="SELECT COUNT(*) FROM ALL_CONS_COLUMNS c"
    q="$q JOIN ALL_CONSTRAINTS k ON k.OWNER=c.OWNER AND k.CONSTRAINT_NAME=c.CONSTRAINT_NAME"
    q="$q WHERE UPPER(c.OWNER)=UPPER('$TARGET_DB') AND k.CONSTRAINT_TYPE='P'"
    q="$q AND UPPER(c.COLUMN_NAME)='LOAD_BATCH'"
    q="$q AND UPPER(c.TABLE_NAME) IN ('FACT_OBSERVATION','FACT_LAB','FACT_BLOODGAS','FACT_SCORE','FACT_INPUT','FACT_OUTPUT','FACT_MEDICATION')"
    dmout="$(with_timeout "$DB_TIMEOUT" "$DB_DISQL" "$INIT_USER/$INIT_PWD@$DM_HOST_PORT" \
        -e "$q" 2>/dev/null < /dev/null | tr -d '\r' | tail -1 || true)"
    case "$dmout" in
      ''|*[!0-9]*) : ;;   # 没取到数字：不下结论
      *) [ "$dmout" -gt 0 ] 2>/dev/null && bad="（disql 检出 $dmout 张事实表主键仍含 load_batch）" ;;
    esac
  fi

  [ -n "$bad" ] || return 0

  # ---------- 报错：一步到位说清「是什么、为什么、怎么修」----------
  err "事实表主键口径不对：020 存量库迁移未执行（应用启动时会拒绝启动）"
  err ""
  err "  以下事实表的主键末列仍带 load_batch："
  printf '%s\n' "$bad" | while IFS= read -r _l; do [ -n "$_l" ] && err "    $_l"; done
  err ""
  err "  为什么必须改：装载器用 REPLACE INTO 按主键判重。主键带批号时，"
  err "  同一条业务记录在不同批次里算两行 —— 不报错，只是统计时同一行被算两遍。"
  err "  A 院实测 fact_score 曾静默积累 98% 重复，是人工比对数才发现的。"
  err ""
  err "  为什么要人来做、没自动跑：020 要重建整张表，必须先停 ETL、"
  err "  在维护窗口内执行、并先确认业务键无重复。这三点都不能由安装脚本替你决定。"
  err ""
  err "  处理（两步，脚本随包提供）："
  err "    ① 预检（只读）：$SQL_DIR/020_fact_pk_drop_batch.sql 第 0 节"
  err "       逐表确认 total_rows = biz_keys，相等才继续。"

  # 把「第 1 节的 7 条 ALTER」收窄到**确实需要迁移的那几张**。
  # 【为什么必须收窄，不能笼统说「跑第 1 节」】
  # 第 1 节是 7 张表的完整迁移清单，为「一个都没迁」的老库准备的。而现场几乎都是
  # 只差一两张（B 院和本次 NWSC-ICU-04 都只有 3 张）：照「7 条全跑」执行，
  # 另外 4 张会被无谓重建（合计约 1.25 GB、2.4 GB 里的过半），白占维护窗口，
  # 而且每多跑一张就多一次「DROP 与 ADD 之间表无主键」的窗口 —— 那是这段迁移
  # 唯一的真实风险。多跑不给任何好处：已迁移的表重跑只是白重建一遍。
  local bad_tables="" t sec
  bad_tables="$(_fact_pk_bad_tables "$bad")"

  if [ -n "$bad_tables" ]; then
    err "       只需确认上面点名的表；其余表已迁移，不必再查。"
    err "    ② 停服务后，逐表执行**对应小节**（DM 需逐条执行，不能一把跑）："
    err "       systemctl stop ccr-research"
    for t in $bad_tables; do
      sec="$(_fact_pk_section "$t")"
      if [ -n "$sec" ]; then
        err "         $t  →  第 $sec 节（DROP 一条 + ADD 一条）"
      else
        err "         $t  →  第 1 节中该表对应的小节"
      fi
    done
    err "       ⚠️ 不要整节 7 条全跑：已迁移的表重跑只是白重建一遍，"
    err "          白占维护窗口，还多出几次「表无主键」的窗口。"
  else
    # disql 通道只报数量、不带表名（见上），此时无法收窄，退回整体指引。
    err "    ② 停服务后执行第 1 节："
    err "       systemctl stop ccr-research"
    err "       先跑第 0 节查出是哪几张表，再只执行这几张对应的小节；"
    err "       不要整节 7 条全跑（已迁移的表重跑只是白重建一遍）。"
  fi

  # 【为什么必须点名警告 pkill，且放在分支之外】
  # 两条分支都在教人 systemctl stop，但作业单里另有「pkill -f zing-ccr-platform」
  # 这条（原为 java -jar 直连场景写的），现场很容易顺手用——尤其它「看起来也停了」。
  # unit 里 Restart=always + RestartSec=10：pkill 只杀进程，10 秒后 systemd 自己
  # 拉起来。DM 的 DROP 与 ADD 是两条语句，那 10 秒刚好落在「表已无主键、新主键
  # 还没建」的窗口里，写入即产生重复行，随后 ADD CONSTRAINT 必然失败。
  #
  # 这一步错在「停了但没停住」，从回显上完全看不出来：pkill 返回 0，进程当时
  # 确实没了，运维会认为停服务成功。所以不能只在有 systemd 单元时提示——
  # 「为什么不能用 pkill」这件事与当前有没有单元无关，与 DM 的迁移形态有关。
  if [ "$DB_DIALECT" = "dm" ]; then
    err ""
    err "    ⚠️ 停服务必须用 systemctl，绝不能用 pkill -f zing-ccr-platform："
    err "       systemd 单元是 Restart=always + RestartSec=10，pkill 后 10 秒自动拉起；"
    err "       而达梦的 DROP CONSTRAINT 与 ADD CONSTRAINT 是两条语句，中间有「表无主键」"
    err "       的窗口——被拉起的实例一写入，重复行就进去了，随后建主键必然失败。"
    err "       停完必须确认：systemctl is-active ccr-research  →  inactive"
  fi

  err "    完成后重跑本脚本即可（建表幂等，已迁移的表不会重做）。"
  err "    详细步骤与回滚方案：$(_fact_pk_doc)"
  exit 1
}


if [ "$SKIP_DB" = "yes" ]; then
  warn "跳过数据库初始化（--skip-db）"
else
  init_db
fi

# ---------- 4. 启动服务 ----------
if [ "$DO_START" = "no" ]; then
  step "已按要求不启动服务（--no-start）"
  info "库与配置已备好。后续启动二选一："
  # ⚠️ 原来这里写的是 `IMAGE_TAG=v1.0.0 bash deploy/run.sh`，两处都不对：
  #   ① run.sh 的变量名是 IMAGE，不是 IMAGE_TAG —— 照抄会因 IMAGE 未设置而
  #      ${IMAGE:?} 直接退出（set -eu 下报 must specify）。
  #   ② run.sh 读的是 /opt/ccr/{config,data,logs} 与 /opt/ccr/ccr.env，
  #      而本脚本把配置生成在 $ROOT/{config,conf}。不加 CONFIG_DIR/ENV_FILE
  #      就会去 /opt 找，报「缺少 /opt/ccr/config/application.yml」。
  #   这里给出与「本脚本实际生成的目录」对齐的完整命令，避免现场照抄后连错两次。
  if [ "$MODE" = "docker" ]; then
    info "  Docker（注意 IMAGE 与三个目录变量都是必需的）："
    info "    IMAGE=zing-ccr-platform:v<版本> \\"
    info "      CONFIG_DIR=$CONFIG_DIR DATA_DIR=$ROOT/data \\"
    info "      LOG_DIR=$LOG_DIR ENV_FILE=$ENV_FILE \\"
    info "      sh $ROOT/deploy/run.sh"
  else
    info "  直连（本机无 Docker）：bash $0（去掉 --no-start）"
  fi
  printf "\n"
  rule
  kv "部署路径" "$ROOT"
  kv "配置文件" "$APPCFG"
  kv "密钥文件" "$ENV_FILE"
  kv "目标库"   "$TARGET_DB"
  rule
  exit 0
fi

step "启动服务（$MODE 模式）"

# 停止旧进程（重复部署）。PID 会被系统复用，必须确认命令行确实是我们的 jar，
# 否则 kill 的是别人的进程。
#
# ⚠️ 判据必须用「本次实际要启动的那个 jar 文件名」，不能写死 app.jar：
#    交付包里的 jar 叫 zing-ccr-platform-v1.0.1.jar（规范 §2.3），
#    写死 app.jar 时升级重跑一条都匹配不到 —— 旧进程活着占住 2003，
#    新进程秒退，26 秒后脚本报「健康检查失败」，看起来像库或自检出问题。
JAR_BASE="$(basename "${JAR:-app.jar}")"
# 把 jar 名转成可安全用于 grep -E / pkill -f 的正则（点号不该当通配符）
JAR_RE="$(printf '%s' "$JAR_BASE" | sed 's/\./\\./g; s/\*/\\*/g; s/+/\\+/g')"
stop_old(){
  local pidf="$ROOT/backend.pid"
  if [ -f "$pidf" ]; then
    local _pid
    _pid="$(cat "$pidf" 2>/dev/null || true)"
    if [ -n "$_pid" ] && kill -0 "$_pid" 2>/dev/null; then
      if tr '\0' ' ' < "/proc/$_pid/cmdline" 2>/dev/null | grep -Eq "java .*-jar .*$JAR_RE"; then
        info "停止旧服务进程 PID $_pid ..."
        kill "$_pid" 2>/dev/null || true
        sleep 3
      else
        warn "backend.pid 记录的 PID $_pid 不是本系统（PID 可能已被复用），跳过 kill"
      fi
    fi
    rm -f "$pidf"
  fi
  # 兜底清理残留进程。
  #
  # 【绝不能按 jar 名盲杀】同机常有多个 Java 项目，而 app.jar 是 Spring Boot
  # 的默认产物名（生成项目时 package 一敲就是这个），撞名极常见。
  # 历史上这里有一条 pkill -f "java .*-jar .*app\.jar"，实测会匹配到：
  #     java -Xmx512m -jar /opt/other-project/app.jar
  #     /opt/jdk8/bin/java -jar /srv/legacy/app.jar
  # 即把别人的 Java 8 项目一并杀掉 —— 装本系统导致院方系统宕机，
  # 这是比装不上严重得多的事故，且发作时很难联想到是安装脚本干的。
  #
  # 故判据改为「jar 路径必须落在本次部署目录 $ROOT 下」：
  #     java ... -jar $ROOT/app/<jar> ...
  # 只有本系统自己的实例会满足。别的项目即使也叫 app.jar，路径不同，不受影响。
  #
  # ROOT 里可能含正则元字符（现场路径常见括号、点号），故先转义再拼进正则。
  _root_re="$(printf '%s' "$ROOT" | sed 's/[.[\*^$()+?{}|]/\\&/g')"
  pkill -f "java .*-jar ${_root_re}/app/.*\.jar" 2>/dev/null && sleep 2 || true
  # 兼容「jar 就放在部署根下」的早期布局（同样限定在 $ROOT 内，不按文件名盲杀）
  pkill -f "java .*-jar ${_root_re}/[^/]*\.jar" 2>/dev/null && sleep 1 || true
}

wait_health(){
  # 起了进程 ≠ 服务可用。启动自检失败时 JVM 会立刻退出，脚本若不查就会照样报「安装成功」。
  # 现场表现是：页面打得开，但所有接口失败，用户看到的是「登不进去」。
  #
  # 【现场事故 NWSC/A院 debianzjzz，2026-11-04】
  #   该机没有 curl，脚本于是退化成「/dev/tcp 端口探测」，
  #   只要 2003 有一次连上就 return 0。但 JVM 启动自检失败后会立刻退出，
  #   端口在退出前短暂通过监听检测(wait_health 前三秒内)被 tcp 探测捕获，
  #   结果脚本打印「健康检查通过（返回 UP）」而 systemctl status 是 failed。
  #   —— 这是最坏的一类失败：把人骗过，让人以为装好了。
  #   故：无 curl 时**绝不能**把端口通当成健康。
  #   改为：端口探测只作为「还在启动中，继续等」的信号，
  #        判「成功」必须同时满足 (a) 拿到 UP 证据 或 (b) 无 curl 但服务确实在跑
  #        且启动后稳定存活一段时间。
  local i _usable="no"
  if command -v curl >/dev/null 2>&1; then _usable="curl";
  elif command -v wget >/dev/null 2>&1; then _usable="wget";
  fi

  # systemd 托管的服务：直接用 is-active 判定，不靠端口。
  _svc_active(){ systemctl is-active ccr-research >/dev/null 2>&1; }

  for i in $(seq 1 40); do
    sleep 3
    local _up="no" _evid=""
    if [ "$_usable" = "curl" ]; then
      if curl -fsS -m 3 "http://127.0.0.1:$APP_PORT/actuator/health" 2>/dev/null \
           | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"'; then
        _up="yes"; _evid="/actuator/health 返回 UP"
      fi
    elif [ "$_usable" = "wget" ]; then
      # 无 curl 时用 wget 取真实响应：能拿到 UP 才算，拿不到不算。
      if wget -q -T 3 -O - "http://127.0.0.1:$APP_PORT/actuator/health" 2>/dev/null \
           | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"'; then
        _up="yes"; _evid="/actuator/health 返回 UP（wget）"
      fi
    else
      # 连 curl/wget 都没有：不能只说「端口通了」。要求系统里确有本服务的
      # java 进程在跑，且 systemd（若有单元）报告 active，二者同时成立。
      # 端口只用于确认「它进入了监听阶段」，不作为健康证据。
      local _port_ok="no"
      (echo > /dev/tcp/127.0.0.1/$APP_PORT) >/dev/null 2>&1 && _port_ok="yes"
      local _proc_ok="no"
      if pgrep -f "java .*-jar ${ROOT}/app/" >/dev/null 2>&1 \
         || pgrep -f "java .*-jar ${ROOT}/[^/]*\.jar" >/dev/null 2>&1; then
        _proc_ok="yes"
      fi
      if [ "$_port_ok" = "yes" ] && [ "$_proc_ok" = "yes" ]; then
        if command -v systemctl >/dev/null 2>&1 && [ -f "/etc/systemd/system/ccr-research.service" ]; then
          # 由 systemd 托管时必须 active；failed 说明它在反复重启或已退出。
          if _svc_active; then
            _up="yes"
            _evid="端口 ${APP_PORT} 监听中 + 进程存活 + systemd active（无 curl/wget，为弱判定）"
          fi
        else
          _up="yes"
          _evid="端口 ${APP_PORT} 监听中 + 进程存活（无 curl/wget，为弱判定）"
        fi
      fi
    fi

    if [ "$_up" = "yes" ]; then
      HEALTH_EVID="$_evid"
      HEALTH_WEAK="no"
      [ "$_usable" = "curl" ] || [ "$_usable" = "wget" ] || HEALTH_WEAK="yes"
      return 0
    fi

    # 进程已退出就别再干等了：启动自检失败会立刻退出。
    if [ -f "$ROOT/backend.pid" ]; then
      local _p; _p="$(cat "$ROOT/backend.pid" 2>/dev/null || true)"
      if [ -n "$_p" ] && ! kill -0 "$_p" 2>/dev/null; then return 1; fi
    fi
    # systemd 托管且已 failed：立即判定失败，不用等满 120 秒。
    if command -v systemctl >/dev/null 2>&1 && [ -f "/etc/systemd/system/ccr-research.service" ]; then
      if ! _svc_active; then
        # 给 StartLimitBurst 留出首次启动的时间：前 2 轮（约 6 秒）容忍 activating
        if [ "$i" -gt 2 ]; then return 1; fi
      fi
    fi
  done
  return 1
}

if [ "$MODE" = "docker" ]; then
  # 容器部署：镜像 tag 不写死，由 VERSION.txt 或环境变量提供
  IMAGE_TAG="$(sed -n 's/^version\s*=\s*//p' "$ROOT/VERSION.txt" 2>/dev/null | head -1 || true)"
  IMAGE_TAG="${IMAGE_TAG:-${IMAGE_TAG_ENV:-}}"
  if [ -z "$IMAGE_TAG" ]; then
    err "未找到镜像版本：VERSION.txt 里没有 version 行，也未传 IMAGE_TAG"
    err "  从已导入的镜像 tag 取值重跑：IMAGE_TAG=v1.0.0 bash $0"
    exit 1
  fi
  IMAGE="zing-ccr-platform:v$IMAGE_TAG"
  if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
    # 本地没有镜像时，先看包内有没有 tar，有就自动导入 ——
    # 「包里有镜像却让人手工 docker load」是把一步机械操作推给现场，
    # 而现场最常见的做法是照抄提示、把路径写错，然后又多一轮往返。
    local_img_load(){
      local cand="" t
      [ -d "$ROOT/image" ] || return 1
      # 先按约定的确切文件名找，再退化为「image/ 下任意 tar」：
      # 版本号来自 VERSION.txt，一旦 tar 是别的版本（比如中途换过包），
      # 只认精确名会把明明存在的镜像判成缺失。
      for t in \
          "$ROOT/image/zing-ccr-platform-v${IMAGE_TAG}-image.tar" \
          "$ROOT"/image/*image*.tar \
          "$ROOT"/image/*.tar; do
        [ -f "$t" ] && { cand="$t"; break; }
      done
      [ -n "$cand" ] || return 1
      info "包内有镜像文件，正在导入（首次约需数分钟）：$(basename "$cand")"
      if docker load -i "$cand" >/dev/null 2>&1; then
        ok "镜像已导入：$cand"
        return 0
      fi
      warn "docker load 失败：$cand（文件可能不完整，校验：sha256sum -c sha256.txt）"
      return 1
    }
    if local_img_load && docker image inspect "$IMAGE" >/dev/null 2>&1; then
      :   # 导入后镜像已就位，继续往下启动
    else
      err "本地不存在镜像 $IMAGE"
      # 分清两种情形，提示完全不同 —— 混在一起会让人做无用功：
      #   ① 包里本来就没带镜像：这是交付包的结构缺口（规范 §2.3 要求 image/），
      #      现场无论怎么操作都补不出来，必须回构建机出包含镜像的包。
      #   ② 包里有 tar 但导入失败/版本不符：现场有办法处理。
      if [ ! -d "$ROOT/image" ] || [ -z "$(ls -1 "$ROOT/image"/*.tar 2>/dev/null)" ]; then
        err "  这个交付包里没有镜像文件（缺 image/*.tar）—— 不是操作问题，是包不完整。"
        err "    《打包与版本管理规范》§2.3 要求总包内含 image/zing-ccr-platform-v<版本>-image.tar，"
        err "    本包生成时没有执行 docker build / docker save，故无法在此补出镜像。"
        err ""
        # 只给真正能做到的事。不要把「换个参数就绕过」写成出路：
        # 部署方式由自动探测决定（有 docker 就走容器），本脚本没有强制 native 的开关。
        err "  这个包没有预置镜像。三条出路，按推荐顺序："
        err ""
        err "    a) 在本机直接构建（最快，jar 就在包里，不需要 src/ 或 pom.xml）："
        err "         bash $ROOT/build-image.sh"
        err "       它会先在本机已有镜像里**实测**哪个是 Java 21，找到就纯离线构建"
        err "       （--network=none，不会去联网，也就不必等 registry 超时）。"
        err "       一个都没有时，它会直接告诉你要 docker load 哪个基础镜像。"
        err ""
        err "    b) 找打包方要「含 image/*.tar 的完整包」。库已建好，"
        err "       换包后解压覆盖到同一目录再重跑即可，配置与密钥都会沿用，不会重建库。"
        err ""
        # 直连这条不能写死「本机是 Java 8」：现场若已补装 21，这条就变成误导，
        # 而人会照着「此路不通」直接放弃一条本来可用的路。
        if [ -n "${JAVA_VER:-}" ] && [ "${JAVA_VER:-0}" -ge 21 ] 2>/dev/null; then
          err "    c) 直连模式（本机 Java ${JAVA_VER}，满足 21，此路可行）："
          err "         PATH=\$(echo \$PATH | tr ':' '\\n' | grep -v docker | paste -sd:) bash $0 --direct"
        else
          err "    c) 直连模式（需宿主机 Java 21；本机 Java ${JAVA_VER:-未知}，此路不通）"
          err "       若之后补装了 JDK 21（未进默认 PATH 时用绝对路径调 java 亦可），"
          err "       用 --direct 强制走直连：bash $0 --direct"
        fi
        if [ ! -f "$ROOT/build-image.sh" ]; then
          # 老包没有这个脚本时不能让人去跑一个不存在的文件。
          err ""
          err "  ⚠️ 本包内没有 build-image.sh（打包时未生成），故 a) 不可用 —— 走 b)。"
        fi
      else
        err "  包内有 tar 但导入后仍找不到 $IMAGE"
        err "    tar 可能是别的版本。现有镜像："
        docker images --format '      {{.Repository}}:{{.Tag}}' 2>/dev/null | grep zing-ccr-platform || printf '      （无）\n'
        err "  按实际 tag 重跑：IMAGE_TAG=<上面对应的版本> bash $0"
      fi
      err "  查看已有镜像：docker images | grep zing-ccr-platform"
      exit 1
    fi
  fi

  # 架构校验必须在启动之前：docker load 不校验架构，
  # docker run 才报 exec format error —— 而那时库已建好，现场只会觉得「装完了却起不来」。
  check_image_arch "$IMAGE" || exit 1

  docker rm -f ccr >/dev/null 2>&1 || true
  chown -R 10001:10001 "$ROOT/data" "$LOG_DIR" 2>/dev/null || \
    warn "无法 chown 数据/日志目录（容器内以 uid 10001 运行，目录属主不对会导致启动失败）"

  # SELinux enforcing（麒麟 / RHEL 系）时，未打标签的宿主机目录挂进容器会被拒，
  # 而 entrypoint 的报错是「application.yml 未挂载」—— 判据 [ -f ] 看不出是标签问题。
  # 故按实际状态自动加 :z（私有标签，重装/换目录都安全）。
  SELINUX_Z="$(selinux_z)"
  # 配置目录是只读：:ro 必须在前面，:z 追加在后面，写成 :ro,z
  VOL_CONFIG="$CONFIG_DIR:/app/config:ro${SELINUX_Z}"

  if ! docker run -d \
      --name ccr \
      --restart unless-stopped \
      --memory 4g --memory-swap 4g \
      --cpus 2 \
      -p "${APP_PORT}:2003" \
      -e TZ=Asia/Shanghai \
      --env-file "$ENV_FILE" \
      -v "$VOL_CONFIG" \
      -v "$ROOT/data:/app/data${SELINUX_Z}" \
      -v "$LOG_DIR:/app/logs${SELINUX_Z}" \
      "$IMAGE" >/dev/null; then
    err "容器启动失败（最常见原因：$APP_PORT 端口被占用）"
    err "  查看占用：ss -tlnp | grep $APP_PORT"
    exit 1
  fi
  if [ -n "$SELINUX_Z" ]; then
    ok "容器 ccr 已启动（镜像 $IMAGE，端口 $APP_PORT；SELinux enforcing，卷已加 :z 标签）"
  else
    ok "容器 ccr 已启动（镜像 $IMAGE，端口 $APP_PORT）"
  fi

  if ! docker ps --format '{{.Names}}' 2>/dev/null | grep -qx 'ccr'; then
    err "容器 ccr 未处于运行状态，请查看：docker logs ccr"
    exit 1
  fi
  LOG_HINT="docker logs --tail 80 ccr"
else
  # 直连模式：java -jar
  # JVM 参数：Dockerfile 里那一串只对容器生效，直连模式原来一个都不传，
  # 堆上限跟着物理内存自动算 —— 16G 的机器上堆能到 4G，ETL 与院方库互挤。
  # 基线照方案 §16.1.5（容器 4g → 堆 2560m），宿主内存更小时按实测下调（见 heap_default）。
  JAVA_OPTS="${JAVA_OPTS:-$(heap_default)}"
  mkdir -p "$LOG_DIR"

  # ---- 优先用 systemd 托管（开机自启 + 挂掉自愈），装不上再退回 nohup ----
  # 原来只有 nohup + backend.pid：服务器重启后服务不在了，且没有任何东西会拉起它，
  # 而 ETL 只在夜间跑 —— 停机一天不会立刻被发现，要等到有人查数据。
  # ⚠️ 两种启动方式不能并存：nohup 起的进程 systemd 不认识，会与单元里的实例
  #    抢 2003（后启的那个报端口占用），看起来像「重启后又起不来了」。
  #    故这里先试 systemd，成功就只走 systemd；失败才用 nohup。
  UNIT_FILE="/etc/systemd/system/ccr-research.service"
  svc_unit(){
    local java_bin
    [ -d /etc/systemd/system ] || return 1
    [ "$(id -u 2>/dev/null)" = "0" ] || return 1
    # 优先用显式指定的 JAVA_CMD（多个 JDK 时 PATH 里的 java 未必是要用的那个）
    if [ -n "${JAVA_CMD:-}" ] && [ -x "${JAVA_CMD}" ]; then
      java_bin="$JAVA_CMD"
    else
      java_bin="$(command -v java 2>/dev/null || true)"
    fi
    [ -n "$java_bin" ] || return 1
    # 密钥与口令走 EnvironmentFile（ccr.env 已是 key=value 形态，权限 600），
    # 绝不把口令展开进单元文件 —— 单元文件是 644，等于把口令变成全局可读。
    # StartLimit* 必须写明：自检失败时进程会主动退出，Restart=always 会让它
    # 每 10 秒重启一次、永远不停 —— 日志暴涨，而真正的原因（配置错）被淹没。
    # 连续 5 次失败后停在 failed 状态等人工介入，这是期望行为。
    if ! {
      printf '[Unit]\n'
      printf 'Description=CCR 重症医学科研数据平台（直连 java -jar）\n'
      printf 'After=network-online.target\n'
      printf 'Wants=network-online.target\n'
      printf 'StartLimitIntervalSec=300\n'
      printf 'StartLimitBurst=5\n\n'
      printf '[Service]\n'
      printf 'Type=simple\n'
      printf 'User=root\n'
      printf 'WorkingDirectory=%s\n' "$ROOT"
      printf 'EnvironmentFile=-%s\n' "$ENV_FILE"
      printf 'Environment=TZ=Asia/Shanghai\n'
      printf 'ExecStart=%s %s -jar %s --spring.config.additional-location=file:%s\n' \
        "$java_bin" "$JAVA_OPTS" "$JAR" "$APPCFG"
      printf 'SuccessExitStatus=143\n'
      printf 'Restart=always\n'
      printf 'RestartSec=10\n'
      printf 'StandardOutput=append:%s/app-console.log\n' "$LOG_DIR"
      printf 'StandardError=append:%s/app-console.log\n\n' "$LOG_DIR"
      # ---- 资源限额（与容器模式的 --memory 4g --cpus 2 对齐）----
      # 直连模式原来没有任何 cgroup 限制：堆上限只是 JVM 参数，
      # 一旦 ETL 大结果集把堆撑满，压的是整台宿主机 —— 而同机可能还跑着
      # 院方的其他业务系统。容器模式有 --memory 兜底，直连没有，这个差异
      # 在「不影响别的项目」这件事上是真实存在的，必须补上。
      #
      # MemoryMax 用 3.5G 而不是 4G：容器那个 4g 里还要装 JRE 自身开销，
      # 直连模式下 JVM 是宿主机进程，留出余量避免与 Rss 统计口径打架。
      #
      # ⚠️ 同时写 MemoryMax 与 MemoryLimit，是为了覆盖 systemd 版本差异：
      #   MemoryMax   需要较新的 systemd（老版本不识别该键，会被忽略）
      #   MemoryLimit 老版本唯一的写法，但自 systemd 252 起官方已废弃
      # 两个都写，各自版本认自己那个。不被识别的那一个只会被忽略/告警，
      # 不会让 unit 加载失败 —— 服务照常启动。
      #
      # 【真机实测 NWSC-ICU-04，2026-11-04】systemctl status 显示：
      #     Tasks: 39 (limit: 512)
      #     Memory: 191.9M (max: 3.5G limit: 3.5G)
      # 即两个键都被识别并生效。此前这里写「只写 MemoryMax 会被静默忽略」
      # 属于推测，与实测不符，已改掉 —— 保留推测性措辞会误导后续维护者。
      # 该机 systemd 较新（status 能同时报出 max 与 limit）。
      printf 'MemoryMax=3584M\n'
      printf 'MemoryLimit=3584M\n'
      printf 'CPUQuota=200%%\n'
      printf 'TasksMax=512\n\n'
      printf '[Install]\n'
      printf 'WantedBy=multi-user.target\n'
    } > "$UNIT_FILE" 2>/dev/null; then
      return 1
    fi
    systemctl daemon-reload >/dev/null 2>&1 || true
    systemctl enable ccr-research >/dev/null 2>&1 || return 1
    return 0
  }

  if svc_unit; then
    # 先让 systemd 停掉自己那份（否则 stop_old 杀掉它后 Restart=always 又会拉起
    # 一次，紧接着 restart 再来一次 —— 多两次无谓重启，日志里看得出但很难解释）。
    systemctl stop ccr-research >/dev/null 2>&1 || true
    # 再清掉可能残留的 nohup 实例（旧版本装过时的进程，systemd 不认识）
    stop_old
    info "启动服务：systemctl restart ccr-research（java $JAVA_OPTS）..."
    if systemctl restart ccr-research >/dev/null 2>&1; then
      ok "服务已由 systemd 托管（单元 ccr-research.service，开机自启 + 挂掉自动重启）"
      info "  管理命令：systemctl status|restart|stop ccr-research"
      LOG_HINT="tail -n 80 $LOG_DIR/app-console.log（或 journalctl -u ccr-research）"
    else
      warn "systemctl restart 失败，退回 nohup 启动；日志：$LOG_DIR/app-console.log"
      systemctl disable ccr-research >/dev/null 2>&1 || true
      rm -f "$UNIT_FILE" 2>/dev/null || true
      systemctl daemon-reload >/dev/null 2>&1 || true
      SVC_FALLBACK="yes"
    fi
  else
    if [ "$(id -u 2>/dev/null)" = "0" ]; then
      warn "systemd 单元安装失败（无 systemd 或写入被拒），改用 nohup：重启服务器后需手工启动"
    else
      warn "非 root 运行，跳过 systemd 单元（重启服务器后需手工启动），改用 nohup"
    fi
    SVC_FALLBACK="yes"
  fi

  if [ "${SVC_FALLBACK:-no}" = "yes" ]; then
    stop_old
    # 密钥与口令走环境变量，不落配置文件（配置里是 ${CCR_DEID_KEY:} 占位）
    CCR_DEID_KEY="$CCR_DEID_KEY" \
    ICU_PWD="$ICU_PWD" \
    DOC_PWD="$DOC_PWD" \
    RESEARCH_PWD="$RESEARCH_PWD" \
    TZ="${TZ:-Asia/Shanghai}" \
    nohup "${JAVA_CMD:-java}" $JAVA_OPTS -jar "$JAR" \
      --spring.config.additional-location="file:$APPCFG" \
      > "$LOG_DIR/app-console.log" 2>&1 &
    echo $! > "$ROOT/backend.pid"
    ok "服务已启动 PID $(cat "$ROOT/backend.pid")（日志：$LOG_DIR/app-console.log）"
    LOG_HINT="tail -n 80 $LOG_DIR/app-console.log"
  fi
fi

# ---------- 5. 等健康检查 ----------
step "等待并验证（健康检查 / 启动自检）"

SERVICE_OK="no"
info "等待健康检查通过（最多 120 秒）..."
if wait_health; then
  SERVICE_OK="yes"
  # 把判定依据打出来。之前这里写死一句「返回 UP」，在没 curl 的机器上
  # 其实只是端口通，却照样这么说 —— 现场于是相信了「已通过」，
  # 而 systemctl status 是 failed。证据不足时必须自己承认证据不足。
  if [ "${HEALTH_WEAK:-no}" = "yes" ]; then
    warn "健康检查通过，但为弱判定：${HEALTH_EVID:-端口可达}"
    warn "  本机没有 curl/wget，无法读到 /actuator/health 的真实 status。"
    warn "  建议装 curl 后复验：apt-get install -y curl && curl -s localhost:$APP_PORT/actuator/health"
  else
    ok "健康检查通过（${HEALTH_EVID:-/actuator/health 返回 UP}）"
  fi
else
  err "服务未能在 120 秒内通过健康检查。启动自检失败时进程会直接退出（那是对的）。"
  err "  常见原因分两类，**先看是哪一类，否则会照着错的清单查一遍**："
  err ""
  err "  ① 【库结构问题】—— 存量库没做 020 主键迁移（B 院 v1.4.1 现场就是这一条）"
  err "     报错形如「启动自检失败」+「事实表 fact_xxx 的主键仍包含 load_batch」。"
  err "     这类问题第 3 步的 check_fact_pk 已经会提前拦下并给出处置步骤；"
  err "     若本次是跳过第 3 步（--skip-db）或改了库结构后才起的服务，按那条提示处理。"
  err ""
  err "  ② 【配置问题】—— 库连不通 / 方言判定失败 / mode 与实例指纹不符 / schema 不存在 /"
  err "                  LIS 编码未配 3 项 / 脱敏密钥长度不足 32 字节。"
  err ""
  err "  ⚠️ 配置问题还要再分两种形态，它们出现在日志的不同位置："
  err "    (a) 【配置项为空】→ 报在 Spring 装配阶段，形如"
  err "        「Factory method threw exception ... 源库与目标库名不能为空」+ 一长串堆栈。"
  err "        这类校验在 Bean 构造期，**早于** StartupVerifier，所以看不到自检横幅。"
  err "        处理：编辑配置文件把 url / schema 填全，而不是查自检横幅。"
  err "    (b) 【配置填了但不合法】→ 才会出现「启动自检失败，拒绝启动」横幅并逐条列出。"
  err ""
  err "  日志摘录："
  if [ "$MODE" = "docker" ]; then
    docker logs --tail 80 ccr 2>&1 | grep -E '启动自检失败|拒绝启动|不能为空|Caused by|^  [0-9]\)' | tail -20 | while read -r _l; do err "    $_l"; done || true
  else
    grep -E '启动自检失败|拒绝启动|不能为空|Caused by|^  [0-9]\)' "$LOG_DIR/app-console.log" 2>/dev/null | tail -20 | while read -r _l; do err "    $_l"; done || true
  fi
  err "  完整日志：$LOG_HINT"
  exit 1
fi

# ---------- 汇总 ----------
# 汇总里的限流说明必须与单元文件里真实写的键一致。
# 原来直连这行写「无限流」，但上面单元已经写了 MemoryMax/CPUQuota——
# 一句过时的「无限流」会让人以为内存没有任何约束，反而放宽了警惕。
MODE_TEXT="容器（Docker，--memory 4g --cpus 2）"
[ "$MODE" = "docker" ] || MODE_TEXT="直连（java -jar，cgroup 限内存 3.5G / CPU 2 核）"

printf "\n"
rule
printf "  ${C_BOLD}部署完成${C_RESET}\n"
rule
kv "部署模式" "$MODE_TEXT"
kv "访问地址" "http://<部署机IP>:$APP_PORT/login.html"
kv "配置文件" "$APPCFG"
kv "密钥文件" "$ENV_FILE"
kv "目标库"   "$TARGET_DB"
kv "日志查看" "$LOG_HINT"
printf "\n"
if [ "$ADMIN_PASS_APPLIED" = "yes" ]; then
  info "登录账号（已写入 job_sys_user 表）：admin / 口令由 CCR_ADMIN_PASS 指定（本次已写入库）"
elif [ -n "${CCR_ADMIN_PASS:-}" ]; then
  # --skip-db 会跳过 apply_admin_pass：此时 env 有值但库里没改，绝不能报"已覆盖"。
  warn "已设置 CCR_ADMIN_PASS，但本次跳过了数据库初始化（--skip-db），口令尚未在库中生效"
  warn "  按 SHA-256 摘要 UPDATE job_sys_user.pwd_hash，或去掉 --skip-db 重跑本脚本"
else
  info "登录账号（已写入 job_sys_user 表）：admin / zing@123（默认值）"
  warn "当前使用默认口令 zing@123：上线前必须设置 CCR_ADMIN_PASS 并重跑部署，或手工改库内摘要"
fi
printf "\n"
warn "首次登录后请先到「设置」页核对：方言判定、schema、实例指纹、ETL 窗口"
warn "ETL 只在夜间 01:00–06:00 运行；白天联调请用「样本模式」（见 DBA作业单）"
# 【051 必须在这里提一次，否则没人会想起它】
# 它登记在 OPTIONAL_SQL_FILES 里（大表建索引要在低峰期做，不能自动执行），
# 而本脚本此前**没有任何一处**提示「还有可选脚本没跑」——一份必须做的
# 脚本就这样变成了一份默默躺在 sql/ 目录里没人执行的文件。
# 具体后果：方向 C 改区间取数后，12 张 STG 表每次装载会有 3 次全表扫
# （统计 / 清理本批 / 读本批），观测表 1,753 万行上会顶穿 socketTimeout=15000，
# 现场看到的是「ETL 通道装不进数据」，不是「慢」。
if [ "$SKIP_DB" != "yes" ] && [ -f "$SQL_DIR/051_etl_batch_index.sql" ]; then
  warn "还有一份【本次务必执行】的可选脚本没跑：sql/<方言>/051_etl_batch_index.sql"
  warn "  它给 12 张 STG 表补 (load_batch, id) 索引。不建索引功能仍正确，"
  warn "  但每次 ETL 装载都会退化为全表扫，观测表上表现为 JDBC 超时。"
  warn "  做法：低峰期由 DBA 逐条执行（含 CREATE INDEX，耗时与表大小成正比），"
  warn "  详见 docs/1.10.0-升级作业单-方向C.md"
fi
rule
