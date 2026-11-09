-- ================================================================
-- 024 dim_stay 两列常量的来源纠正（MySQL / MariaDB）
--
-- 【本脚本修的不是取值，是「值的来源」】
-- dim_stay.is_planned 与 is_readmit_48h 在 6,623 行上全部是 '0'。
-- 这个 0 不是观察结果：CoreDimLoader 的 INSERT 列清单里从来没有这两列
-- （见 CoreDimLoader.STAY_INSERT_COLUMNS），每一行都是建表时的 DEFAULT '0' 顶上来的。
--
-- 后果在报表上很具体：Table 1 出现「计划入科：非计划 3849 (100.0%)，SMD 0.000」。
-- 单看这一行没有任何异常信号——类别齐全、百分比 100.0%、检验因为零方差而跳过，
-- 读者只能得出「本院 ICU 全部非计划入科」。而这句结论的数据基础是
-- 一个建表默认值。
--
-- 【为什么改默认值而不只是改报表】
-- 只从报表里撤掉这一行，库里的 0 还在：下一个读 dim_stay 的分析脚本、
-- 下一次宽表导出，都会重新捡起这个 0。要让「未知」与「否」可区分，
-- 只能在存储层把默认值改成 NULL，并把已存在的假 0 置空。
--
-- 【为什么可以安全地把存量 '0' 全改成 NULL】
-- 因为装载器从未写过这两列：现有 6,623 行的 create_time 全部来自
-- full-20261101 一次性装载，没有任何一行的 0 是写入进来的。
-- 若将来装载器真的开始写这两列，届时应改为按批次回填，而不是重跑本脚本。
--
-- 【DM 侧】
-- 达梦暂不作为科研目标库（deploy/sql/dm/004_p1_dims.sql 已同步改为 DEFAULT NULL），
-- 本脚本只处理 MariaDB 目标库；库名写在语句里，与 022 脚本同一写法
-- （连接串不带默认库，不加限定名会报 No database selected）。
-- ================================================================

ALTER TABLE zing_ccr_db_prod.dim_stay
    MODIFY COLUMN is_planned     CHAR(1) DEFAULT NULL
        COMMENT '是否计划入科：1=是，0=否，NULL=未接入（装载器尚未写该列）';

ALTER TABLE zing_ccr_db_prod.dim_stay
    MODIFY COLUMN is_readmit_48h CHAR(1) DEFAULT NULL
        COMMENT '48 小时内再入 ICU：1=是，0=否，NULL=未接入（装载器尚未写该列）';

UPDATE zing_ccr_db_prod.dim_stay SET is_planned     = NULL WHERE is_planned     = '0';
UPDATE zing_ccr_db_prod.dim_stay SET is_readmit_48h = NULL WHERE is_readmit_48h = '0';

-- 校验：两列应全为 NULL，且不再有默认值
--   SELECT COUNT(*) AS n,
--          SUM(is_planned IS NULL)     AS planned_null,
--          SUM(is_readmit_48h IS NULL) AS readmit_null
--     FROM zing_ccr_db_prod.dim_stay;
