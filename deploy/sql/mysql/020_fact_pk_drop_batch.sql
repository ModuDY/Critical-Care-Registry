-- ============================================================================
-- 020 事实表主键去掉 load_batch（**存量库升级脚本，全新库不需要**）
-- ============================================================================
-- 与 dm/020_fact_pk_drop_batch.sql 逐表一致，仅 DROP/ADD 的语法不同。
--
-- 【为什么需要这份脚本】
-- 005_p2_facts.sql 已经把 7 张事实表的主键改成「只含业务键」，
-- 但那只对**新建的库**生效 —— 建表语句是裸 CREATE TABLE，表已存在就整条跳过。
-- 于是存量库出现一个危险的不一致：
--   · 代码侧：装载器已改 REPLACE INTO，按主键判重（假设主键不含 load_batch）
--   · 库侧：  主键仍是 (业务键..., load_batch)
-- 结果 REPLACE INTO 按旧主键判重：不同批次的同一条业务记录仍算两行，
-- **跨批次重复原样回归**，而且不报错。
--
-- 【为什么不能指望 BatchRetention 兜底】
-- 该类已从「消除重复」降级为「清理历史标记」：只有在装载成功且对账通过后
-- 才清理旧批次，且它明确不再用于 STG。主键不一致时，重复在两次清理之间
-- 就已经被查询统计进去了。唯一可靠的约束就是主键本身。
--
-- 【执行前提，三条都必须满足】
-- 1. **先停 ETL**。迁移过程会重建整表，期间若有写入：
--    既可能在迁移的 DROP/ADD 之间插入重复行，也可能与表锁互相阻塞。
-- 2. **业务键重复必须为 0**。ADD PRIMARY KEY 遇到重复会直接失败
--    （Duplicate entry），而失败发生在表重建之后 —— 白等一场。
--    第 0 节就是查这个，必须逐表确认 total = biz_keys 才能往下做。
--    若某表不为 0：先按 018_factor_batch_dedup.sql 的口径去重，再回来执行本脚本。
-- 3. **留维护窗口**。七张表合计 2,700,084 行 / 2.4 GB（2026-11-05 精确 COUNT）。
--    InnoDB 改主键要重建表 + 全部二级索引，且 MariaDB 对 DROP PRIMARY KEY
--    不做 ONLINE，期间该表不可写。实测单表量级：
--      fact_output 674,885 / fact_input 597,729 / fact_score 570,827
--      fact_observation 334,885 / fact_bloodgas 307,669
--      fact_medication 237,649 / fact_lab 76,440
--    按 845 行/秒的装载实测速率推算，整轮在 10~30 分钟量级，
--    但 A 院实例 buffer pool 仅 128 MB，实际会更慢，按小时级预留。
--
-- 【可以重复执行，但别无谓重跑】
-- DROP PRIMARY KEY 后再 ADD PRIMARY KEY 同样列，语法上永远成立，
-- 所以本脚本重跑不会报错。但每一次都等于把整张表重建一遍 ——
-- 已迁移过的表请不要再跑。
--
-- 【为什么 DROP 和 ADD 写在同一条 ALTER 里】
-- 分成两条会出现「主键已删、新主键未建」的中间状态：
-- 此时表没有主键，任何并发写入都能插进重复行，而建新主键会当场失败。
-- 单条 ALTER 是原子的，失败就整体回滚，不留半成品。
-- ============================================================================


-- ============ 第 0 节：前置检查（只读，必须全部 total = biz_keys）============
--
-- 业务键 = 005 里的新主键，逐表抄自 DDL，**不能类推**：
-- fact_input / fact_output / fact_medication 没有 source_type 列（源表无 is_auto），
-- 曾按「所有表都有 source_type」的假设写，真库直接报 1054 Unknown column。

SELECT 'fact_observation' AS table_name, COUNT(*) AS total_rows,
       COUNT(DISTINCT stay_id, item_id, item_time, source_type, src_record_id) AS biz_keys
  FROM zing_ccr_db_prod.fact_observation
UNION ALL SELECT 'fact_lab', COUNT(*),
       COUNT(DISTINCT encounter_id, item_id, check_time, source_type, src_record_id)
  FROM zing_ccr_db_prod.fact_lab
UNION ALL SELECT 'fact_bloodgas', COUNT(*),
       COUNT(DISTINCT stay_id, item_id, item_time, source_type, src_record_id)
  FROM zing_ccr_db_prod.fact_bloodgas
UNION ALL SELECT 'fact_score', COUNT(*),
       COUNT(DISTINCT stay_id, score_code, score_time, src_record_id)
  FROM zing_ccr_db_prod.fact_score
UNION ALL SELECT 'fact_input', COUNT(*),
       COUNT(DISTINCT stay_id, item_id, item_time, src_record_id)
  FROM zing_ccr_db_prod.fact_input
UNION ALL SELECT 'fact_output', COUNT(*),
       COUNT(DISTINCT stay_id, item_id, item_time, src_record_id)
  FROM zing_ccr_db_prod.fact_output
UNION ALL SELECT 'fact_medication', COUNT(*),
       COUNT(DISTINCT stay_id, execute_time, src_record_id)
  FROM zing_ccr_db_prod.fact_medication;
-- 判据：每一行 total_rows = biz_keys 才继续。有任一不等，停止执行。


-- ============ 第 1 节：迁移 ================================================

-- 1.1 观测：1,700 万行源表对应的最核心事实表
ALTER TABLE zing_ccr_db_prod.fact_observation
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id);

-- 1.2 检验：游标是 check_time（源 id 为随机 UUID，不能按 id 递增）
ALTER TABLE zing_ccr_db_prod.fact_lab
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (encounter_id, item_id, check_time, source_type, src_record_id);

-- 1.3 血气
ALTER TABLE zing_ccr_db_prod.fact_bloodgas
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id);

-- 1.4 评分：业务键不含 item_id/item_time，走 score_code/score_time
ALTER TABLE zing_ccr_db_prod.fact_score
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (stay_id, score_code, score_time, src_record_id);

-- 1.5 入量（无 source_type 列）
ALTER TABLE zing_ccr_db_prod.fact_input
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (stay_id, item_id, item_time, src_record_id);

-- 1.6 出量（无 source_type 列）
ALTER TABLE zing_ccr_db_prod.fact_output
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (stay_id, item_id, item_time, src_record_id);

-- 1.7 用药：以执行时间定位，无 item_id
ALTER TABLE zing_ccr_db_prod.fact_medication
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (stay_id, execute_time, src_record_id);


-- ============ 第 2 节：复核（只读）==========================================
--
-- 2.1 主键里不应再出现 load_batch。
--     information_schema 的 KEY_COLUMN_USAGE 按约束名查主键列。
SELECT TABLE_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY ORDINAL_POSITION) AS pk_columns
  FROM information_schema.KEY_COLUMN_USAGE
 WHERE TABLE_SCHEMA = 'zing_ccr_db_prod'
   AND CONSTRAINT_NAME = 'PRIMARY'
   AND TABLE_NAME IN ('fact_observation', 'fact_lab', 'fact_bloodgas', 'fact_score',
                      'fact_input', 'fact_output', 'fact_medication')
 GROUP BY TABLE_NAME
 ORDER BY TABLE_NAME;
-- 判据：7 行的 pk_columns 都不含 load_batch。

-- 2.2 load_batch 列必须**仍然存在**（只是退出主键，不是删列）。
--     它仍被装载器写入、被按批统计与清理使用；
--     若误删，装载器 INSERT 会直接报 1054。
SELECT TABLE_NAME, COUNT(*) AS has_load_batch
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = 'zing_ccr_db_prod'
   AND COLUMN_NAME = 'load_batch'
   AND TABLE_NAME IN ('fact_observation', 'fact_lab', 'fact_bloodgas', 'fact_score',
                      'fact_input', 'fact_output', 'fact_medication')
 GROUP BY TABLE_NAME;
-- 判据：7 行都存在（has_load_batch = 1）。

-- 2.3 重新用第 0 节跑一遍，确认迁移过程没有引入重复。
