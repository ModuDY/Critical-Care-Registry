-- ================================================================
-- 017 查询侧索引补丁（DM8 / 达梦）
--
-- 与 mysql/017_perf_index.sql 同构，仅注释风格一致。
--
-- 【本脚本默认不执行，需显式 opt-in】
-- 加索引不是「免费的优化」。每加一个索引：
--   ① 装载时每次 INSERT 都要多维护一棵 B+树；
--   ② 索引本身占磁盘与缓冲区；
--   ③ 大表上 CREATE INDEX 本身就是一次全表扫描 + 排序。
--
-- 【DM8 与 MySQL 的差异说明】
--   ① 语法相同：CREATE INDEX ... ON table (col1, col2, col3)
--   ② 但 DM8 的覆盖索引（index-only scan）支持不如 MySQL 明确，
--      是否真能「不回表」需用 EXPLAIN 实测确认。
--      若实测仍回表，收益会小于预期，此时应 DROP 掉。
--   ③ DM8 需定期 ANALYZE 更新统计信息，否则优化器可能
--      不选这条新索引（表现为「加了索引但查询没变快」）。
--      执行后建议：ANALYZE TABLE fact_observation COMPUTE STATISTICS;
-- ================================================================

-- ---------- 1. fact_observation 的变量覆盖率查询 ----------
-- 支撑：VariableService.stats(module)
--       SELECT item_id, COUNT(DISTINCT stay_id) FROM fact_observation
--       WHERE del_flag='0' AND item_id IN (...) GROUP BY item_id
--
-- 现有 idx_fact_obs_item_time (item_id, item_time) 不含 stay_id 与 del_flag，
-- COUNT(DISTINCT stay_id) 需要逐行回表 —— 1,812 万次随机读。
-- 把 stay_id 与 del_flag 并入索引后，该查询涉及的列全在索引里。
CREATE INDEX idx_fact_obs_item_stay ON zing_ccr_db_prod.fact_observation
    (item_id, stay_id, del_flag);

-- ---------- 2. fact_lab 的变量覆盖率查询 ----------
-- 注意 fact_lab 的粒度是 encounter_id（没有 stay_id）
CREATE INDEX idx_fact_lab_item_enc ON zing_ccr_db_prod.fact_lab
    (item_id, encounter_id, del_flag);

-- ---------- 3. fact_input / fact_output ----------
-- 与 fact_observation 同形态，但这两张表规模小（数十万行），
-- 现有 (item_id, item_time) 已能定位。默认不启用。
-- CREATE INDEX idx_fact_input_item_stay ON zing_ccr_db_prod.fact_input
--     (item_id, stay_id, del_flag);
-- CREATE INDEX idx_fact_output_item_stay ON zing_ccr_db_prod.fact_output
--     (item_id, stay_id, del_flag);

-- ---------- 回滚（若装载吞吐明显下降） ----------
-- DROP INDEX zing_ccr_db_prod.idx_fact_obs_item_stay;
-- DROP INDEX zing_ccr_db_prod.idx_fact_lab_item_enc;

-- ---------- 验证建议 ----------
-- DM8 加索引后必须更新统计信息，否则优化器可能不选它：
--   ANALYZE TABLE zing_ccr_db_prod.fact_observation COMPUTE STATISTICS;
--   ANALYZE TABLE zing_ccr_db_prod.fact_lab COMPUTE STATISTICS;
--
-- 然后用执行的查询确认计划里确实用到新索引（而非仍走 item_time）：
--   EXPLAIN SELECT item_id, COUNT(DISTINCT stay_id), COUNT(*)
--     FROM zing_ccr_db_prod.fact_observation
--     WHERE del_flag='0' AND item_id IN (1,2,3) GROUP BY item_id;
