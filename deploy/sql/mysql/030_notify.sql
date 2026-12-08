-- 030：通知与提醒 —— 站内消息、提醒规则、通知通道（含医院短信平台）。
--
-- 【为什么需要三张表】
--   ① job_notify_message  站内消息本体（收件人、标题、正文、已读、发送结果）；
--   ② job_notify_rule     什么事件、通知谁、走哪个渠道、去重多久；
--   ③ job_notify_channel  渠道怎么发（站内直接落库；短信走医院集成平台；
--                          邮件走 SMTP）。三者分开是因为它们的变更节奏完全不同：
--                          消息天天增，规则按月改，通道地址一年动一次。
--
-- 【短信通道为什么要存报文模板，而不是只存一个 URL】
-- 参考本院既有系统（ClinSage）的实测结论：医院短信不是「POST 一个手机号+内容」
-- 那么简单，而是走集成平台统一入口 —— 一个 SOAP WebService，业务靠 serverName
-- 路由，短信内容包在 msgBody 里，外层还有一层信封与 msgHeader。
-- 各院平台版本不同（SOAP 1.1 / SOAP 1.2 / 纯 JSON 网关都有），
-- 因此信封、msgHeader、msgBody 三段都做成可配置模板，现场改模板即可联调，
-- 不必改代码发版。占位符统一为 #变量名#（与 ClinSage 的 MSGPUSH_* 同一套约定）。
--
-- 【为什么 dry_run 默认是 1】
-- 未配置就往外发短信是现场最难解释的事故：患者家属手机上突然出现一条
-- 「【重症科研平台】数据集 DS-001 已就绪」。默认演练（只渲染报文、只落日志，
-- 不真正发出），由管理员在确认号码与模板后手动关闭演练。
-- 短信按条计费，默认关闭另一层含义是：不会因为有人打开页面就产生费用。
--
-- 【为什么通知不直接复用操作审计】
-- job_audit_log 记的是「谁做了什么」，面向合规追溯，收件人是审计者；
-- 通知记的是「该告诉谁什么」，面向协作，收件人是执行者。
-- 同一次出包会同时产生一条审计与若干条通知，两者不能合并。

-- ---------- 站内通知 ----------
CREATE TABLE zing_ccr_db_prod.job_notify_message (
    id           BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    msg_code     VARCHAR(64)  NOT NULL COMMENT '消息编码，如 N-20261109-0001',
    -- 收件人登录名。不存 display_name：改了显示名，历史通知应跟着变
    receiver     VARCHAR(64)  NOT NULL COMMENT '收件人登录名，引用 job_sys_user.username；不冗余显示名——改名后历史通知应跟着变',
    title        VARCHAR(200) NOT NULL COMMENT '通知标题，一句话说清发生了什么',
    -- 正文用 TEXT 而不是 VARCHAR(2000)：这一列装的是「模板渲染后的成品正文」，
    -- 长度由规则模板决定，不由本表决定。MULTI-CHANNEL 聚合类模板
    -- （把多渠道渲染结果拼成一段）可能一次超过 2000 字符，而截断一条通知正文
    -- 比「换个更宽的列」危险得多：收件人看到的是被切掉一半的报文，
    -- 却没有迹象表明它被切过。应用侧仍保留 2000 字符的防御上限
    -- （NotifyEngine.insertRow 的 clip），那是「不该发这么长的通知」，
    -- 与列宽是两件事：前者是可观测的降级，后者是静默失败。
    content      TEXT COMMENT '通知正文（模板渲染后的成品；超长由应用侧截断并留痕），完整内容看关联对象',
    level        VARCHAR(16)  DEFAULT 'INFO' NOT NULL COMMENT '级别：INFO 提示 / WARN 需关注 / URGENT 需立即处理',
    -- 渠道：SITE 站内信 / SMS 短信 / EMAIL 邮件 / HIS 集成平台。
    -- 一条通知可以多渠道，但本表一行对应一个渠道的一次投递，
    -- 这样「站内已读、短信未发」能分别记录，不会互相覆盖
    channel      VARCHAR(16)  DEFAULT 'SITE' NOT NULL COMMENT '投递渠道：SITE 站内 / SMS 短信 / EMAIL 邮件 / HIS 集成平台；一行=一次投递，故同一条消息多渠道会有多行',
    biz_type     VARCHAR(32)  COMMENT '业务类型：PACK 研究包 / ETL 抽取任务 / DATASET 数据集 / DQ 质量规则 / TOPIC 主题 / SYSTEM 系统',
    biz_code     VARCHAR(128) COMMENT '业务对象编码，点击通知可跳转定位；对象删除后仍保留原值',
    -- 读标志只对站内渠道有意义：短信与邮件没有「已读」这个动作，
    -- 故不能把 read_flag 当成「用户看到了」的通用证据
    read_flag    CHAR(1)      DEFAULT '0' NOT NULL COMMENT '已读标志：0 未读 1 已读；仅站内渠道有意义，短信/邮件没有「已读」动作',
    read_time    TIMESTAMP    NULL COMMENT '首次标记已读的时间',
    -- 发送结果：PENDING 待发 / SENT 已发 / DRY_RUN 演练（只渲染未发出）
    --           / FAILED 失败 / SKIPPED 渠道停用跳过
    send_status  VARCHAR(16)  DEFAULT 'PENDING' NOT NULL COMMENT '投递结果：PENDING 待发 / SENT 已发 / DRY_RUN 演练未真发 / FAILED 失败 / SKIPPED 渠道停用跳过',
    sent_time    TIMESTAMP    NULL COMMENT '实际投递时间；演练模式也记，便于核对「什么时候渲染过」',
    send_detail  VARCHAR(1000) COMMENT '投递明细：网关返回码、失败原因或渲染后的报文摘要',
    tenant_id    VARCHAR(32)  COMMENT '租户标识',
    del_flag     CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by       VARCHAR(32)  COMMENT '删除人',
    del_time     TIMESTAMP    NULL COMMENT '删除时间',
    create_by    VARCHAR(32)  COMMENT '创建人（触发者；系统触发填 system）',
    create_time  TIMESTAMP    NULL COMMENT '创建时间',
    update_by    VARCHAR(32)  COMMENT '更新人',
    update_time  TIMESTAMP    NULL COMMENT '更新时间',
    sort_no      INT          COMMENT '排序号',
    status       VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_message_code UNIQUE (msg_code),
    -- 未读数角标与「我的通知」列表都按 (收件人, 未读) 取
    KEY idx_job_notify_message_receiver (receiver, read_flag, create_time),
    KEY idx_job_notify_message_biz (biz_type, biz_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='站内通知与投递记录（一行=一次渠道投递；短信演练也留痕）';

-- ---------- 提醒规则 ----------
CREATE TABLE zing_ccr_db_prod.job_notify_rule (
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    rule_code      VARCHAR(64)  NOT NULL COMMENT '规则编码，如 RULE-PACK-DONE',
    rule_name      VARCHAR(128) NOT NULL COMMENT '规则名称，如「研究包出包完成通知课题负责人」',
    -- 事件类型：PACK_DONE 出包完成 / PACK_FAILED 出包失败 / ETL_FAILED 抽取失败
    --          / ETL_DONE 抽取完成 / DQ_ALERT 质量告警 / DATASET_READY 数据集就绪
    --          / TOPIC_ACHIEVEMENT 成果登记 / MEMBER_ADDED 新增成员
    event_type     VARCHAR(64)  NOT NULL COMMENT '事件类型：PACK_DONE/PACK_FAILED/ETL_FAILED/ETL_DONE/DQ_ALERT/DATASET_READY/TOPIC_ACHIEVEMENT/MEMBER_ADDED',
    -- 渠道可多个，逗号分隔（如 SITE,SMS）。同时配多个渠道时按顺序各发一次，
    -- 任一渠道失败不影响其余渠道 —— 站内信必须送达，短信只是加速
    channel_codes  VARCHAR(64)  DEFAULT 'SITE' NOT NULL COMMENT '投递渠道，逗号分隔（SITE,SMS,EMAIL）；多渠各发一次，任一失败不影响其余',
    -- 接收人：@owner 表示业务对象负责人，@members 表示课题全部成员，
    -- 其余按登录名或手机号原样解释。用 @ 前缀而不是另建关联表，
    -- 是因为「发给谁」本身就是一句话就能说清的事，不必建模
    receivers      VARCHAR(500) COMMENT '接收人：@owner 对象负责人 / @members 课题成员 / @admins 管理员 / 具体登录名或手机号，逗号分隔',
    level          VARCHAR(16)  DEFAULT 'INFO' NOT NULL COMMENT '通知级别：INFO/WARN/URGENT，与消息表同口径',
    title_template VARCHAR(200) COMMENT '标题模板，支持 #变量#；变量由事件上下文提供',
    content_template VARCHAR(2000) COMMENT '正文模板，支持 #变量#；短信模板里时间建议用 #time# 短格式，省字符',
    -- 去重窗口（分钟）：同一事件对象在窗口内重复触发只发一次。
    -- 抽取任务失败会每分钟重试并每次触发，没有去重就是短信轰炸
    dedup_minutes  INT          DEFAULT 0 NOT NULL COMMENT '去重窗口（分钟）：同一 biz_code 在窗口内只发一次；抽取任务重试时防止短信轰炸',
    enabled        CHAR(1)      DEFAULT '1' NOT NULL COMMENT '启用标志：1 启用 0 停用；停用后规则保留但不触发',
    remark         VARCHAR(500) COMMENT '备注：这条规则为什么这样配',
    tenant_id      VARCHAR(32)  COMMENT '租户标识',
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by         VARCHAR(32)  COMMENT '删除人',
    del_time       TIMESTAMP    NULL COMMENT '删除时间',
    create_by      VARCHAR(32)  COMMENT '创建人',
    create_time    TIMESTAMP    NULL COMMENT '创建时间',
    update_by      VARCHAR(32)  COMMENT '更新人',
    update_time    TIMESTAMP    NULL COMMENT '更新时间',
    sort_no        INT          COMMENT '排序号',
    status         VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_rule_code UNIQUE (rule_code),
    KEY idx_job_notify_rule_event (event_type, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='提醒规则（什么事件、通知谁、走哪个渠道、去重多久）';

-- ---------- 通知通道 ----------
CREATE TABLE zing_ccr_db_prod.job_notify_channel (
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    channel_code   VARCHAR(32)  NOT NULL COMMENT '通道编码，与 job_notify_message.channel 对应：SITE/SMS/EMAIL',
    channel_name   VARCHAR(128) NOT NULL COMMENT '通道名称，如「医院短信平台」「院内邮件」',
    channel_type   VARCHAR(16)  NOT NULL COMMENT '通道类型：SITE 站内 / SMS 短信 / EMAIL 邮件',
    -- 服务商/接入方式：INTEGRATION 集成平台 / HTTP 通用 HTTP 网关 / SMTP 邮件服务器
    provider       VARCHAR(32)  DEFAULT 'HTTP' NOT NULL COMMENT '接入方式：INTEGRATION 医院集成平台 / HTTP 通用网关 / SMTP 邮件服务器',
    endpoint       VARCHAR(500) COMMENT '接口地址。集成平台填统一入口 URL（如 http://10.x.x.x:8080/webservice）；SMTP 填 host:port',
    http_method    VARCHAR(8)   DEFAULT 'POST' COMMENT 'HTTP 方法：POST / GET；SMTP 不使用',
    content_type   VARCHAR(128) COMMENT 'Content-Type，如 application/soap+xml;charset=utf-8 或 application/json',
    -- 三段模板：信封包住两个片段，片段里再用 #变量# 渲染。
    -- 顺序不能反（先嵌片段再渲染变量会把片段里的 #xx# 当待替换变量二次处理）
    envelope_template MEDIUMTEXT COMMENT '信封模板：把 msgHeader/msgBody 包成最终报文，支持 #msgHeader# / #msgBody# 占位；SOAP 1.1/1.2 或 JSON 网关都在这里改',
    header_template   MEDIUMTEXT COMMENT 'msgHeader 模板：平台路由与凭证所在（serverName/serviceId/callOperator/hipToken 等），支持 #变量#',
    body_template     MEDIUMTEXT COMMENT 'msgBody 模板：真正的短信内容字段（手机号、正文），支持 #变量#',
    success_key    VARCHAR(128) COMMENT '成功标识：响应体包含该字符串即判成功；留空按 HTTP 2xx 判定',
    -- 凭证：只存掩码后的值（如 hip****9f2a）。真实凭证由部署目录下的
    -- config/ 外挂文件提供，不入库 —— 库会备份、会被导出，凭证明文入库等于外泄
    credential     VARCHAR(200) COMMENT '凭证掩码（如 hip****9f2a）；真实值走部署目录 config/ 外挂文件，不入库——库会备份与导出',
    timeout_ms     INT          DEFAULT 5000 NOT NULL COMMENT '超时毫秒；短信网关通常 3–5 秒，超过即视为平台侧异常',
    -- 演练开关：1 = 只渲染报文并记 DRY_RUN，不真正发出
    dry_run        CHAR(1)      DEFAULT '1' NOT NULL COMMENT '演练标志：1 只渲染报文并记 DRY_RUN 不真发（默认）/ 0 真发；未配置就外发是最难解释的事故',
    enabled        CHAR(1)      DEFAULT '1' NOT NULL COMMENT '启用标志：1 启用 0 停用',
    remark         VARCHAR(1000) COMMENT '备注：现场联系人与平台版本说明',
    tenant_id      VARCHAR(32)  COMMENT '租户标识',
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by         VARCHAR(32)  COMMENT '删除人',
    del_time       TIMESTAMP    NULL COMMENT '删除时间',
    create_by      VARCHAR(32)  COMMENT '创建人',
    create_time    TIMESTAMP    NULL COMMENT '创建时间',
    update_by      VARCHAR(32)  COMMENT '更新人',
    update_time    TIMESTAMP    NULL COMMENT '更新时间',
    sort_no        INT          COMMENT '排序号',
    status         VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_notify_channel_code UNIQUE (channel_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='通知通道（站内/短信/邮件；短信按医院集成平台报文模板配置，默认演练不外发）';

-- ---------- 初始配置 ----------
-- 站内通道：平台自带的投递方式，无外部依赖，默认启用
-- 【种子为什么写成 INSERT ... SELECT ... WHERE NOT EXISTS】
-- 裸 INSERT 在「表已存在、种子已存在」的重跑下必然撞唯一键，建库整轮以 rc=1
-- 结束。而其余语句都已幂等（对象存在即跳过），只有种子会让「断了就重跑」在
-- 最后一步前功尽弃 —— 现场看到的是「关键表几乎全命中、只报一个唯一键冲突」，
-- 很难相信是种子那一行造成的（013 当年就是这样改的）。
-- 不用 INSERT IGNORE / ON DUPLICATE KEY UPDATE：那是 MySQL 专有写法
-- （DM8 实测报 -2007），两版脚本就无法保持同构了。
INSERT INTO zing_ccr_db_prod.job_notify_channel
    (channel_code, channel_name, channel_type, provider, endpoint, http_method, content_type, success_key, timeout_ms, dry_run, enabled, remark, create_by, create_time, sort_no)
SELECT 'SITE', '站内通知', 'SITE', 'HTTP', NULL, NULL, NULL, NULL, 3000, '0', '1', '平台内置：直接写 job_notify_message，不依赖任何外部服务', 'system', CURRENT_TIMESTAMP, 10
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_channel WHERE channel_code = 'SITE');

-- 短信通道：按集成平台 WebService 预置好信封与两段模板，现场改地址与凭证即可联调。
-- 默认 dry_run='1'（演练），确认号码与文案后再关。
INSERT INTO zing_ccr_db_prod.job_notify_channel
    (channel_code, channel_name, channel_type, provider, endpoint, http_method, content_type, envelope_template, header_template, body_template, success_key, credential, timeout_ms, dry_run, enabled, remark, create_by, create_time, sort_no)
SELECT 'SMS', '医院短信平台', 'SMS', 'INTEGRATION', '', 'POST', 'application/soap+xml;charset=utf-8', '<?xml version="1.0" encoding="UTF-8"?>\n<soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" xmlns:zys="http://www.zysoft.com.cn/">\n  <soap:Header/>\n  <soap:Body>\n    <zys:CallInterface>\n      <zys:msgHeader><![CDATA[#msgHeader#]]></zys:msgHeader>\n      <zys:msgBody><![CDATA[#msgBody#]]></zys:msgBody>\n    </zys:CallInterface>\n  </soap:Body>\n</soap:Envelope>', '<msgHeader>\n  <serverName>sendMessagesToCenterPlatform</serverName>\n  <serviceId>sendMessagesToCenterPlatform</serviceId>\n  <callOperator>#operator#</callOperator>\n  <hipToken>#credential#</hipToken>\n  <visitorIp>#visitorIp#</visitorIp>\n  <senderCode>CCR</senderCode>\n  <receivedCode>MP</receivedCode>\n  <format>HL7V3</format>\n</msgHeader>', '<msgBody>\n  <mobile>#mobile#</mobile>\n  <content>#content#</content>\n  <sendTime>#time#</sendTime>\n</msgBody>', '0000', 'hip****0000', 5000, '1', '1', '预置的是集成平台 SOAP 1.2 报文骨架：现场只需改 endpoint、hipToken 与两个业务码（senderCode/receivedCode）。默认演练，不外发。', 'system', CURRENT_TIMESTAMP, 20
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_channel WHERE channel_code = 'SMS');

-- 邮件通道：多数院内环境不发外网邮件，先停用，需要时再开
INSERT INTO zing_ccr_db_prod.job_notify_channel
    (channel_code, channel_name, channel_type, provider, endpoint, http_method, content_type, success_key, timeout_ms, dry_run, enabled, remark, create_by, create_time, sort_no)
SELECT 'EMAIL', '院内邮件', 'EMAIL', 'SMTP', '', NULL, 'text/plain;charset=utf-8', NULL, 10000, '1', '0', '院内 SMTP 中继。默认停用：多数站点只需站内通知，邮件在需要外发时再配置', 'system', CURRENT_TIMESTAMP, 30
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_channel WHERE channel_code = 'EMAIL');

-- 提醒规则：只种四条最常见的，其余由现场按需加。
-- 接收人用 @owner / @admins 这类占位，避免把某个人写死在规则里。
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

-- 一条真实的系统通知（不是示例数据）：告诉第一个打开通知页的人这里是干什么的
INSERT INTO zing_ccr_db_prod.job_notify_message
    (msg_code, receiver, title, content, level, channel, biz_type, biz_code, read_flag, send_status, sent_time, send_detail, create_by, create_time)
SELECT 'N-20261109-0001', 'admin', '通知中心已启用', '这里汇总研究包、抽取任务、数据质量与数据集四类提醒。点「提醒规则」可改「什么事件通知谁」，点「通知通道」可配短信平台。短信通道默认处于演练模式，不会真正外发。', 'INFO', 'SITE', 'SYSTEM', NULL, '0', 'SENT', CURRENT_TIMESTAMP, '站内直投', 'system', CURRENT_TIMESTAMP
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_notify_message WHERE msg_code = 'N-20261109-0001');
