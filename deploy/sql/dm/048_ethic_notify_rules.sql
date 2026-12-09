-- =====================================================================
-- 048_ethic_notify_rules.sql —— 伦理批件到期提醒规则
--
-- 【为什么需要】伦理字段（042_project_ethics.sql）早已齐全、ProjectService 读写也已通，
--   但全仓没有任何扫描器看 ethic_expire_date —— 批件过期了没人知道。
--   而过期后继续用该批件做研究属于违规，这是合规红线，不是进度问题。
--
-- 【配 048 而不是并进里程碑规则】窗口不同（伦理 30 天 vs 里程碑 7 天：
--   伦理续批要排伦理委员会会议，流程以周计）、失效后果不同（合规 vs 进度）。
--
-- 【★ receivers 为什么配 @owner,@members】EthicScanner.emit 已在 ctx 顶层
--   放了 projectCode 与 receiverFallback。NotifyEngine.resolveReceivers(:451)
--   **只从 ctx 顶层取 projectCode**，放进 vars 里等于没放 ——
--   会解析为空、unroutable++、通知静默全部丢弃（无异常）。
--   RULE-PACK-FAILED（种子注释自述）与 RULE-PACK-DONE（8e0a61d 修复）都栽在这个坑里。
--   改这个文件的 receivers 前，请先确认 emit 的 ctx 顶层还有 projectCode。
--
-- 【为什么两段都要有】INSERT ... WHERE NOT EXISTS 只对**全新库**生效；
--   已部署过 030/034 的库不会重跑种子。所以下面紧跟一条 UPDATE 修正存量，
--   WHERE 带旧值条件保证可重复执行（幂等）。
--
-- 【方言】本文件是纯 INSERT/UPDATE，无 DDL，DM 与 MySQL 同文。
--   唯一差异：MySQL 用 `FROM DUAL` 也可省，DM 需要保留。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1. RULE-ETHIC-DUE —— 批件即将到期（30 天内）
-- ---------------------------------------------------------------------
INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level,
     title_template, content_template, dedup_minutes, enabled, remark,
     create_by, create_time, sort_no)
SELECT 'RULE-ETHIC-DUE', '伦理批件即将到期', 'ETHIC_DUE', 'SITE', '@owner,@members', 'WARN',
       '伦理批件即将到期：#projectName#',
       '课题 #projectCode#（#projectName#）的伦理批件 #ethicNo# 将于 #expireDate# 到期（剩余 #daysLeft# 天）。伦理续批需排伦理委员会会议，请提前准备材料。负责人 #ethicPi#。#time#',
       1440, '1',
       'EthicScanner 每日 08:00 扫 ethic_expire_date 落在 30 天内的已批件课题；窗口取 30 天而非里程碑的 7 天 —— 伦理续批流程以周计，7 天窗口来不及走完流程。一天只提醒一次（dedup=1440）。',
       'system', CURRENT_TIMESTAMP, 100
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-ETHIC-DUE');

-- ---------------------------------------------------------------------
-- 2. RULE-ETHIC-OVERDUE —— 批件已过期（合规红线，必须有人认领）
-- ---------------------------------------------------------------------
INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, need_ack,
     title_template, content_template, dedup_minutes, enabled, remark,
     create_by, create_time, sort_no)
SELECT 'RULE-ETHIC-OVERDUE', '伦理批件已过期', 'ETHIC_OVERDUE', 'SITE', '@owner,@members', 'URGENT', '1',
       '伦理批件已过期：#projectName#',
       '课题 #projectCode#（#projectName#）的伦理批件 #ethicNo# 已于 #expireDate# 到期，现已过期 #daysLeft# 天。批件过期期间不得继续开展该项研究，请立即续批或暂停。负责人 #ethicPi#。#time#',
       1440, '1',
       'URGENT + need_ack=1：批件过期后继续做研究属于违规，必须有人认领。与 RULE-ETHIC-DUE 同样 dedup=1440（一天一次）—— 伦理过期不是「最后一刻才知道」的事，提前 30 天已进 DUE 窗口。',
       'system', CURRENT_TIMESTAMP, 110
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-ETHIC-OVERDUE');

-- ---------------------------------------------------------------------
-- 3. 存量库修正（幂等）
--    已部署过 030/034 的库不会重跑上面的 INSERT，这里把可能存在的旧值对齐。
--    条件用「旧值不同」，重复执行不会重复更新。
-- ---------------------------------------------------------------------
UPDATE zing_ccr_db_prod.job_notify_rule
   SET receivers   = '@owner,@members',
       level       = 'WARN',
       dedup_minutes = 1440,
       enabled     = '1',
       remark      = 'EthicScanner 每日 08:00 扫 ethic_expire_date 落在 30 天内的已批件课题；窗口取 30 天而非里程碑的 7 天 —— 伦理续批流程以周计，7 天窗口来不及走完流程。一天只提醒一次（dedup=1440）。',
       update_by   = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code = 'RULE-ETHIC-DUE'
   AND (receivers <> '@owner,@members' OR level <> 'WARN' OR dedup_minutes <> 1440 OR enabled <> '1');

UPDATE zing_ccr_db_prod.job_notify_rule
   SET receivers   = '@owner,@members',
       level       = 'URGENT',
       need_ack    = '1',
       dedup_minutes = 1440,
       enabled     = '1',
       remark      = 'URGENT + need_ack=1：批件过期后继续做研究属于违规，必须有人认领。与 RULE-ETHIC-DUE 同样 dedup=1440（一天一次）—— 伦理过期不是「最后一刻才知道」的事，提前 30 天已进 DUE 窗口。',
       update_by   = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code = 'RULE-ETHIC-OVERDUE'
   AND (receivers <> '@owner,@members' OR level <> 'URGENT' OR need_ack <> '1'
        OR dedup_minutes <> 1440 OR enabled <> '1');
