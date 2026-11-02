#!/usr/bin/env bash
# 离线校验 install.sh 的两个 SQL 拼接细节（不需要数据库）：
#   1) SET NAMES utf8mb4 必须出现在最前面；
#   2) 文件之间必须有换行分隔 —— 否则「以注释结尾且无末尾换行」的脚本会把
#      下一个文件的首行吞进注释里，表现为「某条语句凭空消失」且不报错。
# 用法：bash tools/db-init/check-sqljoin.sh
set -e

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SQLDIR="$ROOT/deploy/sql/mysql"
OUT="$(mktemp)"
trap 'rm -f "$OUT"' EXIT

cat_sql_files() {
  local f
  printf 'SET NAMES utf8mb4;\n'
  for f in "$@"; do
    cat "$f"
    [ "$(tail -c 1 "$f" | od -An -tx1 | tr -d ' \n')" = "0a" ] || printf '\n'
  done
}

fail=0
echo "=== 拼接全部 12 份脚本 ==="
cat_sql_files "$SQLDIR"/*.sql > "$OUT"

first="$(head -1 "$OUT")"
if [ "$first" = "SET NAMES utf8mb4;" ]; then
  echo "  [完成] 首行为 SET NAMES utf8mb4"
else
  echo "  [失败] 首行为: $first"
  fail=1
fi

# ⚠️ 必须锚定行首，不能用 grep -c 'CREATE TABLE'：
# 本项目脚本的注释里大量提到 "CREATE TABLE"（例如说明「DM 需独立 CREATE INDEX 语句」），
# 不锚行首会把注释一起数进去 —— 校验本身就失真，反而给出假通过/假失败。
cdb="$(grep -c '^CREATE DATABASE' "$OUT" || true)"
ctb="$(grep -c '^CREATE TABLE' "$OUT" || true)"
cidx="$(grep -c '^CREATE INDEX' "$OUT" || true)"
echo "  CREATE DATABASE = $cdb（应 1）"
echo "  CREATE TABLE    = $ctb（应 32）"
echo "  CREATE INDEX    = $cidx（应 4）"
[ "$cdb" = "1" ] || fail=1
[ "$ctb" = "32" ] || fail=1
[ "$cidx" = "4" ] || fail=1

# 粘连检测：截断符号后面应紧跟换行，不得出现「xxx-- 下一文件首行」
if grep -qE -- '--[^ ]*CREATE TABLE' "$OUT"; then
  echo "  [失败] 检测到注释与下一个文件粘连"
  fail=1
else
  echo "  [完成] 未检测到文件间粘连"
fi

echo
if [ "$fail" = "0" ]; then
  echo "结果: 通过"
else
  echo "结果: 不通过"
  exit 1
fi
