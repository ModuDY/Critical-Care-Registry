-- 023：给数据集登记「派生层快照批次」。
-- 与 mysql/023_dataset_snapshot_batch.sql 语义逐字一致，仅注释写法不同
-- （DM8 不支持 MySQL 的列内联 COMMENT，须用 COMMENT ON 独立语句）。
--
-- 【为什么必须加这一列】
-- derived_* 各表的唯一键含 load_batch，且装载器只删自己那一批
-- （DerivedLoadTemplate 的 DELETE ... WHERE load_batch = ?），
-- 所以历次装载的行会一直累积在同一张表里。
-- 实测某院四张派生表各有 3 个批次、每批 6,623 行，
-- 且每个 stay 在 3 个批次里都有行。
--
-- 而读取侧一律 (SELECT MAX(d.col) ... WHERE d.stay_id = s.id AND d.del_flag='0')，
-- 不挑批次 —— 「防扇出的去重 MAX」于是变成「跨三次装载取最大值」。
-- 实测 derived_apache2.total_score 有 1,663 / 6,623 例在三次装载间不一致。
--
-- NULL 语义：各表批次互不相交时写 NULL 并记入 missing_evidence，
-- 不填默认值（与 021 的契约一致）。
ALTER TABLE zing_ccr_db_prod.research_dataset
    ADD COLUMN snapshot_batch VARCHAR(96) DEFAULT NULL;

COMMENT ON COLUMN zing_ccr_db_prod.research_dataset.snapshot_batch
    IS '派生层快照批次：冻结时四张派生表共同的 load_batch；NULL 表示无公共批次，须在证据里声明';

-- 同一列也要落在 manifest 上。两表回答的是两个不同问题：
-- research_dataset 是「这份数据现在按哪一批读」，
-- research_dataset_manifest 是「建它的时候取证看到了什么」。
-- 只写前者，证据里就没有任何一位说明「按哪批读的」；
-- 只写后者更糟——manifest 允许缺失（021 的契约是取不到就留空），
-- 于是「manifest 缺失」会静默退化成「跨批取 MAX」，正是本脚本要修的 bug。
ALTER TABLE zing_ccr_db_prod.research_dataset_manifest
    ADD COLUMN snapshot_batch VARCHAR(96) DEFAULT NULL;

COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.snapshot_batch
    IS '取证时的派生层快照批次，与 research_dataset.snapshot_batch 应为同一值；NULL 表示无公共批次';
