-- =============================================================================
-- 039  v1.4.8 全量重搬的清理脚本（B 院现场专用，DM8）
-- =============================================================================
--
-- 【只做清理，不含任何 SELECT】
-- 取证与核对在 039a，两份分开的原因：本文件用 `DbInit --exec` 执行，
-- 而 DbInit 调 Statement.execute()，SELECT 会被执行但结果集不打印。
-- 混在一起的后果是「核对看起来跑了、实际什么都没留下」。
--
--   039a_v148_precheck.sql → 清理【前】跑，看输出并留档
--   039（本文件）          → 用 DbInit --exec 执行
--   039a 第 6 节           → 清理【后】再跑一次，确认已清空
--
-- 【这个脚本为什么必须存在】
-- v1.4.8 把 STG 游标从「裸 id」改成「(create_time, id) 复合」。
-- 现场 job_etl_watermark 里 12 条 id 类型的水位线全部是旧口径留下的错误值
-- （2026-11-26 连库逐条查证）：
--
--   etl_stg_patient_info               666666                            ← 6 位测试脏数据
--   etl_stg_observe_module_item_record FA11F7FE4467B311319EF7223A9D4C6E  ← 32 位 UUID
--   etl_stg_diagnosis                  fffe5cacfca24e6ea43c56d448768810   ← 32 位 UUID
--   etl_stg_abs_record_item            0                                 ← 空哨兵（表 0 行）
--   etl_stg_advice_execute             2125634479276003330
--   etl_stg_advice_execute_drug        2125634479284391937
--   etl_stg_crrt_module_item_record    2125611911911411713
--   etl_stg_doc_record_score           2125634747476578306
--   etl_stg_ecmo_module_item_record    2103048506562416641
--   etl_stg_io_module_item_record      2125635402706554882
--   etl_stg_measure_module_item_record 2125634546619748354
--   etl_stg_tube_record                2125634225038266369
--
-- 共同问题是「指向表尾而不是真实进度」：观测表水位线是 UUID 组里字典序最大的
-- 那个（'F' > '2'），而源表 964 万行的雪花 ID 全都比它小，
-- 于是 WHERE id > 水位线 一行都取不到。13 个通道全绿、库里 5,308 行，
-- 全部是建库后新写入、id 恰好大于水位线的零星几行。
--
-- 【为什么不 UPDATE 改类型、保留旧值】
-- 旧值是 id 字符串，没有时间部分，无法反推它对应哪个 create_time。
-- 硬造一个时间（比如取源表当前 MAX(create_time)）等于再次「把历史当已完成跳过」，
-- 正是这次要修的缺陷本身。唯一正确的做法是归零后全量重搬。
--
-- 【为什么 STG 也要清空】
-- 保留旧行会让「目标表是否有该表任一历史行」为真（countTargetAnyBatch），
-- 于是 v1.4.8 走「老库升级」分支、把源表表尾当起点——一行不搬。
--
-- 【执行前提】
--   1. 已确认现场是新建库、无下游引用断裂（2026-11-26 用户确认）
--   2. 应用已停止——调度器在跑时会边清边写，结果不可控
--   3. 已跑过 039a 并把输出留档
-- =============================================================================


-- -----------------------------------------------------------------------------
-- 1. 清空水位线
-- -----------------------------------------------------------------------------
-- 只删 id 类型。LIS 三片的 check_time 水位线口径没变、值本身是对的
-- （2026-11-17 15:14:20 等），删了会让三片从 2024-10 重扫——
-- LIS 单批就要 50 秒，三片合计数小时，纯属白付。
DELETE FROM zing_ccr_db_prod.job_etl_watermark
 WHERE watermark_type = 'id';


-- -----------------------------------------------------------------------------
-- 2. 清空 13 张 STG 表
-- -----------------------------------------------------------------------------
-- 用 TRUNCATE 而不是 DELETE：DELETE 在 DM 上会留大量回滚段，
-- 观测表 964 万行的量级容易把临时表空间吃满。
-- TRUNCATE 会重置 IDENTITY，这对 STG 无影响（主键是自增代理键，
-- 业务唯一键是 (src_record_id, load_batch) 的唯一索引）。
TRUNCATE TABLE zing_ccr_db_prod.stg_observe_module_item_record;
TRUNCATE TABLE zing_ccr_db_prod.stg_io_module_item_record;
TRUNCATE TABLE zing_ccr_db_prod.stg_measure_module_item_record;
TRUNCATE TABLE zing_ccr_db_prod.stg_crrt_module_item_record;
TRUNCATE TABLE zing_ccr_db_prod.stg_ecmo_module_item_record;
TRUNCATE TABLE zing_ccr_db_prod.stg_abs_record_item;
TRUNCATE TABLE zing_ccr_db_prod.stg_patient_info_lis_item;
TRUNCATE TABLE zing_ccr_db_prod.stg_patient_info;
TRUNCATE TABLE zing_ccr_db_prod.stg_advice_execute;
TRUNCATE TABLE zing_ccr_db_prod.stg_advice_execute_drug;
TRUNCATE TABLE zing_ccr_db_prod.stg_tube_record;
TRUNCATE TABLE zing_ccr_db_prod.stg_doc_record_score;
TRUNCATE TABLE zing_ccr_db_prod.stg_diagnosis;


-- -----------------------------------------------------------------------------
-- 3. 清空 CORE / DERIVED 层
-- -----------------------------------------------------------------------------
-- 它们的输入从 STG 读，STG 清空后这些行既无来源也已被下游引用，
-- 留着只会让「维表已有数据」误导排查。
--
-- 【dim_item 不要清】它是项目字典（LIS/SOFA/APACHE 编码→名称），
-- 由配置与字典加载器生成，与本次搬迁无关。清了会让所有 fact 通道
-- 报「dim_item 没有 source_module=lab 的项目」，把问题引到完全错误的方向。
TRUNCATE TABLE zing_ccr_db_prod.dim_patient;
TRUNCATE TABLE zing_ccr_db_prod.dim_encounter;
TRUNCATE TABLE zing_ccr_db_prod.dim_stay;
TRUNCATE TABLE zing_ccr_db_prod.map_patient;
TRUNCATE TABLE zing_ccr_db_prod.map_encounter;
TRUNCATE TABLE zing_ccr_db_prod.map_stay;
TRUNCATE TABLE zing_ccr_db_prod.fact_observation;
TRUNCATE TABLE zing_ccr_db_prod.fact_observation_revision;
TRUNCATE TABLE zing_ccr_db_prod.fact_input;
TRUNCATE TABLE zing_ccr_db_prod.fact_output;
TRUNCATE TABLE zing_ccr_db_prod.fact_lab;
TRUNCATE TABLE zing_ccr_db_prod.fact_bloodgas;
TRUNCATE TABLE zing_ccr_db_prod.fact_medication;
TRUNCATE TABLE zing_ccr_db_prod.fact_score;
TRUNCATE TABLE zing_ccr_db_prod.fact_diagnosis;


-- -----------------------------------------------------------------------------
-- 4. 清空断点与任务状态
-- -----------------------------------------------------------------------------
-- 011 检查点按 (task_code, load_batch) 记，旧批次的断点会让新批次
-- 「从上一批的断点续跑」，而那个断点是旧口径的 id。
-- 任务表清空是为了让 13 个通道以 pending 重新排队——
-- failed 是终态、没有自动重试，不清就得逐条手工重置。
DELETE FROM zing_ccr_db_prod.job_etl_checkpoint;
DELETE FROM zing_ccr_db_prod.job_etl_task;

-- 【清理结束。接下来请跑 039a 的第 6 节确认已清空，再启动 v1.4.8】
