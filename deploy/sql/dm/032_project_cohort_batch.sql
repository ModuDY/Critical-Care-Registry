-- 032：给课题的队列快照补两项「当时是在什么前提下数出来的」。
-- 与 mysql/032_project_cohort_batch.sql 语义逐字一致，仅注释写法不同
-- （DM8 不支持 MySQL 的列内联 COMMENT，须用 COMMENT ON 独立语句）。
--
-- 缺陷而非增强：产品定的是「出表/出图走课题快照、出包强制数据集」两者并存，
-- 而此前只有数据集一侧可复现——research_dataset.snapshot_batch 记了「按哪一批
-- 派生数据冻的」（023），research_project 只有 cohort_filter + cohort_size：
-- 条件是文字、人数是结果，唯独没记这个结果是在哪一批上算出来的。
--
-- derived_* 按 load_batch 累积，实测某院四表各 3 批、每批 6,623 行，
-- 同一 stay 三批都有行。故同一个 SOFA>=8 的条件按不同批次筛出的人数不同：
-- 条件一字不差，人却不是同一批，而系统里没有任何一处能解释那几人的来历。
--
-- 批次无法靠 cohort_filter 自带：批号在 CohortFilterSql 里不是 WHERE 的一部分，
-- 而是挂在 LEFT JOIN 子查询上的谓词，故 CohortFilter 结构上装不下批次，
-- 两个条件 equals 为 true 时背后可能完全是两批数据。这也是同时补
-- project.scope 校验的原因：只比条件会判 PASS。
--
-- NULL 语义：本列加上之前绑过的课题为 NULL，含义是「当时没有记录批次」，
-- 不是「不分批次」。读取侧遇 NULL 仍按当前解析的批次取数，但必须在口径说明里
-- 写明「该课题未记录批次」，否则就是拿今天的口径冒充当时的口径。
ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN snapshot_batch VARCHAR(96) DEFAULT NULL;

COMMENT ON COLUMN zing_ccr_db_prod.research_project.snapshot_batch
    IS '绑定队列快照时使用的派生层公共批次；NULL 表示当时未记录（非「不分批次」）';

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN cohort_bind_time TIMESTAMP NULL;

COMMENT ON COLUMN zing_ccr_db_prod.research_project.cohort_bind_time
    IS '队列快照写入时刻，取服务端时间；NULL 表示该课题从未绑定过队列';
