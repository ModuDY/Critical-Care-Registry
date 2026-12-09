-- ================================================================
-- 051 STG 层按批号区间取数的索引补丁（MySQL / MariaDB）
--
-- 【本脚本默认不执行，需显式 opt-in】
-- 与 017 同一取向：加索引不是免费的优化，必须先在低峰期测量再决定。
-- 但本脚本与 017 有一处关键不同，见下。
--
-- ================================================================
-- 【为什么必须加：方向 C 的区间取数在所有 STG 表上都会全表扫】
-- ================================================================
-- 2026-12-09 起，下游装载器从「裸等值 load_batch = ?」改成
-- 「区间 load_batch > 已消费 AND load_batch <= 本批」（消费水位线，
-- 见 docs/ETL跨批搁浅-根治方案.md 与 EtlWatermark.TYPE_LOAD_BATCH）。
--
-- 而 13 张 STG 表里，只有 stg_patient_info_lis_item 有
-- idx_stg_lis_batch (load_batch, id)。其余 12 张的唯一键是
--   UNIQUE KEY uq_stg_*_src (src_record_id, load_batch)
-- 都把 load_batch 放在【第二列】。MySQL/达梦的复合索引只能从最左列
-- 开始用，因此 WHERE load_batch > ? 用不上它 —— 规划器只能全表扫。
--
-- 这不是理论推断，LIS 表当年就是这么踩出来的（008_stg_pipeline_lab.sql）：
--   「uq_stg_lis_src 把 load_batch 放在第二列，因此 WHERE load_batch = ?
--     用不上它。……缺此索引时分片抽取第一批就 Socket error。」
-- 也就是说：连【等值】查询在没有这个索引时都会超时，区间更不会例外。
--
-- 影响面（按表规模）：
--   stg_observe_module_item_record  ≈ 1,753 万行（实测量级）  ← 最严重
--   stg_io / stg_measure / stg_crrt / stg_ecmo 各 百万级
--   stg_advice_execute / stg_advice_execute_drug 数十万级
--   其余 数十万级以下
--
-- 每次装载会因此多出 3 次全表扫（countSource / deleteBatch / readChunk），
-- 每天凌晨一轮。观测表上一次全表扫在院方 128MB buffer pool 上是分钟级，
-- 3 次叠加会直接顶穿 JDBC 的 socketTimeout=15000。
--
-- ================================================================
-- 【为什么不能改唯一键顺序，而要新加索引】
-- ================================================================
-- uq_stg_*_src (src_record_id, load_batch) 的顺序不是随意的：
-- 幂等判据是「同一 src_record_id 在同一批只出现一次」，且
-- StgExtractor.checkCrossBatchDuplication 与 050 判据 5 都用
-- src_record_id 做前导列探测（命中索引前缀）。
-- 改序会让这些探测退化为全表扫，并且是一次 DDL 重写大表唯一键 ——
-- 风险远大于新增一个二级索引。故保持唯一键不动。
--
-- ================================================================
-- 【执行顺序与回滚】
-- ================================================================
-- 1. 先在低峰期单独执行一条，观察该表装载吞吐（ETL 日志里的行/秒）。
-- 2. 吞吐没有明显下降，再执行下一条；不要一次全上。
-- 3. 若某表装载明显变慢，按文件末尾的回滚语句 DROP 掉该索引。
--
-- 判断依据（与 017 一致）：不是「查询快了多少」，而是
--   「查询频率 × 单次节省时间」是否大于「装载频率 × 单次维护成本」。
-- 本场景中装载是每天 1 轮、但【每次装载都会撞 3 次全表扫】，
-- 所以这里的天平比 017 更偏向前者 —— 建索引的收益是确定的，
-- 成本是每天多维护一棵 B+树。
--
-- ================================================================
-- 【达梦对照】
-- ================================================================
-- 达梦侧见 deploy/sql/dm/051_etl_batch_index.sql，语法差异仅在
-- CREATE INDEX ... ON 的支持程度与「先 DROP 再建」的幂等处理，
-- 语义完全一致。
-- ================================================================


-- ---------- 1. 观测表（1,753 万行，最严重） ----------
-- 支撑：FactObservationLoader.countSource / deleteBatch / readChunk
--       「SELECT ... WHERE load_batch > ? AND load_batch <= ?」
-- 注：idx_stg_observe_item_time 与 idx_stg_observe_patient 都以
--     时间列开头，帮不上 load_batch 的区间谓词。
CREATE INDEX idx_stg_observe_batch ON zing_ccr_db_prod.stg_observe_module_item_record
    (load_batch, id);


-- ---------- 2. 出入量表（两个方向各一个装载器） ----------
-- 支撑：FactIoLoader，入量与出量是两个 taskCode，共用一个基类。
-- 注意：两个通道共用本表的两条消费水位线（按 task 分开），
--       但索引是按表建的，一个就够。
CREATE INDEX idx_stg_io_batch ON zing_ccr_db_prod.stg_io_module_item_record
    (load_batch, id);


-- ---------- 3. CRRT / ECMO / 测量模块 ----------
-- 这三个模块当前没有独立的事实层装载器（走通用的模块表处理），
-- 但 StgExtractor 的 deleteBatch（重跑幂等清理）仍按 load_batch 删，
-- 也会全表扫。表是百万级，收益明确。
CREATE INDEX idx_stg_crrt_batch ON zing_ccr_db_prod.stg_crrt_module_item_record
    (load_batch, id);
CREATE INDEX idx_stg_ecmo_batch ON zing_ccr_db_prod.stg_ecmo_module_item_record
    (load_batch, id);
CREATE INDEX idx_stg_measure_batch ON zing_ccr_db_prod.stg_measure_module_item_record
    (load_batch, id);


-- ---------- 4. 血气 ----------
-- 支撑：FactBloodgasLoader 的三处区间谓词（countSource / deleteBatch / readChunk）。
CREATE INDEX idx_stg_abs_batch ON zing_ccr_db_prod.stg_abs_record_item
    (load_batch, id);


-- ---------- 5. 医嘱与用药明细 ----------
-- 支撑：FactMedicationLoader（穿透 insertChunkFresh → readExecutesFor
-- → readExecutesSlice 三层）。用药明细是全库行数最大的通道之一。
CREATE INDEX idx_stg_advice_batch ON zing_ccr_db_prod.stg_advice_execute
    (load_batch, id);
CREATE INDEX idx_stg_advice_drug_batch ON zing_ccr_db_prod.stg_advice_execute_drug
    (load_batch, id);


-- ---------- 6. 导管 / 评分 / 诊断 / 患者 ----------
-- 患者表只有几千行（4,205），加索引的收益可以忽略，
-- 但成本同样可忽略；为了「全部 STG 表口径一致、不必逐表记忆
-- 哪张有哪张没有」，仍然加上。
CREATE INDEX idx_stg_tube_batch ON zing_ccr_db_prod.stg_tube_record
    (load_batch, id);
CREATE INDEX idx_stg_doc_score_batch ON zing_ccr_db_prod.stg_doc_record_score
    (load_batch, id);
CREATE INDEX idx_stg_diagnosis_batch ON zing_ccr_db_prod.stg_diagnosis
    (load_batch, id);
CREATE INDEX idx_stg_patient_batch ON zing_ccr_db_prod.stg_patient_info
    (load_batch, id);

-- 注：stg_patient_info_lis_item 已有 idx_stg_lis_batch (load_batch, id)，
--     本脚本不重复创建。这是 13 张 STG 表里唯一已有该索引的。


-- ---------- 回滚（若某表装载吞吐明显下降） ----------
-- DROP INDEX idx_stg_observe_batch      ON zing_ccr_db_prod.stg_observe_module_item_record;
-- DROP INDEX idx_stg_io_batch           ON zing_ccr_db_prod.stg_io_module_item_record;
-- DROP INDEX idx_stg_crrt_batch         ON zing_ccr_db_prod.stg_crrt_module_item_record;
-- DROP INDEX idx_stg_ecmo_batch         ON zing_ccr_db_prod.stg_ecmo_module_item_record;
-- DROP INDEX idx_stg_measure_batch      ON zing_ccr_db_prod.stg_measure_module_item_record;
-- DROP INDEX idx_stg_abs_batch          ON zing_ccr_db_prod.stg_abs_record_item;
-- DROP INDEX idx_stg_advice_batch       ON zing_ccr_db_prod.stg_advice_execute;
-- DROP INDEX idx_stg_advice_drug_batch  ON zing_ccr_db_prod.stg_advice_execute_drug;
-- DROP INDEX idx_stg_tube_batch         ON zing_ccr_db_prod.stg_tube_record;
-- DROP INDEX idx_stg_doc_score_batch    ON zing_ccr_db_prod.stg_doc_record_score;
-- DROP INDEX idx_stg_diagnosis_batch    ON zing_ccr_db_prod.stg_diagnosis;
-- DROP INDEX idx_stg_patient_batch      ON zing_ccr_db_prod.stg_patient_info;


-- ---------- 验证（执行后必须做，否则不知道有没有生效） ----------
-- 1. 确认索引被规划器选中（应出现 type=range 或 ref，key=idx_stg_*_batch，
--    不应出现 type=ALL）：
--   EXPLAIN SELECT COUNT(*) FROM zing_ccr_db_prod.stg_observe_module_item_record
--     WHERE load_batch > '20261207' AND load_batch <= '20261209';
--
-- 2. 对比装载吞吐：取 ETL 日志里该通道的「行/秒」与建索引前基线比。
--
-- 3. 确认按批清理仍走索引（重跑幂等路径）：
--   EXPLAIN DELETE FROM zing_ccr_db_prod.stg_observe_module_item_record
--     WHERE load_batch > '20261207' AND load_batch <= '20261209';
--
-- 【若 EXPLAIN 仍显示 type=ALL】：不要继续加其余索引。
-- 先确认是否因 load_batch 与参数类型不一致导致隐式转换
-- （参数是 VARCHAR，若传了数值会被转换，索引失效）。
