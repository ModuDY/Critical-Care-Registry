-- ============================================================================
-- 018 清理跨批次重复的历史行（一次性数据修复，非结构变更）
-- ============================================================================
-- 与 mysql/018_factor_batch_dedup.sql 同一口径，仅方言不同。
-- 已在 2026-11-05 A 院 MariaDB 真库执行完毕，此处保留作为 DM 侧口径记录。
--
-- 【为什么会有重复】
-- 批号由调度器按日期生成（yyyyMMdd）；各装载器只 `DELETE ... WHERE load_batch = ?`
-- （只删本批）。换批号重跑时旧批次原地不动，事实表主键含 load_batch，
-- 于是新旧两批**静默共存**：不报错、不冲突，只是查询时同一行被算两遍。
--
-- 【实测规模（A 院真库）】
--   fact_score     总 1,130,878  业务键 570,827  → 重复 560,051
--   fact_bloodgas  总   317,143  业务键 307,669  → 重复   9,474
--   其余 5 张事实表只有单批次，无重复。
--
-- 【业务键（= 主键去掉 load_batch），必须与 005_p2_facts.sql 逐表核对】
--   fact_observation : (stay_id, item_id, item_time, source_type, src_record_id)
--   fact_lab         : (encounter_id, item_id, check_time, source_type, src_record_id)
--   fact_bloodgas    : (stay_id, item_id, item_time, source_type, src_record_id)
--   fact_score       : (stay_id, score_code, score_time, src_record_id)
--   fact_input       : (stay_id, item_id, item_time, src_record_id)
--   fact_output      : (stay_id, item_id, item_time, src_record_id)
--   fact_medication  : (stay_id, execute_time, src_record_id)
--
-- 注意：fact_input / fact_output / fact_medication **没有 source_type 列**。
-- 不能按「所有表都有 source_type」类推——真库会直接报
-- 1054 Unknown column（MySQL 侧踩过这个坑）。
-- ============================================================================


-- ============ 第 1 节：预演（只读）==========================================

SELECT 'fact_score' AS table_name, COUNT(*) AS total_rows,
       COUNT(DISTINCT stay_id || '|' || score_code || '|' ||
                     TO_CHAR(score_time, 'YYYY-MM-DD HH24:MI:SS') || '|' ||
                     src_record_id) AS biz_keys
  FROM fact_score
UNION ALL SELECT 'fact_bloodgas', COUNT(*),
       COUNT(DISTINCT stay_id || '|' || item_id || '|' ||
                     TO_CHAR(item_time, 'YYYY-MM-DD HH24:MI:SS') || '|' ||
                     src_record_id)
  FROM fact_bloodgas
UNION ALL SELECT 'fact_observation', COUNT(*),
       COUNT(DISTINCT stay_id || '|' || item_id || '|' ||
                     TO_CHAR(item_time, 'YYYY-MM-DD HH24:MI:SS') || '|' ||
                     src_record_id)
  FROM fact_observation
UNION ALL SELECT 'fact_lab', COUNT(*),
       COUNT(DISTINCT encounter_id || '|' || item_id || '|' ||
                     TO_CHAR(check_time, 'YYYY-MM-DD HH24:MI:SS') || '|' ||
                     src_record_id)
  FROM fact_lab
UNION ALL SELECT 'fact_input', COUNT(*),
       COUNT(DISTINCT stay_id || '|' || item_id || '|' ||
                     TO_CHAR(item_time, 'YYYY-MM-DD HH24:MI:SS') || '|' ||
                     src_record_id)
  FROM fact_input
UNION ALL SELECT 'fact_output', COUNT(*),
       COUNT(DISTINCT stay_id || '|' || item_id || '|' ||
                     TO_CHAR(item_time, 'YYYY-MM-DD HH24:MI:SS') || '|' ||
                     src_record_id)
  FROM fact_output
UNION ALL SELECT 'fact_medication', COUNT(*),
       COUNT(DISTINCT stay_id || '|' ||
                     TO_CHAR(execute_time, 'YYYY-MM-DD HH24:MI:SS') || '|' ||
                     src_record_id)
  FROM fact_medication;
-- 判据：total_rows = biz_keys 即无重复。


-- ============ 第 2 节：清理 ===============================================

-- 2.1 判出保留批次：**行数最多的那一批**，不是批号最大/最小的那批。
--
-- 【为什么不能按批号排序取】
-- 实测 fact_bloodgas 只有 full-20261101(307,669) 与 prod-20261101(9,474)。
-- 字典序上 'prod' > 'full'，按 MAX 会保留仅 9,474 行的 prod 批次，
-- 把 307,669 行全删掉——一次丢 97% 的数据。
DELETE FROM fact_bloodgas
 WHERE load_batch NOT IN (
         SELECT load_batch FROM (
             SELECT load_batch,
                    ROW_NUMBER() OVER (ORDER BY cnt DESC, load_batch DESC) AS rn
               FROM (SELECT load_batch, COUNT(*) AS cnt
                       FROM fact_bloodgas GROUP BY load_batch)
         ) WHERE rn = 1
     )
   -- 只删「保留批次里已存在」的行，不整批删：
   -- 实测 fact_score 有 287 个业务键仅在 full 批次、10,489 个仅在 prod 批次，
   -- 一律按批号删会抹掉这些真实增量。
   AND EXISTS (SELECT 1 FROM fact_bloodgas k
                WHERE k.load_batch IN (
                          SELECT load_batch FROM (
                              SELECT load_batch,
                                     ROW_NUMBER() OVER (ORDER BY cnt DESC, load_batch DESC) AS rn
                                FROM (SELECT load_batch, COUNT(*) AS cnt
                                        FROM fact_bloodgas GROUP BY load_batch)
                          ) WHERE rn = 1
                      )
                  AND k.stay_id       = fact_bloodgas.stay_id
                  AND k.item_id       = fact_bloodgas.item_id
                  AND k.item_time     = fact_bloodgas.item_time
                  AND k.src_record_id = fact_bloodgas.src_record_id)
   AND ROWNUM <= 5000;
-- ↑ 在客户端循环执行，直到影响行数为 0。

-- DM 不支持 DELETE ... LIMIT，分批用 ROWNUM 子查询：
--   DELETE FROM fact_bloodgas
--    WHERE id IN (SELECT id FROM fact_bloodgas
--                  WHERE load_batch NOT IN (...) AND ROWNUM <= 5000);
-- 注意 fact_bloodgas 无单列 id 主键时，改用业务键 + ROWNUM 的组合条件。

-- 2.2 fact_score 同理（业务键不含 source_type）。
-- 其余表按第 1 节判据确认存在重复后再处理。


-- ============ 第 3 节：复核 ================================================
-- 重跑第 1 节：total_rows 应等于 biz_keys。
--
-- 本次执行后的基线（2026-11-05）：
--   fact_score 570,827 / fact_bloodgas 307,669 / fact_observation 334,885
--   fact_lab 76,440 / fact_input 597,729 / fact_output 674,885
--   fact_medication 237,649
