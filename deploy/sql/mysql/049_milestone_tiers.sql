-- =====================================================================
-- 049_milestone_tiers.sql —— 里程碑临期提醒按剩余天数分三档
--
-- 【为什么需要】分档前「还有 7 天」与「明天到期」是同一个事件（MILESTONE_DUE）
--   同一级别（WARN），紧迫度没有梯度 —— 用户对前者不会动作，对后者必须动作，
--   却看不出区别。分三档后：4-7 天 INFO、1-3 天 WARN、今天到期 WARN + 兜底收件人。
--
-- 【为什么靠拆 eventType 而不是改 dedup_minutes】
--   去重键是 eventType + bizCode（NotifyEngine:363-385），换 eventType 天然互相隔离，
--   不会被 1440 分钟窗口互相吞掉。而「用去重窗口表达提醒频率」是概念混用：
--   半年后没人说得清一个 dedup_minutes=240 到底是为了防刷屏还是为了加密提醒。
--   故三档的 dedup 一律保持 1440（一天一次），分档只体现在 eventType 与 level 上。
--
-- 【bizCode 不带档位】MilestoneScanner 保持 projectCode + ":" + stepKey。
--   档位已由 eventType 隔离；再加 tier 后缀会让「同一课题同一阶段的提醒」在库里
--   散成多行，查重时看不出是同一件事。
--
-- 【★ receivers 为什么是 @owner,@members】MilestoneScanner.emit 已在 ctx 顶层
--   放了 projectCode（:397）。NotifyEngine.resolveReceivers(:451) 只从顶层取它，
--   放进 vars 里等于没放 —— 会解析为空、unroutable++、通知静默全部丢弃（无异常）。
--   RULE-PACK-FAILED 与 RULE-PACK-DUE 都栽在这个坑里。
--
-- 【为什么两段都要有】INSERT ... WHERE NOT EXISTS 只对全新库生效；
--   已部署过 030/034 的库不会重跑种子。所以下面紧跟 UPDATE 修正存量（幂等）。
--
-- 【方言】纯 INSERT/UPDATE，无 DDL，DM 与 MySQL 同文。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1. RULE-MILESTONE-DUE-SOON —— 1-3 天内到期（WARN）
-- ---------------------------------------------------------------------
INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-MILESTONE-DUE-SOON', '课题步骤本周内到期', 'MILESTONE_DUE_SOON', 'SITE', '@owner,@members', 'WARN', '步骤本周内到期：#stepName#', '课题 #projectCode# 的步骤「#stepName#」将于 #planDate# 到期（剩余 #daysLeft# 天），已不足一周。请尽快安排。#time#', 1440, '1', '分档：1-3 天。与 RULE-MILESTONE-DUE（4-7 天，INFO）区别在紧迫度 —— 三个月前提醒会被无视，三天内不会。dedup 保持 1440：分档靠 eventType 隔离，不靠去重窗口。', 'system', CURRENT_TIMESTAMP, 55
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-MILESTONE-DUE-SOON');

-- ---------------------------------------------------------------------
-- 2. RULE-MILESTONE-DUE-TODAY —— 今天到期（WARN + 兜底收件人）
-- ---------------------------------------------------------------------
INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-MILESTONE-DUE-TODAY', '课题步骤今天到期', 'MILESTONE_DUE_TODAY', 'SITE', '@owner,@members', 'WARN', '步骤今天到期：#stepName#', '课题 #projectCode# 的步骤「#stepName#」今天（#planDate#）到期。今天不完成明天即逾期。#time#', 1440, '1', '分档：今天到期（daysLeft=0）。MilestoneScanner 对本事件与逾期一样挂 receiverFallback=@admins —— 「今天不做」明天就是逾期，已进入「没人管会烂下去」的区间。', 'system', CURRENT_TIMESTAMP, 58
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-MILESTONE-DUE-TODAY');

-- ---------------------------------------------------------------------
-- 3. 存量修正：RULE-MILESTONE-DUE 从 WARN 降到 INFO
--    分档前 4-7 天也是 WARN，与 1-3 天、今天到期没有区别；降级后紧迫度才有梯度。
--    注意：这是改既有规则的 level，属于行为变更 —— 已部署的库靠这条 UPDATE 生效。
-- ---------------------------------------------------------------------
UPDATE zing_ccr_db_prod.job_notify_rule
   SET level       = 'INFO',
       remark      = '每日 08:00 扫描 plan_date 落在 7 天内的未完成步骤；一天只提醒一次，避免手工重扫刷屏。分档后本条只管 4-7 天（INFO），1-3 天走 RULE-MILESTONE-DUE-SOON（WARN），今天到期走 RULE-MILESTONE-DUE-TODAY（WARN + 兜底）。分档靠 eventType 隔离，不靠改 dedup。',
       update_by   = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code = 'RULE-MILESTONE-DUE'
   AND (level <> 'INFO' OR remark NOT LIKE '%分档后本条只管 4-7 天%');

-- ---------------------------------------------------------------------
-- 4. 存量修正：两条新规则的字段对齐（幂等，重复执行不重复更新）
-- ---------------------------------------------------------------------
UPDATE zing_ccr_db_prod.job_notify_rule
   SET receivers   = '@owner,@members',
       level       = 'WARN',
       dedup_minutes = 1440,
       enabled     = '1',
       update_by   = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code = 'RULE-MILESTONE-DUE-SOON'
   AND (receivers <> '@owner,@members' OR level <> 'WARN' OR dedup_minutes <> 1440 OR enabled <> '1');

UPDATE zing_ccr_db_prod.job_notify_rule
   SET receivers   = '@owner,@members',
       level       = 'WARN',
       dedup_minutes = 1440,
       enabled     = '1',
       update_by   = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code = 'RULE-MILESTONE-DUE-TODAY'
   AND (receivers <> '@owner,@members' OR level <> 'WARN' OR dedup_minutes <> 1440 OR enabled <> '1');
