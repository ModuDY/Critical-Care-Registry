-- ================================================================
-- 052 追平 fact_diagnosis 两个主要诊断标志的列注释（达梦 DM8）
--
-- 与 mysql/052_diag_primary_semantics.sql 逐条对应，语义完全一致。
-- 背景、为什么只改注释不改结构、为什么不在本脚本里重算 flag，
-- 全部写在 MySQL 那份文件头部，此处不重复 —— 只记方言差异与执行要点。
--
-- 【本脚本只含 COMMENT ON COLUMN】
--   · 无结构变更：不 ADD / DROP / MODIFY 任何列，不动索引与约束；
--   · 无数据变更：不 UPDATE / INSERT / DELETE 任何一行；
--   · 可重复执行：DM8 的 COMMENT ON COLUMN 是覆盖写，跑 1 次与跑 N 次结果相同。
--
-- 【为什么必须跑】
-- 026 建表时给 is_primary 的注释是「1=源 diag_type_name 为主要诊断」。
-- 2026-12 口径改造后这个描述已经**不成立**：判据不再是写死的名称，
-- 而是 diagnosis.primary-type-priority 这份可配置的类型优先级列表；
-- 且 is_primary 的含义从「源侧声明」变成「候选标记」。
-- 注释错比代码错更贵——下一个人会照着旧注释去「修」一个已经不存在的判据。
--
-- 【执行顺序】必须先跑 026（建表），再跑本脚本。DbInit 对
-- COMMENT ON COLUMN 会先查列是否存在，列不在则跳过并留一行日志，
-- 所以即使顺序反了也不会报错，但注释不会生效——现场请按编号顺序执行。
-- ================================================================


-- ---------- 1. is_primary：从「源侧声明」改为「候选标记」 ----------
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.is_primary
    IS '1=该行类型在 diagnosis.primary-type-priority 候选列表内（一次住院可多条）；判据 DiagnosisProperties.rankOf>0';

-- ---------- 2. is_primary_final：语义不变，但挑选顺序改了口径 ----------
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.is_primary_final
    IS '1=本次住院在候选中按四键挑出的唯一 winner（至多一行）；type_rank>diag_time>sort_no>record_id';

-- ---------- 3. diag_type_name：不再是「唯一依据」 ----------
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_type_name
    IS '诊断类别名称；与 diag_type_code 一起交给 diagnosis.primary-type-priority 判定候选资格';

-- ---------- 4. diag_type_code：升为配置的主要匹配键 ----------
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_type_code
    IS '诊断类别代码；B 院稳定编码（2出院/4死亡/8确定/7修正/1入院…），配置首选 code 而非 name';
