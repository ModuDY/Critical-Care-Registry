-- 034：通知引擎补三类落地件 —— 回执四列、用户通知偏好表、账号联系方式两列，
--      外加两条里程碑规则种子。
--
-- 【为什么 030 建完通知模块却"配了不用"】
-- 030 建齐了消息/规则/通道三张表，也种了四条规则，但代码里只有 CRUD，
-- 没有任何一处 emit —— 于是页面上的规则永远不触发，站内信只剩"手工发"一条路。
-- 本批补上引擎（NotifyEngine）后，规则才会真的开始落到 job_notify_message。
-- 而"真的发出去"这件事又立刻带来三个 030 没覆盖的问题，就是本脚本的三件事：
--
-- 【一、回执（need_ack/ack_flag/ack_by/ack_time）】
-- URGENT 级通知问的是"你到底知不知道"。原表只有 read_flag ——
-- 打开页面即置已读，这个动作零成本，不能当"我知道了我处理了"的证据。
-- 故新增独立的回执四列：need_ack 表示该行要求确认，ack_flag 才是确认。
-- need_ack 只在 level='URGENT' 且 channel='SITE' 时为 '1'：
-- 短信没有"确认"这个动作，给短信行置 need_ack 会造出永远清不掉的待办。
--
-- 【二、用户偏好（job_notify_pref）】
-- 规则决定"该通知谁"，偏好决定"这个人愿不愿意这么被通知"。两者必须分开：
-- 规则是 ADMIN 配的全院口径，偏好是个人自己的开关；混在一张表里，
-- 用户改一次偏好就要动 ADMIN 配的行，权限模型立刻乱。
-- 三种过滤的语义互不相同（实现见 NotifyEngine.prefFilter）：
--   ① 关掉某渠道   → 不产生该渠道的行（用户明确不要，发了就是骚扰）；
--   ② 免打扰时段   → 站内照发，外发渠道产生一行 SKIPPED + '免打扰时段'
--                    （"本应发而未发"必须留痕，否则用户问"为什么我没收到"
--                     时无法回答）；
--   ③ 级别低于下限 → 站内照发，外发 SKIPPED + '低于级别下限'。
-- 站内信永不受偏好影响：它是留痕底线，关了就没有任何可追溯的送达证据。
--
-- 【三、账号联系方式（mobile/email）】
-- 013 的 job_sys_user 只有 username/pwd_hash/display_name/role，
-- 没有任何联系方式 —— 于是"发短信/发邮件"在数据上无处取号。
-- 这两列可空且不建索引：本次不支持"按手机号反查账号"，
-- 建索引等于为一条不存在的查询付写入成本。
-- 取不到联系方式时，该渠道落 send_status='SKIPPED' + '无手机号'/'无邮箱'，
-- 不静默丢弃、也不退化成站内信假装发出去了。
--
-- 【为什么 ALTER 不加 IF NOT EXISTS】
-- MySQL 5.7 不支持 ADD COLUMN IF NOT EXISTS，写了就两端分叉。
-- 幂等由 DbInit 保证：它对 ADD COLUMN 先查 information_schema.COLUMNS
-- 再执行（见 023 文件头的说明）。用 DbRun 手工重跑本脚本会报"列已存在"，
-- 这是预期行为，不是缺陷。

-- ---------- 一、回执四列 ----------
ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN need_ack CHAR(1) DEFAULT '0' NOT NULL
    COMMENT '是否要求回执：1 要求（仅 level=URGENT 且 channel=SITE 时才置 1）/ 0 不要求；短信没有"确认"动作';

ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN ack_flag CHAR(1) DEFAULT '0' NOT NULL
    COMMENT '回执标志：0 未确认 / 1 已确认；与 read_flag 不同——已读只是打开过，回执是"我知道了"';

ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN ack_by VARCHAR(64)
    COMMENT '首次确认人登录名；不可撤销，改确认人不覆盖首次记录';

ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN ack_time TIMESTAMP NULL
    COMMENT '首次确认时间，取服务端时刻';

-- 首页 URGENT 横幅与"默认筛选未确认"都按 (收件人, 要求回执, 未确认) 取
CREATE INDEX idx_job_notify_message_ack
    ON zing_ccr_db_prod.job_notify_message (receiver, need_ack, ack_flag);

-- 规则级回执开关。job_notify_message.need_ack 是**消息级**的（这一行要不要确认），
-- 这里是**规则级**的（这类事件要不要确认）。两者不能共用一个列：
-- 「权限变更」要求回执，但它不该被提到 URGENT（那会让每次加成员都变成红色紧急件），
-- 而原先的判定只有 `level='URGENT' && channel='SITE'`，于是 WARN 级的
-- 「成员变更」永远拿不到回执 —— 而这恰好是甲方问题清单里"权限变更谁确认了"的答案。
-- 默认 0：已存在的规则不填这一列，行为与改动前完全一致（URGENT 仍强制需要）。
ALTER TABLE zing_ccr_db_prod.job_notify_rule
    ADD COLUMN need_ack CHAR(1) DEFAULT '0' NOT NULL
    COMMENT '是否要求确认回执：1=需要（如权限变更）；级别 URGENT 仍强制需要，两者取或';

-- ---------- 二、用户通知偏好（一人一行） ----------
CREATE TABLE zing_ccr_db_prod.job_notify_pref (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    username      VARCHAR(64) NOT NULL COMMENT '登录名，引用 job_sys_user.username；一人一行，保存走 UPSERT',
    -- 三个渠道开关。site_enabled 恒为 '1'：站内信是留痕底线，不给关。
    -- 保留这一列而不是干脆不建，是为了让前端能读到"站内不可关"这个事实，
    -- 而不是靠页面文案硬写一句"站内通知不能关闭"。
    site_enabled  CHAR(1)     DEFAULT '1' NOT NULL COMMENT '站内渠道开关：恒为 1（留痕底线，不提供关闭）；仅用于页面展示"不可关"',
    sms_enabled   CHAR(1)     DEFAULT '1' NOT NULL COMMENT '短信渠道开关：0 表示不为该用户产生任何 SMS 行（不是 SKIPPED 行）',
    email_enabled CHAR(1)     DEFAULT '1' NOT NULL COMMENT '邮件渠道开关：0 表示不为该用户产生任何 EMAIL 行',
    min_level     VARCHAR(16) DEFAULT 'INFO' NOT NULL COMMENT '接收级别下限：INFO/WARN/URGENT；低于此级别只落站内，不外发',
    -- 免打扰：空=不启用。start>end 表示跨零点（如 22:00→07:00），
    -- 故不是"start<now<end"一条判断，见 NotifyEngine.inQuietHours()
    quiet_start   VARCHAR(8)  COMMENT '免打扰开始时刻 HH:mm；NULL 表示不启用免打扰',
    quiet_end     VARCHAR(8)  COMMENT '免打扰结束时刻 HH:mm；若 start>end 表示跨零点（如 22:00→07:00）',
    tenant_id     VARCHAR(32) COMMENT '租户标识',
    del_flag      CHAR(1)     DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by        VARCHAR(32) COMMENT '删除人',
    del_time      TIMESTAMP   NULL COMMENT '删除时间',
    create_by     VARCHAR(32) COMMENT '创建人',
    create_time   TIMESTAMP   NULL COMMENT '创建时间',
    update_by     VARCHAR(32) COMMENT '更新人',
    update_time   TIMESTAMP   NULL COMMENT '更新时间',
    sort_no       INT         COMMENT '排序号',
    status        VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_pref_username UNIQUE (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='用户通知偏好（渠道开关/级别下限/免打扰；一人一行，无记录=全开+INFO+不免打扰）';

-- ---------- 三、账号联系方式两列 ----------
ALTER TABLE zing_ccr_db_prod.job_sys_user
    ADD COLUMN mobile VARCHAR(32)
    COMMENT '手机号；短信通道的收件号码。可空：建表时全院账号都没有号码，填号是运维动作。不建索引——本次不支持按号反查账号';

ALTER TABLE zing_ccr_db_prod.job_sys_user
    ADD COLUMN email VARCHAR(128)
    COMMENT '邮箱；邮件通道的收件地址。可空，理由同 mobile';

-- ---------- 四、里程碑规则种子 ----------
-- 为什么必须在本脚本种：NotifyService.EVENT_TYPES 加了 MILESTONE_DUE/OVERDUE
-- 两项之后，若没有对应规则，emit 会以 rules=0 静默返回 ——
-- 页面显示"扫描到 3 条到期"，而一条消息都没发出去，且不报错。
--
-- OVERDUE 用 URGENT 是刻意的：它需要回执（"逾期了你知不知道"）。
-- 甲方若不想天天收确认，把 level 调成 WARN 即可，不必改代码。
-- 去重 1440 分钟（一天）：扫描器每天 08:00 跑一次，同一条步骤一天只该提醒一次；
-- 手工重复点 /api/projects/steps/milestone-scan 也不该刷屏。
-- 【种子为什么写成 INSERT ... SELECT ... WHERE NOT EXISTS】
-- 裸 INSERT 在「表已存在、种子已存在」的重跑下必然撞唯一键，建库整轮以 rc=1
-- 结束。而其余语句都已幂等（对象存在即跳过），只有种子会让「断了就重跑」在
-- 最后一步前功尽弃 —— 现场看到的是「关键表几乎全命中、只报一个唯一键冲突」，
-- 很难相信是种子那一行造成的（013 当年就是这样改的）。
-- 不用 INSERT IGNORE / ON DUPLICATE KEY UPDATE：那是 MySQL 专有写法
-- （DM8 实测报 -2007），两版脚本就无法保持同构了。
INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-MILESTONE-DUE', '课题步骤即将到期', 'MILESTONE_DUE', 'SITE', '@owner,@members', 'WARN', '步骤即将到期：#stepName#', '课题 #projectCode# 的步骤「#stepName#」将于 #planDate# 到期（剩余 #daysLeft# 天）。请在课题工作台更新进度。#time#', 1440, '1', '每日 08:00 扫描 plan_date 落在 7 天内的未完成步骤；一天只提醒一次，避免手工重扫刷屏', 'system', CURRENT_TIMESTAMP, 50
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-MILESTONE-DUE');

INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-MILESTONE-OVERDUE', '课题步骤已逾期', 'MILESTONE_OVERDUE', 'SITE', '@owner,@members', 'URGENT', '步骤已逾期：#stepName#', '课题 #projectCode# 的步骤「#stepName#」应于 #planDate# 完成，现已逾期 #daysLeft# 天。请立即处理或调整计划日期。#time#', 1440, '1', '逾期需回执（URGENT → need_ack=1）。不想天天确认就把级别调 WARN，不必改代码', 'system', CURRENT_TIMESTAMP, 60
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-MILESTONE-OVERDUE');

-- ---------- 五、补齐「接了线但没规则」的四类事件 ----------
-- 【为什么必须补：静默失败比报错难查得多】
-- NotifyEngine 先按 event_type 查启用规则，rules 为空时直接 return 并只往 note 里
-- 写一句「事件 X 没有启用的规则」。于是一个已经接好 emit 的调用点，页面上一切正常、
-- 接口 200、任务状态也正确，就是没有任何人收到通知 —— 甲方那句
-- 「出包失败后谁收到了通知」的答案曾经是「没人」。
--
-- 【ETL_DONE 故意不配规则，这是产品决定，不是漏项】
-- 每批抽取成功都通知＝每天几十条噪音，成功不必报。失败才是要人处理的。
-- 启动自检（NotifyEngine#checkRuleCoverage）把 ETL_DONE 显式排除在告警之外，
-- 后来的人别以为漏了。
INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, need_ack, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-PACK-FAILED', '研究包出包失败', 'PACK_FAILED', 'SITE,SMS', '@admins', 'URGENT', '1', '研究包出包失败：任务 #taskId#', '出包任务 #taskId# 失败：#errorMsg#。请到「研究包」页查看失败原因后重试。#time#', 30, '1', '出包失败必须有人认领；SMS 默认 dry-run，不会真的发出去。receivers 只配 @admins：PACK_FAILED 的 ctx 里只有 taskId/errorMsg，没有 projectCode，配 @owner 会永远解析为空（每次失败多一条 warn、并抬高 unroutable）', 'system', CURRENT_TIMESTAMP, 70
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-PACK-FAILED');

INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, need_ack, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-MEMBER-ADDED', '课题新增成员', 'MEMBER_ADDED', 'SITE', '@members,@admins', 'WARN', '1', '课题 #projectCode# 新增成员：#username#', '课题 #projectCode# 新增成员 #username#（项目角色 #memberRole#），操作人 #actor#。权限变更请确认知悉。#time#', 0, '1', '权限变更要求回执：need_ack=1。刻意不用 URGENT —— 每次加成员都变成红色紧急件，一周后没人再看。dedup_minutes=0（不去重）：N2 要求权限变更「即时」通知，「移除再加回」必须再发一次；重复添加已存在成员走 err 分支、不会 emit，所以不会刷屏', 'system', CURRENT_TIMESTAMP, 80
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-MEMBER-ADDED');

INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, need_ack, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-TOPIC-ACHIEVEMENT', '主题成果登记', 'TOPIC_ACHIEVEMENT', 'SITE', '@members', 'INFO', '0', '新登记成果：#title#', '主题 #topicCode# 登记了新成果「#title#」（#achieveType#），登记人 #actor#。成果编码 #achieveCode#。#time#', 60, '1', '成果登记知会主题成员；不用回执——登记本身已有审计留痕', 'system', CURRENT_TIMESTAMP, 90
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-TOPIC-ACHIEVEMENT');

INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, need_ack, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-ACCESS-DENIED', '越权访问被拒告警', 'ACCESS_DENIED', 'SITE', '@admins', 'WARN', '0', '越权访问被拒：#count# 次', '用户 #user#（#role#）在 10 分钟内 #count# 次试图 #method# #path# 被拒。请确认是角色配置问题还是异常行为。#time#', 60, '1', '阈值触发：同一账号同一入口 10 分钟 5 次才报，报完清窗口；只走站内，不外发短信（审计类告警不值得为它付短信费）', 'system', CURRENT_TIMESTAMP, 100
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-ACCESS-DENIED');

-- ---------- 六、已建库的口径修正（幂等） ----------
-- 上面的 INSERT 只对「还没跑过 034」的库生效。**已经跑过的库不会再进 INSERT**，
-- 所以口径调整必须单独写一条 UPDATE，否则现场出现「脚本是对的、库里是旧的」。
--
-- RULE-MEMBER-ADDED 的 dedup_minutes：60 → 0（不去重）。
-- 甲方 N2 原文是「即时生成并发送权限变更通知」，去重吞掉的恰恰是
-- 「变更已经发生了、收件人不知道」；而「移除 → 再加回」在产品上就是两次真实变更。
-- 不必担心刷屏：重复点「添加一个已存在的成员」在 addMember 里走 err 分支、
-- 根本不会 emit（用户校验与「已存在」判定都在 emit 之前）。
-- 里程碑那两条继续保留 1440 —— 那是「一天只提醒一次」的正确语义，不要跟着改。
UPDATE zing_ccr_db_prod.job_notify_rule
   SET dedup_minutes = 0,
       remark = '权限变更要求回执：need_ack=1。刻意不用 URGENT —— 每次加成员都变成红色紧急件，一周后没人再看。dedup_minutes=0（不去重）：N2 要求权限变更「即时」通知，「移除再加回」必须再发一次；重复添加已存在成员走 err 分支、不会 emit，所以不会刷屏',
       update_by = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code = 'RULE-MEMBER-ADDED'
   AND (dedup_minutes <> 0 OR remark NOT LIKE '%dedup_minutes=0%');
