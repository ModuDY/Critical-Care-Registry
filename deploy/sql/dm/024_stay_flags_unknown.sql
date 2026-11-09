-- ================================================================
-- 024 dim_stay 两列常量的来源纠正（达梦 8）
--
-- 与 mysql/024_stay_flags_unknown.sql 同一目的，语法按 DM 调整：
-- DM 的列定义修改用 Oracle 风格 `MODIFY (col TYPE DEFAULT val)`，
-- 且不支持在 MODIFY 里内联 COMMENT（注释单独走 COMMENT ON COLUMN）。
--
-- 【背景】
-- is_planned 与 is_readmit_48h 在 dim_stay 上全是 '0'，但这不是观察结果：
-- CoreDimLoader 的 INSERT 列清单里从来没有这两列，每一行都是建表时的
-- DEFAULT '0' 顶上来的。于是 Table 1 出现「计划入科：非计划 100.0%，
-- SMD 0.000」——一行一类别、检验因零方差跳过，报表上没有任何异常信号。
--
-- 【为什么改默认值】
-- 只把这一行从报表撤掉，库里的 0 还在：下一个读 dim_stay 的脚本、
-- 下一次宽表导出都会重新捡起它。要让「未知」与「否」可区分，
-- 只能在存储层把默认值改成 NULL，并把已存在的假 0 置空。
--
-- 【可安全置空的理由】
-- 装载器从未写过这两列：现有行的 create_time 全部来自 full-20261101
-- 一次性装载，没有任何一行的 0 是写入进来的。若将来装载器开始写这两列，
-- 应改为按批次回填，而不是重跑本脚本。
--
-- 【幂等】
-- 重复执行安全：MODIFY 改的是同一份定义；UPDATE 第二次匹配 0 行。
-- 目标库若与 004_p1_dims.sql 建的库同名，请按实际库名替换前缀。
-- ================================================================

ALTER TABLE zing_ccr_db_prod.dim_stay MODIFY (is_planned CHAR(1) DEFAULT NULL);
ALTER TABLE zing_ccr_db_prod.dim_stay MODIFY (is_readmit_48h CHAR(1) DEFAULT NULL);

UPDATE zing_ccr_db_prod.dim_stay SET is_planned     = NULL WHERE is_planned     = '0';
UPDATE zing_ccr_db_prod.dim_stay SET is_readmit_48h = NULL WHERE is_readmit_48h = '0';

COMMENT ON COLUMN zing_ccr_db_prod.dim_stay.is_planned IS
    '是否计划入科：1=是，0=否，NULL=未接入（装载器尚未写该列）';
COMMENT ON COLUMN zing_ccr_db_prod.dim_stay.is_readmit_48h IS
    '48 小时内再入 ICU：1=是，0=否，NULL=未接入（装载器尚未写该列）';
