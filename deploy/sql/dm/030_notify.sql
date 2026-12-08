-- DM8：通知与提醒 —— 站内消息、提醒规则、通知通道。
--
-- 业务理由与字段口径与 mysql/030 完全一致，这里只写方言差异：
--   ① 自增：BIGINT IDENTITY(1,1)
--   ② 索引：独立 CREATE INDEX
--   ③ 注释：COMMENT ON
--   ④ 大文本：MEDIUMTEXT → CLOB
--   ⑤ 种子里的报文模板用 CHR(10) 拼换行，不用字面量换行（避免不同客户端
--      对「字符串内换行」的处理不一致）

CREATE TABLE zing_ccr_db_prod.job_notify_message (
    id           BIGINT IDENTITY(1,1) NOT NULL,
    msg_code     VARCHAR(64)  NOT NULL,
    receiver     VARCHAR(64)  NOT NULL,
    title        VARCHAR(200) NOT NULL,
    -- 正文用 CLOB，与 mysql/030 的 TEXT 对应。这里尤其不能用 VARCHAR：
    -- LENGTH_IN_CHAR=0 时 VARCHAR(n) 按字节算，中文占 3 字节，
    -- VARCHAR(2000) 只有 666 个汉字的容量；而这一列装的是模板渲染后的成品正文，
    -- 长度由模板决定。截断一条通知正文比换宽列危险得多 —— 收件人看到的是
    -- 被切掉一半的报文，且没有任何迹象表明它被切过。
    -- （VARCHAR 在其他列一律 ×3 是为了与 MySQL 保持同样的字符容量；
    --  这一列直接改大文本，因为它的长度本来就不该由表结构约束。）
    content      CLOB,
    level        VARCHAR(16)  DEFAULT 'INFO' NOT NULL,
    channel      VARCHAR(16)  DEFAULT 'SITE' NOT NULL,
    biz_type     VARCHAR(32),
    biz_code     VARCHAR(128),
    read_flag    CHAR(1)      DEFAULT '0' NOT NULL,
    read_time    TIMESTAMP,
    send_status  VARCHAR(16)  DEFAULT 'PENDING' NOT NULL,
    sent_time    TIMESTAMP,
    send_detail  VARCHAR(1000),
    tenant_id    VARCHAR(32),
    del_flag     CHAR(1)      DEFAULT '0' NOT NULL,
    del_by       VARCHAR(32),
    del_time     TIMESTAMP,
    create_by    VARCHAR(32),
    create_time  TIMESTAMP,
    update_by    VARCHAR(32),
    update_time  TIMESTAMP,
    sort_no      INT,
    status       VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_message_code UNIQUE (msg_code)
);

CREATE INDEX idx_job_notify_message_receiver
    ON zing_ccr_db_prod.job_notify_message (receiver, read_flag, create_time);
CREATE INDEX idx_job_notify_message_biz
    ON zing_ccr_db_prod.job_notify_message (biz_type, biz_code);

COMMENT ON TABLE zing_ccr_db_prod.job_notify_message
    IS '站内通知与投递记录（一行=一次渠道投递；短信演练也留痕）';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.msg_code    IS '消息编码，如 N-20261109-0001';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.receiver    IS '收件人登录名，引用 job_sys_user.username；不冗余显示名——改名后历史通知应跟着变';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.title       IS '通知标题，一句话说清发生了什么';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.content     IS '通知正文（CLOB；模板渲染后的成品，超长由应用侧截断并留痕），完整内容看关联对象';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.level       IS '级别：INFO 提示 / WARN 需关注 / URGENT 需立即处理';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.channel     IS '投递渠道：SITE 站内 / SMS 短信 / EMAIL 邮件 / HIS 集成平台；一行=一次投递，故同一条消息多渠道会有多行';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.biz_type    IS '业务类型：PACK 研究包 / ETL 抽取任务 / DATASET 数据集 / DQ 质量规则 / TOPIC 主题 / SYSTEM 系统';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.biz_code    IS '业务对象编码，点击通知可跳转定位；对象删除后仍保留原值';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.read_flag   IS '已读标志：0 未读 1 已读；仅站内渠道有意义，短信/邮件没有「已读」动作';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.read_time   IS '首次标记已读的时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.send_status IS '投递结果：PENDING 待发 / SENT 已发 / DRY_RUN 演练未真发 / FAILED 失败 / SKIPPED 渠道停用跳过';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.sent_time   IS '实际投递时间；演练模式也记，便于核对「什么时候渲染过」';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.send_detail IS '投递明细：网关返回码、失败原因或渲染后的报文摘要';

CREATE TABLE zing_ccr_db_prod.job_notify_rule (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    rule_code        VARCHAR(64)  NOT NULL,
    rule_name        VARCHAR(128) NOT NULL,
    event_type       VARCHAR(64)  NOT NULL,
    channel_codes    VARCHAR(64)  DEFAULT 'SITE' NOT NULL,
    receivers        VARCHAR(500),
    level            VARCHAR(16)  DEFAULT 'INFO' NOT NULL,
    title_template   VARCHAR(200),
    content_template VARCHAR(2000),
    dedup_minutes    INT          DEFAULT 0 NOT NULL,
    enabled          CHAR(1)      DEFAULT '1' NOT NULL,
    remark           VARCHAR(500),
    tenant_id        VARCHAR(32),
    del_flag         CHAR(1)      DEFAULT '0' NOT NULL,
    del_by           VARCHAR(32),
    del_time         TIMESTAMP,
    create_by        VARCHAR(32),
    create_time      TIMESTAMP,
    update_by        VARCHAR(32),
    update_time      TIMESTAMP,
    sort_no          INT,
    status           VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_rule_code UNIQUE (rule_code)
);

CREATE INDEX idx_job_notify_rule_event
    ON zing_ccr_db_prod.job_notify_rule (event_type, enabled);

COMMENT ON TABLE zing_ccr_db_prod.job_notify_rule
    IS '提醒规则（什么事件、通知谁、走哪个渠道、去重多久）';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.rule_code        IS '规则编码，如 RULE-PACK-DONE';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.rule_name        IS '规则名称，如「研究包出包完成通知课题负责人」';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.event_type       IS '事件类型：PACK_DONE/PACK_FAILED/ETL_FAILED/ETL_DONE/DQ_ALERT/DATASET_READY/TOPIC_ACHIEVEMENT/MEMBER_ADDED';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.channel_codes    IS '投递渠道，逗号分隔（SITE,SMS,EMAIL）；多渠各发一次，任一失败不影响其余';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.receivers        IS '接收人：@owner 对象负责人 / @members 课题成员 / @admins 管理员 / 具体登录名或手机号，逗号分隔';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.level            IS '通知级别：INFO/WARN/URGENT，与消息表同口径';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.title_template   IS '标题模板，支持 #变量#；变量由事件上下文提供';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.content_template IS '正文模板，支持 #变量#；短信模板里时间建议用 #time# 短格式，省字符';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.dedup_minutes    IS '去重窗口（分钟）：同一 biz_code 在窗口内只发一次；抽取任务重试时防止短信轰炸';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.enabled          IS '启用标志：1 启用 0 停用；停用后规则保留但不触发';

CREATE TABLE zing_ccr_db_prod.job_notify_channel (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    channel_code      VARCHAR(32)  NOT NULL,
    channel_name      VARCHAR(128) NOT NULL,
    channel_type      VARCHAR(16)  NOT NULL,
    provider          VARCHAR(32)  DEFAULT 'HTTP' NOT NULL,
    endpoint          VARCHAR(500),
    http_method       VARCHAR(8)   DEFAULT 'POST',
    content_type      VARCHAR(128),
    envelope_template CLOB,
    header_template   CLOB,
    body_template     CLOB,
    success_key       VARCHAR(128),
    credential        VARCHAR(200),
    timeout_ms        INT          DEFAULT 5000 NOT NULL,
    dry_run           CHAR(1)      DEFAULT '1' NOT NULL,
    enabled           CHAR(1)      DEFAULT '1' NOT NULL,
    remark            VARCHAR(1000),
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)      DEFAULT '0' NOT NULL,
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_channel_code UNIQUE (channel_code)
);

COMMENT ON TABLE zing_ccr_db_prod.job_notify_channel
    IS '通知通道（站内/短信/邮件；短信按医院集成平台报文模板配置，默认演练不外发）';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.channel_code      IS '通道编码，与 job_notify_message.channel 对应：SITE/SMS/EMAIL';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.channel_name      IS '通道名称，如「医院短信平台」「院内邮件」';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.channel_type      IS '通道类型：SITE 站内 / SMS 短信 / EMAIL 邮件';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.provider          IS '接入方式：INTEGRATION 医院集成平台 / HTTP 通用网关 / SMTP 邮件服务器';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.endpoint          IS '接口地址。集成平台填统一入口 URL；SMTP 填 host:port';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.http_method       IS 'HTTP 方法：POST / GET；SMTP 不使用';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.content_type      IS 'Content-Type，如 application/soap+xml;charset=utf-8 或 application/json';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.envelope_template IS '信封模板：把 msgHeader/msgBody 包成最终报文，支持 #msgHeader# / #msgBody# 占位；SOAP 1.1/1.2 或 JSON 网关都在这里改';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.header_template   IS 'msgHeader 模板：平台路由与凭证所在（serverName/serviceId/callOperator/hipToken 等），支持 #变量#';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.body_template     IS 'msgBody 模板：真正的短信内容字段（手机号、正文），支持 #变量#';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.success_key       IS '成功标识：响应体包含该字符串即判成功；留空按 HTTP 2xx 判定';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.credential        IS '凭证掩码（如 hip****9f2a）；真实值走部署目录 config/ 外挂文件，不入库——库会备份与导出';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.timeout_ms        IS '超时毫秒；短信网关通常 3–5 秒，超过即视为平台侧异常';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.dry_run           IS '演练标志：1 只渲染报文并记 DRY_RUN 不真发（默认）/ 0 真发；未配置就外发是最难解释的事故';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.enabled           IS '启用标志：1 启用 0 停用';

-- 字段注释（本批补齐）：DM8 里 -- 行注释不进 information_schema，
-- 现场查字段含义只认 COMMENT ON COLUMN。文案与 mysql 版逐字一致。
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.create_by IS '创建人（触发者；系统触发填 system）';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.status IS '状态';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.remark IS '备注：这条规则为什么这样配';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_rule.status IS '状态';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.remark IS '备注：现场联系人与平台版本说明';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_channel.status IS '状态';

-- 站内通道
-- 【种子为什么写成 INSERT ... SELECT ... WHERE NOT EXISTS】
-- 裸 INSERT 在「表已存在、种子已存在」的重跑下必然撞唯一键，建库整轮以 rc=1
-- 结束。而其余语句都已幂等（对象存在即跳过），只有种子会让「断了就重跑」在
-- 最后一步前功尽弃 —— 现场看到的是「关键表几乎全命中、只报一个唯一键冲突」，
-- 很难相信是种子那一行造成的（013 当年就是这样改的）。
-- 不用 INSERT IGNORE / ON DUPLICATE KEY UPDATE：那是 MySQL 专有写法
-- （DM8 实测报 -2007），两版脚本就无法保持同构了。
INSERT INTO zing_ccr_db_prod.job_notify_channel
    (channel_code, channel_name, channel_type, provider, timeout_ms, dry_run, enabled, remark, create_by, create_time, sort_no)
SELECT 'SITE', '站内通知', 'SITE', 'HTTP', 3000, '0', '1', '平台内置：直接写 job_notify_message，不依赖任何外部服务', 'system', CURRENT_TIMESTAMP, 10
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_channel WHERE channel_code = 'SITE');

-- 短信通道：预置集成平台 SOAP 1.2 报文骨架，默认演练
INSERT INTO zing_ccr_db_prod.job_notify_channel
    (channel_code, channel_name, channel_type, provider, endpoint, http_method, content_type, envelope_template, header_template, body_template, success_key, credential, timeout_ms, dry_run, enabled, remark, create_by, create_time, sort_no)
SELECT 'SMS', '医院短信平台', 'SMS', 'INTEGRATION', '', 'POST', 'application/soap+xml;charset=utf-8', '<?xml version="1.0" encoding="UTF-8"?>' || CHR(10)
        || '<soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" xmlns:zys="http://www.zysoft.com.cn/">' || CHR(10)
        || '  <soap:Header/>' || CHR(10)
        || '  <soap:Body>' || CHR(10)
        || '    <zys:CallInterface>' || CHR(10)
        || '      <zys:msgHeader><![CDATA[#msgHeader#]]></zys:msgHeader>' || CHR(10)
        || '      <zys:msgBody><![CDATA[#msgBody#]]></zys:msgBody>' || CHR(10)
        || '    </zys:CallInterface>' || CHR(10)
        || '  </soap:Body>' || CHR(10)
        || '</soap:Envelope>', '<msgHeader>' || CHR(10)
        || '  <serverName>sendMessagesToCenterPlatform</serverName>' || CHR(10)
        || '  <serviceId>sendMessagesToCenterPlatform</serviceId>' || CHR(10)
        || '  <callOperator>#operator#</callOperator>' || CHR(10)
        || '  <hipToken>#credential#</hipToken>' || CHR(10)
        || '  <visitorIp>#visitorIp#</visitorIp>' || CHR(10)
        || '  <senderCode>CCR</senderCode>' || CHR(10)
        || '  <receivedCode>MP</receivedCode>' || CHR(10)
        || '  <format>HL7V3</format>' || CHR(10)
        || '</msgHeader>', '<msgBody>' || CHR(10)
        || '  <mobile>#mobile#</mobile>' || CHR(10)
        || '  <content>#content#</content>' || CHR(10)
        || '  <sendTime>#time#</sendTime>' || CHR(10)
        || '</msgBody>', '0000', 'hip****0000', 5000, '1', '1', '预置的是集成平台 SOAP 1.2 报文骨架：现场只需改 endpoint、hipToken 与两个业务码（senderCode/receivedCode）。默认演练，不外发。', 'system', CURRENT_TIMESTAMP, 20
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_channel WHERE channel_code = 'SMS');

-- 邮件通道：默认停用
INSERT INTO zing_ccr_db_prod.job_notify_channel
    (channel_code, channel_name, channel_type, provider, endpoint, content_type, timeout_ms, dry_run, enabled, remark, create_by, create_time, sort_no)
SELECT 'EMAIL', '院内邮件', 'EMAIL', 'SMTP', '', 'text/plain;charset=utf-8', 10000, '1', '0', '院内 SMTP 中继。默认停用：多数站点只需站内通知，邮件在需要外发时再配置', 'system', CURRENT_TIMESTAMP, 30
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_channel WHERE channel_code = 'EMAIL');

-- 提醒规则
INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-PACK-DONE', '研究包出包完成', 'PACK_DONE', 'SITE', '@owner,@members', 'INFO', '研究包出包完成：#projectName#', '课题 #projectCode# 的研究包已生成（#packCode#），共 #fileCount# 个文件。#time#', 0, '1', '出包是长任务，完成即通知，避免用户反复刷新页面', 'system', CURRENT_TIMESTAMP, 10
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-PACK-DONE');

INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-ETL-FAILED', '抽取任务失败', 'ETL_FAILED', 'SITE,SMS', '@admins', 'URGENT', '抽取任务失败：#taskName#', '任务 #taskCode# 批次 #batchNo# 失败：#errorMsg#。请到 ETL 任务页查看并补跑。#time#', 30, '1', '失败会每分钟重试并重复触发，故设 30 分钟去重；短信只对管理员', 'system', CURRENT_TIMESTAMP, 20
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-ETL-FAILED');

INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-DQ-ALERT', '数据质量告警', 'DQ_ALERT', 'SITE', '@admins', 'WARN', '质量规则告警：#ruleName#', '规则 #ruleCode# 命中 #hitCount# 行，超出阈值 #threshold#。检查时段：#time#。', 60, '1', '质量告警按小时聚合，避免同一规则整天刷屏。receivers 只能配 @admins：DqRunner.emitAlert 的 ctx 只有 bizType/bizCode/actor，是全局质控扫描，没有 projectCode——原先配 @owner 会永远解析为空、unroutable++、一条都发不出去（与 RULE-PACK-FAILED 同一个坑，2026-12-08 修正）', 'system', CURRENT_TIMESTAMP, 30
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-DQ-ALERT');

INSERT INTO zing_ccr_db_prod.job_notify_rule
    (rule_code, rule_name, event_type, channel_codes, receivers, level, title_template, content_template, dedup_minutes, enabled, remark, create_by, create_time, sort_no)
SELECT 'RULE-DATASET-READY', '数据集就绪', 'DATASET_READY', 'SITE', '@members', 'INFO', '数据集已就绪：#datasetName#', '数据集 #datasetCode# 构建完成，共 #rowCount# 行。可在数据集页预览或直接出基线表。#time#', 0, '1', '课题成员都要知道数据可用，否则会重复构建', 'system', CURRENT_TIMESTAMP, 40
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_rule WHERE rule_code = 'RULE-DATASET-READY');

-- 一条真实的系统通知（不是示例数据）
INSERT INTO zing_ccr_db_prod.job_notify_message
    (msg_code, receiver, title, content, level, channel, biz_type, read_flag, send_status, sent_time, send_detail, create_by, create_time)
SELECT 'N-20261109-0001', 'admin', '通知中心已启用', '这里汇总研究包、抽取任务、数据质量与数据集四类提醒。点「提醒规则」可改「什么事件通知谁」，点「通知通道」可配短信平台。短信通道默认处于演练模式，不会真正外发。', 'INFO', 'SITE', 'SYSTEM', '0', 'SENT', CURRENT_TIMESTAMP, '站内直投', 'system', CURRENT_TIMESTAMP
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_message WHERE msg_code = 'N-20261109-0001');
