-- 023：给数据集登记「派生层快照批次」。
--
-- 【为什么必须加这一列】
-- derived_* 各表的唯一键含 load_batch，且装载器只删自己那一批
-- （DerivedLoadTemplate 的 DELETE ... WHERE load_batch = ?），
-- 所以历次装载的行会一直累积在同一张表里。
-- 实测某院四张派生表各有 3 个批次、每批 6,623 行，
-- 且**每个 stay 在 3 个批次里都有行**。
--
-- 而读取侧（Table1Service / CohortFilterSql / DatasetBuilderService）
-- 一律写成 (SELECT MAX(d.col) ... WHERE d.stay_id = s.id AND d.del_flag='0')，
-- 不挑批次 —— 于是「防扇出的去重 MAX」变成了「跨三次装载取最大值」。
--
-- 【实测代价（A 院 2026-11-09，判据 = 换口径后该列取值发生变化的停留数）】
--   列                        会变例数 / 6,623   旧均值 -> 新均值
--   derived_sofa.sofa_total        167 ( 2.5%)   2.278 -> 2.253
--   derived_apache2.total_score  1,448 (21.9%)   9.284 -> 8.230
--   derived_kdigo.stage            163 ( 2.5%)   0.404 -> 0.338
--   derived_fluid.net_72h_ml         0           不变（三批该列一致）
-- 四表公共批次解析为 20261109。
--
-- 注意判据不是「三批间取值不唯一」——那个数一定 >= 本例数（取值都相同则
-- MAX 必然不变，反之不然）。本例数是「已出的包会不会变」的答案，
-- 也是诚实的代价：APACHE II 均值下降 11.4%，Table 1 那一行与全部校验值随之改变，
-- 改造前已出的研究包作废。这是选「钉单批」而非「跨批取 MAX」的必然代价。
--
-- 本列记下「这个数据集是在哪一批派生数据上冻的」，读取侧据此过滤。
--
-- 【NULL 的语义】
-- 各表批次互不相交时（例如某院三张表在 full-20261101、fluid 在另一批）
-- 解析不出公共批次，本列写 NULL 并把 snapshot_batch 记入 manifest 的
-- missing_evidence —— 与 021 的契约一致：取不到就留空让人看见，绝不填默认值。
--
-- 【为什么不是给派生表加「当前批」标记】
-- 那会改动派生装载器的写入契约（它按批次留痕是有意的，见 006 的注释）。
-- 读取侧钉批次只影响怎么读，不影响怎么写。
ALTER TABLE zing_ccr_db_prod.research_dataset
    ADD COLUMN snapshot_batch VARCHAR(96) DEFAULT NULL
    COMMENT '派生层快照批次：冻结时四张派生表共同的 load_batch；NULL 表示无公共批次';

-- 同一列也要落在 manifest 上。
--
-- 【为什么两处都要，不能只落一处】这两张表回答的是两个不同的问题：
-- research_dataset 记的是「这份数据现在按哪一批读」，
-- research_dataset_manifest 记的是「建这份数据的那次取证看到了什么」。
-- 只写前者的后果是：数据被按 A 批读出来，而证据里没有任何一位说明这件事，
-- 一年后复现的人只能看到「派生表里有三批」，然后自己猜当时用的是哪批。
-- 只写后者更糟：读取侧就要为了拿一个批号去 JOIN manifest，
-- 而 manifest 允许缺失（021 的契约是「取不到就留空」，不是「必须有」），
-- 于是「manifest 缺失」会静默退化成「跨批次取 MAX」——正是本脚本要修的那个 bug。
ALTER TABLE zing_ccr_db_prod.research_dataset_manifest
    ADD COLUMN snapshot_batch VARCHAR(96) DEFAULT NULL
    COMMENT '取证时的派生层快照批次，与 research_dataset.snapshot_batch 应为同一值；NULL 表示无公共批次';
