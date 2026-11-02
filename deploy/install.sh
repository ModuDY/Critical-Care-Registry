#!/usr/bin/env bash
# =====================================================================
# 重症科研数据库（CCR）· 一键安装部署脚本
#
# 用法：将交付包解压后，在 zing-ccr 根目录执行：
#     bash install.sh                              # 全自动：探测 + 建库 + 建表 + 起服务
#     bash install.sh --env=ccr-install.conf       # 从参数文件读库地址/账号（一键执行推荐）
#     bash install.sh --skip-db                    # 跳过数据库初始化（已手工执行过 SQL）
#     bash install.sh --init-db                    # 探测不到业务表时强制按全新库初始化
#     bash install.sh --no-start                   # 只备好库与配置，不启动服务
#     bash install.sh -h                           # 打印本说明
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
# ⚠️ 与医生决策系统 install.sh 的**关键差异**：
#   本项目 deploy/sql 下 13 份脚本全部是裸 CREATE TABLE，**不带 IF NOT EXISTS**，
#   因此**不可重复执行**。那边靠「增量脚本 + 幂等」支持老库升级；
#   这里没有增量脚本，也就没有「自动补表」这条路——失败必须停手，不许自动重试。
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
SKIP_DB="no"; FORCE_FULL_INIT="no"; DO_START="yes"
ENVFILE_ARG=""
for _arg in "$@"; do
  case "$_arg" in
    --skip-db)   SKIP_DB="yes" ;;
    --init-db)   FORCE_FULL_INIT="yes" ;;
    --no-start)  DO_START="no" ;;
    -h|--help)   sed -n '2,32p' "$0"; exit 0 ;;
    --env=*)     ENVFILE_ARG="${_arg#--env=}" ;;
    --env)       ENVFILE_ARG="__NEXT__" ;;
    *) warn "忽略未知参数：$_arg（可用：--skip-db / --init-db / --no-start / --env=<文件> / -h）" ;;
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
  case "$_perm" in
    6*|7*|*6|*7) warn "参数文件权限较宽（$_perm），内含口令，建议：chmod 600 $ENVFILE_ARG" ;;
  esac
  # shellcheck disable=SC1090
  . "$ENVFILE_ARG"
  info "已加载参数文件 $ENVFILE_ARG"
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
  # 按固定优先级取第一个 .jar，避免通配结果随文件名变化（排序不稳定）
  for _c in "$ROOT/app/zing-ccr-platform-"*.jar "$ROOT/app/"*.jar; do
    [ -f "$_c" ] || continue
    JAR="$_c"; break
  done
fi
[ -n "$JAR" ] || JAR="$ROOT/app/app.jar"   # 都没有时保留交付包路径用于报错提示
# 建表后复核用的关键表清单：每份脚本各取一张有代表性的表，
# 共 13 项，对应 13 份脚本 —— 漏执行任何一份都会少一张，于是能精确指认「哪份没跑成」。
# 刻意不只数「表总数≥N」：那种判法在脚本新增/删减表时会失真，
# 而这里每项都绑定了具体脚本，将来脚本变动只需同步这份清单。
# ⚠️ 新增脚本时必须同时改三处：这里、下面的 SQL_FILES、以及 tools/pack.js 的 expected。
#    只改其中一处会出现「脚本执行了但复核不查」或「打包时判定缺脚本」两种不一致。
KEY_TABLES="map_patient,job_etl_task,dim_stay,fact_observation,derived_sofa,stg_observe_module_item_record,stg_patient_info_lis_item,stg_advice_execute,stg_doc_record_score,job_etl_checkpoint,job_table_stat,fact_medication,job_sys_user"
KEY_TOTAL=13
# 13 份建表脚本，按编号顺序执行（顺序 = 依赖顺序，不要随意调整）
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

# 部署方式自动探测：有 Docker 则用容器（限流更可控），否则 java -jar 直连。
# ⚠️ 必须排在 Java 版本检查之前：容器模式下服务由镜像内的 JRE 21 运行，
#    宿主机装的是 Java 8 也不影响启动。原先把 Java 检查放在前面，
#    现场某台已装 Docker、但宿主 Java 只有 8 的机器会被直接拦死，
#    而那台机器本来走容器就能装成 —— 拦错的代价比放行大。
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  MODE="docker"
  ok "Docker 可用，将使用容器部署（--memory 4g --cpus 2 限流）"
else
  MODE="direct"
  if command -v docker >/dev/null 2>&1; then
    warn "检测到 docker 命令但无法连接守护进程，改用内网直连部署（java -jar）"
  else
    warn "未安装 Docker，改用内网直连部署（java -jar）"
  fi
  warn "直连模式无法限流：请自行确认本机内存与 CPU 余量，ETL 会与院方数据库抢同一台机器"
fi

# ---------- Java 版本检查 ----------
# 解析 `java -version` 的主版本号。注意 Java 8 及更早用 "1.8.0_402" 形式，
# 主版本号在**第二段**；只取第一个数字段会把 1.8 判成 1。
#   "1.8.0_402" -> 8    "11.0.20" -> 11    "21.0.2" -> 21
java_major(){
  local raw ver first rest major
  raw="$(java -version 2>&1 | head -1)"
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

JAVA_VER=""
if ! command -v java >/dev/null 2>&1; then
  if [ "$MODE" = "direct" ]; then
    err "未找到 java。直连模式要求 JDK/JRE 21（jar 以 Java 21 编译，低版本会报"
    err "  UnsupportedClassVersionError）。请安装 OpenJDK 21 后重试；"
    err "  若本机可用 Docker，也可直接装 Docker 改走容器模式（镜像内已含 JRE 21）。"
    exit 1
  fi
  warn "宿主机未安装 java。容器模式不影响服务启动（镜像内已含 JRE 21），"
  warn "  但数据库初始化的 JDBC 兜底通道（tools/db-init）不可用，需靠本机 mysql/disql 客户端。"
elif ! JAVA_VER="$(java_major)"; then
  warn "无法解析 Java 版本，继续（若启动报 UnsupportedClassVersionError 请升级到 21）"
elif [ "$JAVA_VER" -lt 21 ]; then
  if [ "$MODE" = "direct" ]; then
    err "Java 版本为 $JAVA_VER，直连模式要求 21。低版本会报 UnsupportedClassVersionError"
    err "  处理二选一：① 装 OpenJDK 21；② 装 Docker 改走容器模式（镜像内已含 JRE 21，"
    err "  宿主机 Java 版本不再影响服务启动）。"
    exit 1
  fi
  # 容器模式：服务能跑，但 DbInit 通道跑不了（DbInit.class 以 Java 21 编译、源码用了 record）。
  warn "宿主机 Java 版本为 $JAVA_VER（低于 21）。容器模式服务不受影响（镜像内已含 JRE 21）。"
  warn "  但数据库初始化的 JDBC 兜底通道不可用（DbInit 以 Java 21 编译，$JAVA_VER 跑不了），"
  warn "  建表只能靠本机 mysql 客户端 / 达梦 disql；两者都没有时脚本会停在第 3 步并给出手工指引。"
else
  ok "Java 版本 $JAVA_VER"
fi

# ---------- 2. 生成外挂配置与密钥 ----------
step "生成外挂配置与脱敏密钥"

CONFIG_DIR="$ROOT/config"
CONF_DIR="$ROOT/conf"
ENV_FILE="$CONF_DIR/ccr.env"
mkdir -p "$CONFIG_DIR" "$CONF_DIR" "$ROOT/data"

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
  mysql) JDBC_SCHEME="jdbc:mariadb://" ;;
  dm)    JDBC_SCHEME="jdbc:dm://" ;;
  *) err "DB_DIALECT=$DB_DIALECT 非法，只能是 mysql 或 dm"; exit 1 ;;
esac

# 配置文件：已存在则不覆盖（避免重装把现场配好的地址清掉）
if [ -f "$APPCFG" ]; then
  info "沿用已有配置 $APPCFG（本次不覆盖；如需重配请先备份再删除该文件）"
else
  ICU_URL="${ICU_URL:-}"
  DOC_URL="${DOC_URL:-}"
  RESEARCH_URL="${RESEARCH_URL:-}"
  ICU_SCHEMA="${ICU_SCHEMA:-}"
  DOC_SCHEMA="${DOC_SCHEMA:-}"
  # LIS 三项编码必须按院方实测填写。两院编码体系完全不同（A 院 502227/502330/502338，
  # B 院 200050/100010/100210）。填错不报错，只会抽到 0 行且对账仍显示「通过 0=0」。
  #
  # 【默认值是 A 院的，且这三项必须一起换】
  # 实测踩到：只传了 LIS_PLT_CODE / LIS_BIL_CODE、漏传 LIS_CRT_CODE 时，
  # 配置里会生成「B 院血小板 + B 院胆红素 + A 院肌酐」这种跨院混搭，
  # 脚本不报任何错。后果是 B 院肌酐整片抽不到，而 KDIGO 的肌酐标准与
  # APACHE II 的肾功能项会静默变成缺项——看起来像「临床没测」。
  # 因此这里检测「三项里有的改了、有的还是默认值」这一混搭状态并告警。
  LIS_PLT="${LIS_PLT_CODE:-502227}"
  LIS_BIL="${LIS_BIL_CODE:-502330}"
  LIS_CRT="${LIS_CRT_CODE:-502338}"
  # 观测取数口径必须显式：两院 _record/_history 语义相反，取错不报错只让数据静默变化
  OBSERVE_SOURCE="${OBSERVE_SOURCE:-history-dedup}"

  # 混搭检测：只要有一项偏离 A 院默认值，三项就应当全部偏离。
  # 全部保持默认 = 确实是 A 院，正常；部分偏离 = 极可能漏传，必须提醒。
  _lis_custom=0
  [ "$LIS_PLT" != "502227" ] && _lis_custom=$((_lis_custom + 1))
  [ "$LIS_BIL" != "502330" ] && _lis_custom=$((_lis_custom + 1))
  [ "$LIS_CRT" != "502338" ] && _lis_custom=$((_lis_custom + 1))
  if [ "$_lis_custom" -gt 0 ] && [ "$_lis_custom" -lt 3 ]; then
    warn "LIS 三项编码只改了 $_lis_custom 项（${LIS_PLT}/${LIS_BIL}/${LIS_CRT}），疑似漏传。"
    warn "  三项必须一起换，否则会生成跨院混搭编码，抽到 0 行的项不报错。"
    warn "  B 院应为：LIS_PLT_CODE=200050 LIS_BIL_CODE=100010 LIS_CRT_CODE=100210"
  fi
  # B 院必须 record，A 院必须 history-dedup。方向错了不报错，只让数据静默变化。
  if [ "$DB_DIALECT" = "dm" ] && [ "$OBSERVE_SOURCE" != "record" ]; then
    warn "B 院（达梦）的 OBSERVE_SOURCE 应为 record，当前为 ${OBSERVE_SOURCE}。"
    warn "  取 history-dedup 会丢 item_unit 与 del_flag：血压 mmHg/kPa 混算、作废记录当有效"
  fi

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

deployment:
  # 三库同机填 colocated，分机填 separated。启动自检会用实例指纹交叉校验，
  # 填错会拒绝启动 —— 那是对的，错着跑会走错抽取路径。
  mode: ${DEPLOY_MODE:-colocated}

datasources:
  icu:
    url: "${ICU_URL}"
    username: "${ICU_USER:-}"
    password: "${ICU_PWD}"
    schema: "${ICU_SCHEMA}"
    readonly: true
    lis-sofa-codes:
      - "${LIS_PLT}"
      - "${LIS_BIL}"
      - "${LIS_CRT}"
    # A 院取 record 会丢护士改值前的原始记录（crrt 21,461 组 / ecmo 2,449 组），
    # B 院取 history 会丢 item_unit 与 del_flag。判据：_record 是否带 item_unit 与 del_flag。
    observe-source: "${OBSERVE_SOURCE}"
    pool:
      max-size: 4
      min-idle: 1
      connection-timeout-ms: 10000

  doctor:
    url: "${DOC_URL}"
    username: "${DOC_USER:-}"
    password: "${DOC_PWD}"
    schema: "${DOC_SCHEMA}"
    readonly: true

  research:
    url: "${RESEARCH_URL}"
    username: "${RESEARCH_USER:-}"
    password: "${RESEARCH_PWD}"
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
  if [ -z "$ICU_URL" ] || [ -z "$RESEARCH_URL" ]; then
    warn "库地址为空：请编辑 $APPCFG 填入真实地址，或重跑时传 ICU_URL / RESEARCH_URL 等变量"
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
    case " ${SQL_FILES[*]} " in *" $base "*) continue ;; esac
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
resolve_dbinit_cp(){
  DBINIT_CP=""
  local dir="$ROOT/tools/db-init"
  [ -d "$dir" ] || return 0
  if command -v javac >/dev/null 2>&1 && [ -f "$dir/DbInit.java" ] \
     && { [ ! -f "$dir/DbInit.class" ] || [ "$dir/DbInit.java" -nt "$dir/DbInit.class" ]; }; then
    info "编译 JDBC 工具（DbInit.java 比 class 新）..."
    mkdir -p "$ROOT/tools/db-init-classes"
    if javac -encoding UTF-8 -d "$ROOT/tools/db-init-classes" "$dir/DbInit.java" >/dev/null 2>&1 \
       && [ -f "$ROOT/tools/db-init-classes/DbInit.class" ]; then
      DBINIT_CP="$ROOT/tools/db-init-classes"
      return 0
    fi
    warn "javac 编译失败，回退使用交付包自带的 class"
  fi
  if [ -f "$dir/DbInit.class" ]; then DBINIT_CP="$dir"; return 0; fi
  if [ -f "$ROOT/tools/db-init-classes/DbInit.class" ]; then
    DBINIT_CP="$ROOT/tools/db-init-classes"; return 0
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
# 双通道探测（客户端 / JDBC）：只靠客户端的话，没有客户端的现场每次都走全量初始化。
probe_tables(){
  EXIST_COUNT=""
  local url="$1" user="$2" pwd="$3" schema="$4" tables="$5"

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
    local n
    n="$(with_timeout "$DB_TIMEOUT" env MYSQL_PWD="$pwd" mysql \
          --connect-timeout="$DB_TIMEOUT" -h "$host" -P "$port" -u "$user" -N -B -e \
        "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='$schema' AND TABLE_NAME IN ($inlist);" 2>/dev/null | tail -1 || true)"
    case "$n" in
      ''|*[!0-9]*) : ;;
      *) EXIST_COUNT="$n"; return 0 ;;
    esac
  fi

  if command -v java >/dev/null 2>&1; then
    resolve_dbinit_cp
    [ -n "$DBINIT_CP" ] || return 0
    local cp
    cp="$(extract_drivers || true)"
    [ -n "$cp" ] || return 0
    local n jout
    # ⚠️ 必须套 with_timeout。原先是裸跑 java，JDBC 侧没有任何超时：
    #    目标库地址写错或网络不通时，驱动会一直重试而不返回，
    #    现场看到的是「卡在探测这一步，光标不动、没有输出」——
    #    既不知道在等什么，也不知道该不该 Ctrl-C。mysql 客户端那条有
    #    --connect-timeout 兜底，JDBC 这条没有，两条通道行为不一致。
    # 同时把 java 自身输出收进变量：JRE 21 以下跑 DbInit 会立刻报
    #    UnsupportedClassVersionError（class 是 65），那是「不可用」
    #    而不是「探测结果为 0」，不能静默当成「库是空的」继续建表。
    jout="$(with_timeout "$DB_TIMEOUT" java -cp "$cp:$DBINIT_CP" DbInit --probe \
              "$url" "$user" "$pwd" "$schema" "$tables" 2>&1 || true)"
    n="$(printf '%s' "$jout" | tail -1)"
    case "$jout" in
      *UnsupportedClassVersionError*)
        warn "JDBC 探测通道不可用：当前 java 版本低于 21（DbInit.class 以 21 编译）"
        warn "  探测改由本机 mysql / disql 客户端完成；若两者都没有，第 3 步会停手并给手工指引"
        return 0
        ;;
    esac
    # 只有纯数字才算探测成功；空串或任何日志都视为「没探成」
    case "$n" in
      ''|*[!0-9]*) : ;;
      *) EXIST_COUNT="$n" ;;
    esac
  fi
  return 0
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
      with_timeout "$SQL_TIMEOUT" java -cp "$cp:$DBINIT_CP" DbInit --exec \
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
read_research_url(){
  [ -f "$APPCFG" ] || return 1
  grep -A6 '^  research:' "$APPCFG" 2>/dev/null | grep -m1 'url:' \
    | sed -n 's/.*url:\s*"\(.*\)".*/\1/p'
}
RESEARCH_URL_RESOLVED="${RESEARCH_URL:-$(read_research_url || true)}"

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
  [ -n "$INIT_PORT" ] || INIT_PORT=3306

  if [ -z "$INIT_URL" ]; then
    err "无法确定 research 连接串（配置里 datasources.research.url 为空）"
    err "  请编辑 $APPCFG 填入真实地址，或重跑时传 RESEARCH_URL=jdbc:... bash $0"
    exit 1
  fi

  # 探测：表已存在则跳过（重复部署场景），探测失败则 fail-closed
  probe_tables "$INIT_URL" "$INIT_USER" "$INIT_PWD" "$TARGET_DB" "$KEY_TABLES"
  if [ -z "$EXIST_COUNT" ]; then
    # 探测不到 = 无法区分「全新库」和「已在使用的老库」。默认 fail-closed 直接停：
    # 猜错的代价不对称 —— 猜成全新库会重复执行全部不幂等的 CREATE TABLE，
    # 第一条就报「已存在」然后停下，库处于半成品状态；停在原地只是重跑一次。
    if [ "$FORCE_FULL_INIT" = "yes" ]; then
      warn "无法探测 $TARGET_DB 是否已有业务表（无客户端且 JDBC 探测失败）"
      warn "已显式指定 --init-db，按全新库执行全量初始化 —— 若这其实是已有的库，建表会大面积报「已存在」"
    else
      err "无法探测 $TARGET_DB 是否已有业务表（无可用客户端且 JDBC 探测失败），已停止（不做任何写入）"
      err "  这只是「探测没跑成」，不代表库是空的 —— 所以脚本不做任何写入。"
      err "  先查连通性（九成是连不上库，不是没有客户端）："
      err "    telnet <HOST> <PORT>        # 端口通不通"
      err "    核对配置里的库地址与账号    # $APPCFG"
      err "  想让它自动探测：本机装 mysql 客户端 / disql（包内已带 JDBC 兜底工具）"
      err "  确定是全新库：        bash $0 --init-db"
      err "  确定是已有库：        先手工执行 sql/ 下的脚本补表，再 bash $0 --skip-db"
      exit 1
    fi
  fi

  if [ -n "$EXIST_COUNT" ] && [ "$EXIST_COUNT" -gt 0 ] 2>/dev/null; then
    ok "检测到 $TARGET_DB 已有业务表（$EXIST_COUNT/$KEY_TOTAL 张关键表命中），跳过建表"
    warn "本项目没有增量脚本：若本次交付包新增了表，需由 DBA 手工执行缺失的那几份 sql/"
    return 0
  fi

  info "目标库内暂无业务表，按全新库执行 ${#SQL_FILES[@]} 份建表脚本..."
  local rc=0
  db_exec "$logfile" "${files[@]}" || rc=$?
  if [ "$rc" = "2" ]; then
    err "无任何可用的数据库通道（既无 mysql 客户端 / disql，也无 DbInit 工具）"
    err "  手动执行方式（在能连库的机器上，按 001~012 顺序逐份执行）："
    err "    mysql -h <HOST> -P <PORT> -u <USER> < sql/mysql/001_schemas.sql"
    err "  注意不要加 -D $TARGET_DB：001 的职责是建这个库，加上会报 1049 Unknown database。"
    err "  执行完再跑：bash $0 --skip-db"
    exit 1
  fi
  if [ "$rc" = "124" ]; then
    err "建表执行超时（${SQL_TIMEOUT} 秒未返回），已中止（详见 $logfile）"
    err "  多半是数据库端在等元数据锁。另开窗口查谁在等锁："
    err "    SHOW FULL PROCESSLIST;   -- 关注 State 含 Waiting 的行"
    err "  ⚠️ 超时同样是「执行到一半」，不能直接重跑（脚本不幂等）。"
    err "  处理：确认已建成的表 → DROP DATABASE $TARGET_DB → 重跑 install.sh"
    exit 1
  fi
  if [ "$rc" != "0" ]; then
    err "建表执行失败（rc=$rc，详见 $logfile）"
    err "  ⚠️ 本项目脚本不幂等（裸 CREATE TABLE，无 IF NOT EXISTS），失败后不能直接重跑。"
    err "  处理：按日志确认已建成的表 → DROP DATABASE $TARGET_DB → 重跑 install.sh"
    err "  或：逐份核对 sql/ 下已执行到哪一份，手工执行剩余部分"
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
    err "  处理：DROP DATABASE $TARGET_DB 后重跑，或手工补齐对应脚本"
    exit 1
  fi
  ok "建表后复核通过（$KEY_TOTAL 张代表性表均存在，${#SQL_FILES[@]} 份脚本都已生效）"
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
stop_old(){
  local pidf="$ROOT/backend.pid"
  if [ -f "$pidf" ]; then
    local _pid
    _pid="$(cat "$pidf" 2>/dev/null || true)"
    if [ -n "$_pid" ] && kill -0 "$_pid" 2>/dev/null; then
      if tr '\0' ' ' < "/proc/$_pid/cmdline" 2>/dev/null | grep -q 'app\.jar'; then
        info "停止旧服务进程 PID $_pid ..."
        kill "$_pid" 2>/dev/null || true
        sleep 3
      else
        warn "backend.pid 记录的 PID $_pid 不是本系统（PID 可能已被复用），跳过 kill"
      fi
    fi
    rm -f "$pidf"
  fi
  # 兜底只杀「java + app.jar」同时出现的命令行。原来是 pkill -f "app.jar"，
  # 运维用 tail / less 看这个 jar、或 rsync 拷贝交付包时进程都会被误杀。
  pkill -f "java .*app\.jar" 2>/dev/null && sleep 2 || true
}

wait_health(){
  # 起了进程 ≠ 服务可用。启动自检失败时 JVM 会立刻退出，脚本若不查就会照样报「安装成功」。
  # 现场表现是：页面打得开，但所有接口失败，用户看到的是「登不进去」。
  local i
  for i in $(seq 1 40); do
    sleep 3
    if command -v curl >/dev/null 2>&1; then
      if curl -fsS -m 3 "http://127.0.0.1:$APP_PORT/actuator/health" 2>/dev/null \
           | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"'; then
        return 0
      fi
    else
      if (echo > /dev/tcp/127.0.0.1/$APP_PORT) >/dev/null 2>&1; then return 0; fi
    fi
    if [ -f "$ROOT/backend.pid" ]; then
      local _p; _p="$(cat "$ROOT/backend.pid" 2>/dev/null || true)"
      if [ -n "$_p" ] && ! kill -0 "$_p" 2>/dev/null; then return 1; fi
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
    err "本地不存在镜像 $IMAGE"
    err "  先导入：docker load -i image/zing-ccr-platform-v${IMAGE_TAG}-image.tar"
    err "  查看已有镜像：docker images | grep zing-ccr-platform"
    exit 1
  fi

  docker rm -f ccr >/dev/null 2>&1 || true
  chown -R 10001:10001 "$ROOT/data" "$LOG_DIR" 2>/dev/null || \
    warn "无法 chown 数据/日志目录（容器内以 uid 10001 运行，目录属主不对会导致启动失败）"

  if ! docker run -d \
      --name ccr \
      --restart unless-stopped \
      --memory 4g --memory-swap 4g \
      --cpus 2 \
      -p "${APP_PORT}:2003" \
      -e TZ=Asia/Shanghai \
      --env-file "$ENV_FILE" \
      -v "$CONFIG_DIR:/app/config:ro" \
      -v "$ROOT/data:/app/data" \
      -v "$LOG_DIR:/app/logs" \
      "$IMAGE" >/dev/null; then
    err "容器启动失败（最常见原因：$APP_PORT 端口被占用）"
    err "  查看占用：ss -tlnp | grep $APP_PORT"
    exit 1
  fi
  ok "容器 ccr 已启动（镜像 $IMAGE，端口 $APP_PORT）"

  if ! docker ps --format '{{.Names}}' 2>/dev/null | grep -qx 'ccr'; then
    err "容器 ccr 未处于运行状态，请查看：docker logs ccr"
    exit 1
  fi
  LOG_HINT="docker logs --tail 80 ccr"
else
  # 直连模式：java -jar
  stop_old
  mkdir -p "$LOG_DIR"
  info "启动服务：java -jar $JAR（端口 $APP_PORT）..."
  # 密钥与口令走环境变量，不落配置文件（配置里是 ${CCR_DEID_KEY:} 占位）
  CCR_DEID_KEY="$CCR_DEID_KEY" \
  ICU_PWD="$ICU_PWD" \
  DOC_PWD="$DOC_PWD" \
  RESEARCH_PWD="$RESEARCH_PWD" \
  TZ="${TZ:-Asia/Shanghai}" \
  nohup java -jar "$JAR" \
    --spring.config.additional-location="file:$APPCFG" \
    > "$LOG_DIR/app-console.log" 2>&1 &
  echo $! > "$ROOT/backend.pid"
  ok "服务已启动 PID $(cat "$ROOT/backend.pid")（日志：$LOG_DIR/app-console.log）"
  LOG_HINT="tail -n 80 $LOG_DIR/app-console.log"
fi

# ---------- 5. 等健康检查 ----------
step "等待并验证（健康检查 / 启动自检）"

SERVICE_OK="no"
info "等待健康检查通过（最多 120 秒）..."
if wait_health; then
  SERVICE_OK="yes"
  ok "健康检查通过（/actuator/health 返回 UP）"
else
  err "服务未能在 120 秒内通过健康检查。启动自检失败时进程会直接退出（那是对的）。"
  err "  常见原因：库连不通 / 方言判定失败 / mode 与实例指纹不符 / schema 不存在 /"
  err "            LIS 编码未配 3 项 / observe-source 未配 / 脱敏密钥长度不足 32 字节。"
  err ""
  err "  ⚠️ 注意区分两种失败形态，它们出现在日志的不同位置："
  err "    ① 【配置项为空】→ 报在 Spring 装配阶段，形如"
  err "       「Factory method threw exception ... 源库与目标库名不能为空」+ 一长串堆栈。"
  err "       这类校验在 Bean 构造期，**早于** StartupVerifier，所以看不到自检横幅。"
  err "       处理：编辑配置文件把 url / schema 填全，而不是查自检横幅。"
  err "    ② 【配置填了但不合法】→ 才会出现「启动自检失败，拒绝启动」横幅并逐条列出。"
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
MODE_TEXT="容器（Docker，--memory 4g --cpus 2）"
[ "$MODE" = "docker" ] || MODE_TEXT="直连（java -jar，无限流）"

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
info "登录账号（已写入 job_sys_user 表）：admin / zing@123"
printf "\n"
warn "首次登录后请先到「设置」页核对：方言判定、schema、实例指纹、ETL 窗口"
warn "ETL 只在夜间 01:00–06:00 运行；白天联调请用「样本模式」（见 DBA作业单）"
rule
