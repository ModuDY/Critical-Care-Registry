-- =============================================================================
-- 039  v1.4.8 全量重搬的清理脚本（B 院现场专用，DM8）
-- =============================================================================
--
-- 【只做清理，不含任何 SELECT】
-- 取证与核对写在《v1.4.8-B院现场处置作业单.md》里（不在本文件内）。
-- 原因：本文件用 `DbInit --exec` 执行，而 DbInit 调 Statement.execute()，
-- SELECT 会被执行但结果集不打印。混在一起的后果是「核对看起来跑了、实际什么都没留下」。
--
--   作业单第 1 节 → 清理【前】跑，看输出并留档
--   039（本文件）  → 用 DbInit --exec 执行
--   作业单第 4 节 → 清理【后】再跑一次，确认已清空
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
--   3. 已按作业单第 1 节跑过清理前取证并把输出留档
--
-- 【⚠ 不要在事务里「演练后回滚」——TRUNCATE 无法回滚】
-- 实测（2026-11-26）：本脚本 35 条语句放进一个事务、执行完再 rollback，
-- 结果前 33 条 TRUNCATE 与第 1 条 DELETE 全部真实生效，只有末尾两条 DELETE 被回滚。
-- 原因是 DM 的 TRUNCATE 属 DDL，会隐式提交，rollback 对它无效。
-- 所以「先演练一遍看能不能过」这个想法在这份脚本上不成立：
-- 一旦开始执行，清理就已经发生了。
-- 要预检语法只能：① 逐表 SELECT 确认存在 ② 在测试库上跑。
-- 本脚本已在 B 院生产库执行完毕（2026-11-26 14:49），此处留作记录。
-- =============================================================================


-- -----------------------------------------------------------------------------
-- 1. 清空水位线（全部，含 LIS 的 check_time 三条）
-- -----------------------------------------------------------------------------
-- 【为什么 check_time 也必须删——这是本脚本的一处修正】
-- 原版只删 id 类型，理由是「LIS 口径没变、值是对的，重扫要几小时」。
-- 这个理由漏了一个前提：第 2 节把 stg_patient_info_lis_item 也 TRUNCATE 了。
-- STG 清空 + 水位线停在 2026-11-17 ⇒ 2024-01 至 2026-11-17 的 84.4 万行
-- LIS 历史永远不会被搬（WHERE check_time > '2026-11-17' 取不到它们），
-- 而这正是本次要修的那一类「水位线越过后历史不可达」缺陷，只是换了张表。
--
-- 重扫成本的实测值：三片各 24~38 万行，单 code + 时间窗走
-- idx_pili_lic_ct，单片约 50 秒，三片合计约 3 分钟。这个代价换「历史完整」，
-- 明显划算——留着 84 万行缺口去省 3 分钟是错的。
DELETE FROM zing_ccr_db_prod.job_etl_watermark;


-- -----------------------------------------------------------------------------
-- 2. 清空 13 张 STG 表（含 LIS 表——配套的第 1 节已把它的水位线也删了）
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

-- 【4 张 derived 表——原版漏了，本次补上】
-- 它们由 fact 层派生（KDIGO 读 fact_lab/fact_output，SOFA 读 fact_bloodgas/fact_score，
-- APACHE II 读多项 fact，fluid 读 fact_input/fact_output）。
-- 2026-11-26 盘点时这 4 张恰好都是 0 行，所以漏清暂未造成后果；
-- 但那是运气，不是设计。一旦哪天重搬前它们已有行，残留值就是「指向已清空 STG 的派生结论」，
-- 页面会显示 KDIGO/SOFA 有数、点进去样本却是空的——比全 0 更难查。
TRUNCATE TABLE zing_ccr_db_prod.derived_sofa;
TRUNCATE TABLE zing_ccr_db_prod.derived_kdigo;
TRUNCATE TABLE zing_ccr_db_prod.derived_apache2;
TRUNCATE TABLE zing_ccr_db_prod.derived_fluid;


-- -----------------------------------------------------------------------------
-- 4. 清空断点与任务状态
-- -----------------------------------------------------------------------------
-- 011 检查点按 (task_code, load_batch) 记，旧批次的断点会让新批次
-- 「从上一批的断点续跑」，而那个断点是旧口径的 id。
-- 任务表清空是为了让 13 个通道以 pending 重新排队——
-- failed 是终态、没有自动重试，不清就得逐条手工重置。
DELETE FROM zing_ccr_db_prod.job_etl_checkpoint;
DELETE FROM zing_ccr_db_prod.job_etl_task;

-- 【清理结束。请按作业单第 4 节确认已清空，再启动 v1.4.8】
