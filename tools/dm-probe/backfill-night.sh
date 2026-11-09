#!/usr/bin/env bash
# 夜间补数：fact_observation 全量 + SOFA 重算。
#
# 为什么必须夜间跑：STG 单批 1,828 万行，实测全量约 6 小时，
# 院方实例 buffer pool 仅 128MB，白天跑会占满 IO 影响临床业务。
# 装载器注释里已把这条写成硬约束，Backfill 也默认拒绝（要 --allow-long）。
#
# 用法（在 tools/dm-probe 下）：
#   bash backfill-night.sh 20261107
#
# 前置检查（脚本会先做）：
#   1. 该批 STG 行数 > 0；
#   2. 当前时间在 22:00–06:00 之间，否则需显式 FORCE=1。
#
# 失败可续跑：FactObservationLoader 写检查点，重跑同批会从上次位置继续。
set -euo pipefail

BATCH="${1:-}"
if [ -z "$BATCH" ]; then
  echo "用法: bash backfill-night.sh <batch>   例: 20261107" >&2
  exit 2
fi

HOUR=$(date +%H)
if [ "${FORCE:-0}" != "1" ] && [ "$HOUR" -lt 22 ] && [ "$HOUR" -ge 6 ]; then
  echo "拒绝在白天执行：当前 ${HOUR} 点。全量装载会占满院方实例 IO。" >&2
  echo "若已协调窗口，用 FORCE=1 强制。" >&2
  exit 3
fi

CP=".;../../target/classes;$(cat runtime-cp.txt)"
START_TS=$(date '+%Y-%m-%d %H:%M:%S')

echo "开始: $START_TS  批次: $BATCH  主机: $(hostname 2>/dev/null || echo unknown)"

echo "== 1/3 检查 STG 批次 =="
# SqlProbe 的第一个参数是输出文件名；传 /dev/stdout 在 Git Bash 下会被 Windows
# 侧的 JVM 当成普通路径，故用临时文件再 cat。
java -Dallow.prod=true -Dfile.encoding=UTF-8 -cp "$CP" SqlProbe stg-obs-check.txt \
  "SELECT load_batch, COUNT(*) n, MIN(item_time) mn, MAX(item_time) mx
     FROM zing_ccr_db_prod.stg_observe_module_item_record
    WHERE load_batch = '$BATCH' GROUP BY load_batch"
cat stg-obs-check.txt

# 无人值守的关键：批次查不到就立刻停，否则会白跑 6 小时装载 0 行。
# 输出为 "20261107 | 18282930 | 2024-10-24 ..."，首行带 BOM，故按数据行形态取第 2 列。
ROWS=$(grep -aE '^[[:space:]]*[0-9]{8}[[:space:]]*\|' stg-obs-check.txt \
       | head -1 | awk -F'|' '{gsub(/[^0-9]/, "", $2); print $2}')
rm -f stg-obs-check.txt

if [ -z "$ROWS" ] || [ "$ROWS" -eq 0 ]; then
  echo "中止：STG 中批次 $BATCH 查不到数据行（解析到的行数='${ROWS:-空}'）。" >&2
  echo "      继续装载只会空跑并写入空的检查点，故此处直接退出。" >&2
  exit 4
fi
echo "STG 批次 $BATCH 行数 = $ROWS，检查通过。"

echo
echo "== 2/3 全量装载 fact_observation（预计 6 小时） =="
java -Dallow.prod=true -Dfile.encoding=UTF-8 -cp "$CP" Backfill \
  --task fact_observation --batch "$BATCH" --allow-long

echo
echo "== 3/3 重算 derived_sofa（读全表事实，故必须在 fact_observation 之后） =="
# SOFA 层一次性读全表，batch 只是本次结果的归属标签；用执行当日日期比写死某一天更可追溯。
SOFA_BATCH="${SOFA_BATCH:-$(date +%Y%m%d)}"
echo "SOFA 结果批次标签: $SOFA_BATCH"
java -Dallow.prod=true -Dfile.encoding=UTF-8 -cp "$CP" Backfill \
  --task derived_sofa --batch "$SOFA_BATCH"

echo
echo "完成: $(date '+%Y-%m-%d %H:%M:%S')（开始于 $START_TS）"
echo "请核对 Table 1 的 SOFA 行："
echo "  curl -s -b <cookie> 'http://127.0.0.1:2003/api/stats/table1?groupBy=deceased' | grep -o '\"key\":\"sofa\"[^}]*'"
