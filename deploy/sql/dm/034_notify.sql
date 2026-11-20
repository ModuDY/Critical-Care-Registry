-- 034：通知引擎补三类落地件 —— 回执四列、用户通知偏好表、账号联系方式两列，
--      外加两条里程碑规则种子。
--
-- 业务理由与 mysql/034_notify.sql 完全一致，这里只记方言差异：
--   ① 自增：BIGINT IDENTITY(1,1)
--   ② 索引：独立 CREATE INDEX（DM8 建表内不能写 KEY）
--   ③ 注释：COMMENT ON TABLE / COMMENT ON COLUMN，不是列内联 COMMENT
--   ④ 表选项：无 ENGINE / CHARSET
--   ⑤ 一条 ALTER 只加一列（DM8 不支持逗号多列）
--
-- 【VARCHAR 长度 ×3】DM 侧 VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计，而中文
-- UTF-8 占 3 字节，故一律按 MySQL 侧字符数的 3 倍声明（依据
-- docs/事实层与DQ列契约.md §62，做法同 dm/004_p1_dims.sql 文件头）。
-- 两版列宽看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改。
--
-- 三件事的动机摘要（详见 mysql 版）：
--   一、回执四列：read_flag 只证明"打开过"，不能当"我知道了"的证据，
--       故 URGENT 且 SITE 的通知另记 need_ack / ack_flag / ack_by / ack_time。
--   二、偏好表：规则是 ADMIN 配的全院口径，偏好是个人开关，两者权限模型不同。
--   三、账号联系方式：013 的 job_sys_user 没有任何号/址，外发渠道无处取号。
--
-- 幂等：DbInit 对 ADD COLUMN 先查 ALL_TAB_COLUMNS 再执行；
-- 用 DbRun 手工重跑会报"列已存在"，属预期行为。

-- ---------- 一、回执四列 ----------
ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN need_ack CHAR(1) DEFAULT '0' NOT NULL;

COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.need_ack
    IS '是否要求回执：1 要求（仅 level=URGENT 且 channel=SITE 时才置 1）/ 0 不要求；短信没有"确认"动作';

ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN ack_flag CHAR(1) DEFAULT '0' NOT NULL;

COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.ack_flag
    IS '回执标志：0 未确认 / 1 已确认；与 read_flag 不同——已读只是打开过，回执是"我知道了"';

ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN ack_by VARCHAR(192);

COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.ack_by
    IS '首次确认人登录名；不可撤销，改确认人不覆盖首次记录';

ALTER TABLE zing_ccr_db_prod.job_notify_message
    ADD COLUMN ack_time TIMESTAMP;

COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.ack_time
    IS '首次确认时间，取服务端时刻';

CREATE INDEX idx_job_notify_message_ack
    ON zing_ccr_db_prod.job_notify_message (receiver, need_ack, ack_flag);

-- 规则级回执开关，与 mysql 版同一列（理由见 mysql/034 同名段）。
-- 默认 '0'：既有规则不填这一列时行为不变（URGENT 仍强制需要回执）。
ALTER TABLE zing_ccr_db_prod.job_notify_rule
    ADD COLUMN need_ack CHAR(1) DEFAULT '0' NOT NULL;

COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.need_ack
    IS '是否要求确认回执：1=需要（如权限变更）；级别 URGENT 仍强制需要，两者取或';

-- ---------- 二、用户通知偏好（一人一行） ----------
CREATE TABLE zing_ccr_db_prod.job_notify_pref (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    username      VARCHAR(192) NOT NULL,
    site_enabled  CHAR(1)     DEFAULT '1' NOT NULL,
    sms_enabled   CHAR(1)     DEFAULT '1' NOT NULL,
    email_enabled CHAR(1)     DEFAULT '1' NOT NULL,
    min_level     VARCHAR(48) DEFAULT 'INFO' NOT NULL,
    quiet_start   VARCHAR(24),
    quiet_end     VARCHAR(24),
    tenant_id     VARCHAR(96),
    del_flag      CHAR(1)     DEFAULT '0' NOT NULL,
    del_by        VARCHAR(96),
    del_time      TIMESTAMP,
    create_by     VARCHAR(96),
    create_time   TIMESTAMP,
    update_by     VARCHAR(96),
    update_time   TIMESTAMP,
    sort_no       INT,
    status        VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_pref_username UNIQUE (username)
);

COMMENT ON TABLE zing_ccr_db_prod.job_notify_pref
    IS '用户通知偏好（渠道开关/级别下限/免打扰；一人一行，无记录=全开+INFO+不免打扰）';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.id            IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.username      IS '登录名，引用 job_sys_user.username；一人一行，保存走 UPSERT';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.site_enabled  IS '站内渠道开关：恒为 1（留痕底线，不提供关闭）；仅用于页面展示"不可关"';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.sms_enabled   IS '短信渠道开关：0 表示不为该用户产生任何 SMS 行（不是 SKIPPED 行）';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.email_enabled IS '邮件渠道开关：0 表示不为该用户产生任何 EMAIL 行';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.min_level     IS '接收级别下限：INFO/WARN/URGENT；低于此级别只落站内，不外发';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.quiet_start   IS '免打扰开始时刻 HH:mm；NULL 表示不启用免打扰';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.quiet_end     IS '免打扰结束时刻 HH:mm；若 start>end 表示跨零点（如 22:00→07:00）';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.tenant_id     IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.del_flag      IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.del_by        IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.del_time      IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.create_by     IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.create_time   IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.update_by     IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.update_time   IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.sort_no       IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_pref.status        IS '状态';

-- ---------- 三、账号联系方式两列 ----------
ALTER TABLE zing_ccr_db_prod.job_sys_user
    ADD COLUMN mobile VARCHAR(96);

COMMENT ON COLUMN zing_ccr_db_prod.job_sys_user.mobile
    IS '手机号；短信通道的收件号码。可空：建表时全院账号都没有号码，填号是运维动作。不建索引——本次不支持按号反查账号';

ALTER TABLE zing_ccr_db_prod.job_sys_user
    ADD COLUMN email VARCHAR(384);

COMMENT ON COLUMN zing_ccr_db_prod.job_sys_user.email
    IS '邮箱；邮件通道的收件地址。可空，理由同 mobile';

-- ---------- 四、里程碑规则种子 ----------
-- 必须在本脚本种：EVENT_TYPES 加了 MILESTONE_DUE/OVERDUE 之后若没有规则，
-- emit 会以 rules=0 静默返回，页面显示"扫到 3 条到期"却一条消息都没发。
-- OVERDUE 用 URGENT 是刻意的（需要回执）；不想天天确认就把 level 调 WARN。
-- 去重 1440 分钟：扫描器每天 08:00 一次，手工重扫也不该刷屏。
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
-- 动机与 mysql 版逐条一致（见 mysql/034 同名段）：rules 为空时 emit 静默返回，
-- 页面与任务状态全都正常，就是没人收到通知。
-- ETL_DONE 故意不配规则（每批成功都通知＝每天几十条噪音），
-- 启动自检显式排除它，不是漏项。
-- 【列宽说明】本表（030）仍是 1:1 口径，未在本批 ×3；
-- 下面四条模板都远小于 DM 的字节上限（最长的 content_template 约 100 汉字＝300 字节，
-- 而 content_template 是 VARCHAR(2000)），故不需要预先加宽。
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
-- 本段两条语句（UPDATE）不受 DM 与 MySQL 语法差异影响，两方言同文。
UPDATE zing_ccr_db_prod.job_notify_rule
   SET dedup_minutes = 0,
       remark = '权限变更要求回执：need_ack=1。刻意不用 URGENT —— 每次加成员都变成红色紧急件，一周后没人再看。dedup_minutes=0（不去重）：N2 要求权限变更「即时」通知，「移除再加回」必须再发一次；重复添加已存在成员走 err 分支、不会 emit，所以不会刷屏',
       update_by = 'system',
       update_time = CURRENT_TIMESTAMP
 WHERE rule_code = 'RULE-MEMBER-ADDED'
   AND (dedup_minutes <> 0 OR remark NOT LIKE '%dedup_minutes=0%');
