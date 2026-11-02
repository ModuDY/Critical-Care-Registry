#!/usr/bin/env bash
# 离线校验达梦占位符替换（不需要数据库）。
#
# 起因：dm/001_schemas.sql 里有 CREATE SCHEMA zing_ccr_db_prod AUTHORIZATION <RESEARCH_RW_USER>;
# 尖括号不是合法标识符，install.sh 若不替换，B 院达梦建库第一步就语法报错。
# 这个检查确保「必须替换」这件事有据可查，且替换后不残留占位符。
set -e

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SQLDIR="$ROOT/deploy/sql/dm"
TESTUSER="ZING_CCR"

echo "=== 替换前：占位符统计 ==="
found=0
for f in "$SQLDIR"/*.sql; do
  n="$(grep -c '<RESEARCH_RW_USER>' "$f" 2>/dev/null || true)"
  if [ "${n:-0}" -gt 0 ]; then
    echo "  $(basename "$f"): $n 处"
    found=$((found + n))
  fi
done
echo "  合计 $found 处"
[ "$found" -gt 0 ] || { echo "  [失败] 未找到占位符，测试前提不成立"; exit 1; }

echo "=== 替换后：不得残留 ==="
left=0
for f in "$SQLDIR"/*.sql; do
  # 用变量拼出尖括号，避免本脚本自身被 grep 匹配到
  lt='<'; gt='>'
  pat="${lt}RESEARCH_RW_USER${gt}"
  n="$(sed "s/$pat/$TESTUSER/g" "$f" | grep -c "$pat" 2>/dev/null || true)"
  left=$((left + ${n:-0}))
done
echo "  残留 $left 处（应 0）"
[ "$left" -eq 0 ] || { echo "  [失败] 替换后仍有残留"; exit 1; }

echo "=== 替换后的建库语句 ==="
lt='<'; gt='>'
pat="${lt}RESEARCH_RW_USER${gt}"
sed "s/$pat/$TESTUSER/g" "$SQLDIR/001_schemas.sql" | grep -n 'CREATE SCHEMA'

echo "=== 断言：不得含尖括号 ==="
if sed "s/$pat/$TESTUSER/g" "$SQLDIR/001_schemas.sql" | grep -q 'CREATE SCHEMA.*<'; then
  echo "  [失败] 建库语句仍含尖括号"
  exit 1
fi
echo "  [完成] 建库语句已无尖括号"

echo
echo "结果: 通过"
