-- =====================================================================
-- 047_notify_fix_dq_receivers.sql —— 修正 RULE-DQ-ALERT 的收件人
--
-- 【为什么需要这个脚本】
--   030_notify.sql 里 RULE-DQ-ALERT 的种子用 INSERT ... WHERE NOT EXISTS 写入，
--   这句话在**已经部署过 030 的库上不会重跑**。改了种子 SQL 只对全新库生效，
--   存量库仍然是 receivers='@owner' —— 而 DqRunner.emitAlert 构造的 ctx 里
--   没有 projectCode（它是全局质控扫描，签名里根本没有课题维度），
--   于是 NotifyEngine.resolveReceivers 每次都解析出空列表，
--   走 NotifyEngine:292 的空收件人分支，unroutable++，一条告警都发不出去。
--
-- 【改法】receivers: '@owner' → '@admins'
--   DQ 是数据治理层告警，受众是管理员而不是某个 PI；与 RULE-ETL-FAILED 一致。
--
-- 【幂等】WHERE 带旧值条件，重复执行不会重复更新。
-- 【方言】本条为纯 UPDATE，DM 与 MySQL 同文。
-- 修正日期：2026-12-08
-- =====================================================================

UPDATE zing_ccr_db_prod.job_notify_rule
   SET receivers   = '@admins',
       remark      = '质量告警按小时聚合，避免同一规则整天刷屏。receivers 只能配 @admins：DqRunner.emitAlert 的 ctx 只有 bizType/bizCode/actor，是全局质控扫描，没有 projectCode——原先配 @owner 会永远解析为空、unroutable++、一条都发不出去（与 RULE-PACK-FAILED 同一个坑，2026-12-08 修正）',
       update_by   = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code  = 'RULE-DQ-ALERT'
   AND receivers <> '@admins';
