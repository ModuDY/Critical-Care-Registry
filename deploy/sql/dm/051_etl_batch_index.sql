-- ================================================================
-- 051 STG 层按批号区间取数的索引补丁（达梦 DM8）
--
-- 与 mysql/051_etl_batch_index.sql 逐条对应，语义完全一致。
-- 背景、影响面、为什么改索引而不改唯一键顺序、为什么必须测量后执行，
-- 全部写在 MySQL 那份文件头部，此处不重复 —— 只记方言差异。
--
-- 【本脚本默认不执行，需显式 opt-in。与 017 同一取向。】
--
-- ================================================================
-- 方言差异（与 017 的做法保持一致）
-- ================================================================
-- ① 语法相同：CREATE INDEX ... ON schema.table (col1, col2)
-- ② DROP 写法不同：
--      MySQL  DROP INDEX idx ON schema.table;
--      达梦   DROP INDEX schema.idx;
-- ③ 达梦不允许索引与已有约束名冲突，本脚本全部用新名字（*_batch 后缀），
--    与既有 uq_stg_*_src / idx_stg_*_time 均不重名。
-- ④ 达梦对 VARCHAR 的比较在默认大小写下与 MySQL 一致（批号是纯数字，
--    不涉及大小写问题），故区间谓词的索引可用性判断与 MySQL 相同。
--
-- ================================================================
-- 【为什么这条对达梦尤其重要】
-- ================================================================
-- A 院是达梦 8.1.4.80，实测单语句约 15 秒窗口（见
-- docs/ETL跨批搁浅-根治方案.md 与 StgExtractor 里 socketTimeout 的说明）。
-- 全表扫在 1,753 万行的观测表上远超这个窗口 —— 表现不是「慢」，
-- 而是每批都 Socket error，整个通道装不进数据。
-- LIS 表当年就是缺这个索引导致「分片抽取第一批就 Socket error」。
-- ================================================================


-- ---------- 1. 观测表（1,753 万行，最严重） ----------
CREATE INDEX idx_stg_observe_batch ON zing_ccr_db_prod.stg_observe_module_item_record
    (load_batch, id);

-- ---------- 2. 出入量表 ----------
CREATE INDEX idx_stg_io_batch ON zing_ccr_db_prod.stg_io_module_item_record
    (load_batch, id);

-- ---------- 3. CRRT / ECMO / 测量模块 ----------
CREATE INDEX idx_stg_crrt_batch ON zing_ccr_db_prod.stg_crrt_module_item_record
    (load_batch, id);
CREATE INDEX idx_stg_ecmo_batch ON zing_ccr_db_prod.stg_ecmo_module_item_record
    (load_batch, id);
CREATE INDEX idx_stg_measure_batch ON zing_ccr_db_prod.stg_measure_module_item_record
    (load_batch, id);

-- ---------- 4. 血气 ----------
CREATE INDEX idx_stg_abs_batch ON zing_ccr_db_prod.stg_abs_record_item
    (load_batch, id);

-- ---------- 5. 医嘱与用药明细 ----------
CREATE INDEX idx_stg_advice_batch ON zing_ccr_db_prod.stg_advice_execute
    (load_batch, id);
CREATE INDEX idx_stg_advice_drug_batch ON zing_ccr_db_prod.stg_advice_execute_drug
    (load_batch, id);

-- ---------- 6. 导管 / 评分 / 诊断 / 患者 ----------
CREATE INDEX idx_stg_tube_batch ON zing_ccr_db_prod.stg_tube_record
    (load_batch, id);
CREATE INDEX idx_stg_doc_score_batch ON zing_ccr_db_prod.stg_doc_record_score
    (load_batch, id);
CREATE INDEX idx_stg_diagnosis_batch ON zing_ccr_db_prod.stg_diagnosis
    (load_batch, id);
CREATE INDEX idx_stg_patient_batch ON zing_ccr_db_prod.stg_patient_info
    (load_batch, id);

-- 注：stg_patient_info_lis_item 已有 idx_stg_lis_batch (load_batch, id)，
--     本脚本不重复创建。


-- ---------- 回滚（达梦写法：DROP INDEX schema.index_name） ----------
-- DROP INDEX zing_ccr_db_prod.idx_stg_observe_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_io_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_crrt_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_ecmo_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_measure_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_abs_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_advice_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_advice_drug_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_tube_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_doc_score_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_diagnosis_batch;
-- DROP INDEX zing_ccr_db_prod.idx_stg_patient_batch;


-- ---------- 验证（达梦不看 EXPLAIN 的 type，看执行计划是否 INDEX RANGE SCAN） ----------
-- 1. 执行计划：
--   EXPLAIN SELECT COUNT(*) FROM zing_ccr_db_prod.stg_observe_module_item_record
--     WHERE load_batch > '20261207' AND load_batch <= '20261209';
--   期望出现 INDEX RANGE SCAN / idx_stg_observe_batch；
--   若出现全表扫描（FULL SCAN），不要继续加其余索引，先排查类型转换。
--
-- 2. 确认索引已建成：
--   SELECT INDEX_NAME, TABLE_NAME FROM USER_INDEXES
--    WHERE INDEX_NAME LIKE 'IDX_STG_%_BATCH';
--
-- 3. 对比装载吞吐：ETL 日志里该通道的行/秒 vs 建索引前基线。
