-- 032：给课题的队列快照补两项「当时是在什么前提下数出来的」。
--
-- 【为什么这是缺陷，而不是增强】
-- 产品定的是「出表/出图走课题快照、出包强制数据集」两者并存。并存的前提是
-- 两侧都能复现，而此前只有数据集一侧做得到：
--   research_dataset.snapshot_batch 记了「这份数据按哪一批派生数据冻的」（023），
--   而 research_project 只记了 cohort_filter + cohort_size —— 条件是文字，
--   人数是结果，**唯独没记这个结果是在哪一批派生数据上算出来的**。
--
-- 后果是可验证的：derived_* 各表按 load_batch 累积（装载器只删自己那一批），
-- 实测某院四张派生表各有 3 个批次、每批 6,623 行，同一 stay 三批都有行。
-- 于是同一个 SOFA≥8 的条件，按 20261101 那批筛出 200 人，按 20261109 那批
-- 筛出 203 人——**条件一字不差，人却不是同一批**。课题里存着「200 例」，
-- 今天重跑得到 203，而系统里没有任何一处能解释这 3 个人的来历。
--
-- 【为什么不能靠 cohort_filter 自己带批次】
-- 批号在 CohortFilterSql 里不是 WHERE 的一部分，而是挂在 LEFT JOIN 子查询上的
-- 谓词（见 Table1Service.cohortFromFull 与 DerivedSnapshot.filter）。
-- 也就是说 CohortFilter 这个对象<b>结构上装不下批次</b>，
-- 两个条件的 equals 为 true 时，它们背后可能完全是两批数据。
-- 这也是本轮同时补 project.scope 校验的原因：只比条件会判 PASS。
--
-- 【cohort_bind_time 为什么要由服务端写】
-- 它是「这批人是在哪一刻定下来的」的凭据，会被写进论文方法学。
-- 由前端带上来的时间不可信（客户端时钟、时区、甚至缓存里的旧值），
-- 而凭据一旦不可信，写它就没有意义。故本列一律取服务端时刻，
-- 与 cohort_filter 在同一条 UPDATE 里落库。
--
-- 【NULL 的语义】
-- 本列加上之前绑过的课题（老数据）为 NULL，含义是「当时没有记录批次」，
-- 不是「不分批次」。读取侧遇到 NULL 仍按当前解析的公共批次取数，
-- 但必须在口径说明里写明「该课题未记录批次」——不写就是拿今天的口径
-- 冒充当时的口径，而这正是本脚本要消灭的那类错误。
ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN snapshot_batch VARCHAR(96) DEFAULT NULL
    COMMENT '绑定队列快照时使用的派生层公共批次；NULL 表示当时未记录（非「不分批次」）';

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN cohort_bind_time TIMESTAMP NULL
    COMMENT '队列快照写入时刻，取服务端时间；NULL 表示该课题从未绑定过队列';
