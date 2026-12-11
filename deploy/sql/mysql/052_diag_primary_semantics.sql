-- ================================================================
-- 052 追平 fact_diagnosis 两个主要诊断标志的列注释（MySQL / MariaDB）
-- ================================================================
-- 与 dm/052_diag_primary_semantics.sql 逐条同义，仅方言写法不同：
--   · MySQL 用 ALTER TABLE ... MODIFY COLUMN ... COMMENT（内联），
--     达梦用 COMMENT ON COLUMN（DM8 不认内联 COMMENT）；
--   · 本脚本没有 COMMENT ON 语句，因为 MySQL 的列注释只能随列定义一起写。
--
-- ================================================================
-- 【本脚本只改注释，不改结构、不改数据】
-- ================================================================
-- 下面每条 MODIFY COLUMN 都是**逐字复制 026 的列定义、只改 COMMENT 文字**：
-- 类型、NULL/NOT NULL、DEFAULT 一律与 026 保持一字不差。
-- 这一点必须由人守住：MODIFY COLUMN 是全列重定义，写漏一个 NOT NULL 或
-- DEFAULT 就会顺手把约束改掉——而改完之后表照常能用，没人会发现。
-- 因此这里额外声明：
--   is_primary / is_primary_final  CHAR(1)  DEFAULT '0'   （可空，与 026 一致）
--   diag_type_name / diag_type_code  VARCHAR(150)         （可空，与 026 一致）
--
-- 无 UPDATE / INSERT / DELETE —— 两个 flag 的重算**不在本脚本里做**。
--
-- ================================================================
-- 【为什么必须跑】
-- ================================================================
-- 026 建表时 is_primary 的注释是「1=源 diag_type_name 为主要诊断」。
-- 2026-12 口径改造后这个描述已经**不成立**：
--   · 判据不再是写死的名称，而是 diagnosis.primary-type-priority 这份可配置列表；
--   · is_primary 的含义从「源侧声明」变成「候选标记」（一次住院可多条，
--     判据是 DiagnosisProperties.rankOf > 0）。
-- 注释错比代码错更贵——下一个人会照着旧注释去「修」一个已经不存在的判据，
-- 而那个「修」会正好把 B 院的 bug 装回来（写死一个名称）。
--
-- 注释文本与 DiagnosisProperties 的 Javadoc 措辞保持同一份真相：
--   is_primary        = 「该行属于本次口径认定的主要诊断候选类型」
--   is_primary_final  = 「本次住院在候选中挑出的唯一 winner，至多一行」
--   不变式            = is_primary_final ⊆ is_primary
--
-- ================================================================
-- 【为什么不在这里重算 flag】
-- ================================================================
-- 把 flag 从 '0' 刷成新口径需要在 SQL 里重算 winner：
-- 住院窗过滤 + 类型优先级 + 四键排序 + 「每次住院至多一行」。
-- 那等于把 FactDiagnosisLoader 的整套逻辑抄成第二份 SQL。
-- 本项目对「两份口径」的立场是明确的（FactDiagnosisMapperTest 守着这一条）：
-- 两份实现必漂，漂了以后表现是「页面和判据各说各话」。
-- 正确做法是清空消费水位线让装载器重跑一遍 —— 见
-- docs/1.11.0-升级作业单-主要诊断口径.md。
--
-- 【本脚本可重复执行】MODIFY COLUMN 用同样的定义再跑一次，结果是同样的定义。
-- ================================================================


-- ---------- 1. is_primary：从「源侧声明」改为「候选标记」 ----------
ALTER TABLE zing_ccr_db_prod.fact_diagnosis
    MODIFY COLUMN is_primary CHAR(1) DEFAULT '0'
    COMMENT '1=该行类型在 diagnosis.primary-type-priority 候选列表内（一次住院可多条）；判据 DiagnosisProperties.rankOf>0';

-- ---------- 2. is_primary_final：语义不变，但挑选顺序改了口径 ----------
ALTER TABLE zing_ccr_db_prod.fact_diagnosis
    MODIFY COLUMN is_primary_final CHAR(1) DEFAULT '0'
    COMMENT '1=本次住院在候选中按四键挑出的唯一 winner（至多一行）；type_rank>diag_time>sort_no>record_id';

-- ---------- 3. diag_type_name：不再是「唯一依据」 ----------
ALTER TABLE zing_ccr_db_prod.fact_diagnosis
    MODIFY COLUMN diag_type_name VARCHAR(150)
    COMMENT '诊断类别名称；与 diag_type_code 一起交给 diagnosis.primary-type-priority 判定候选资格';

-- ---------- 4. diag_type_code：升为配置的主要匹配键 ----------
ALTER TABLE zing_ccr_db_prod.fact_diagnosis
    MODIFY COLUMN diag_type_code VARCHAR(150)
    COMMENT '诊断类别代码；B 院稳定编码（2出院/4死亡/8确定/7修正/1入院…），配置首选 code 而非 name';
