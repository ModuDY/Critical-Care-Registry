-- DM8：科研主题管理 —— 主题树、标签、主题↔课题关联、成果。
--
-- 业务理由与字段口径与 mysql/028 完全一致，这里只写方言差异，避免两份注释各自漂移：
--   ① 自增：BIGINT IDENTITY(1,1)
--   ② 索引：DESC 建表尾部的 KEY 改为独立 CREATE INDEX
--   ③ 注释：COMMENT ON，不是建表尾部的 COMMENT='...'
--   ④ 表选项：无 ENGINE/CHARSET

CREATE TABLE zing_ccr_db_prod.research_topic (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    topic_code     VARCHAR(64)  NOT NULL,
    topic_name     VARCHAR(128) NOT NULL,
    parent_code    VARCHAR(64),
    topic_level    INT          DEFAULT 1 NOT NULL,
    topic_path     VARCHAR(512),
    topic_desc     VARCHAR(1000),
    research_field VARCHAR(64),
    owner_username VARCHAR(64),
    start_year     INT,
    status         VARCHAR(16)  DEFAULT 'ACTIVE' NOT NULL,
    tenant_id      VARCHAR(32),
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL,
    del_by         VARCHAR(32),
    del_time       TIMESTAMP,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP,
    sort_no        INT,
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_code UNIQUE (topic_code)
);

CREATE INDEX idx_research_topic_parent ON zing_ccr_db_prod.research_topic (parent_code, sort_no);
CREATE INDEX idx_research_topic_path   ON zing_ccr_db_prod.research_topic (topic_path);

COMMENT ON TABLE zing_ccr_db_prod.research_topic
    IS '科研主题（树形分类；主题是课题上一层的组织单元，承载跨课题聚合与成果）';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.id             IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.topic_code     IS '主题编码，如 T-20261109-001；对外引用一律用它，自增 id 会随重装变化';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.topic_name     IS '主题名称，如「脓毒症早期识别」';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.parent_code    IS '父主题编码；NULL 为根节点。不建外键——主题软删后编码可复用';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.topic_level    IS '层级：1 一级方向 / 2 二级主题 / 3 三级子主题；冗余存以免列表渲染时回溯祖先';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.topic_path     IS '物化路径，如 /T01/T0102/；首尾带斜杠，取子孙用 LIKE ''/T01/%''';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.topic_desc     IS '主题说明：研究问题、拟解决什么、边界在哪';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.research_field IS '研究方向：脓毒症/ARDS/AKI/ECMO/机械通气/营养等';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.owner_username IS '主题负责人登录名，引用 job_sys_user.username';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.start_year     IS '起始年份，用于「在研/已结题」的粗判与时间轴展示';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.status         IS '状态：ACTIVE 在研 / ARCHIVED 已归档（归档后仍可查，但不计入在研统计）';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.tenant_id      IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.del_flag       IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.sort_no        IS '同级排序号，小的在前';

CREATE TABLE zing_ccr_db_prod.research_topic_tag (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    tag_code    VARCHAR(64)  NOT NULL,
    tag_name    VARCHAR(64)  NOT NULL,
    tag_color   VARCHAR(16)  DEFAULT 'gray' NOT NULL,
    tag_desc    VARCHAR(500),
    status      VARCHAR(16)  DEFAULT 'ACTIVE' NOT NULL,
    tenant_id   VARCHAR(32),
    del_flag    CHAR(1)      DEFAULT '0' NOT NULL,
    del_by      VARCHAR(32),
    del_time    TIMESTAMP,
    create_by   VARCHAR(32),
    create_time TIMESTAMP,
    update_by   VARCHAR(32),
    update_time TIMESTAMP,
    sort_no     INT,
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_tag_code UNIQUE (tag_code),
    CONSTRAINT uq_research_topic_tag_name UNIQUE (tag_name)
);

COMMENT ON TABLE zing_ccr_db_prod.research_topic_tag
    IS '主题标签字典（感染/AI 预测/多中心等；标签名唯一，避免同义标签各建一个）';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.tag_code  IS '标签编码，如 TAG-SEPSIS';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.tag_name  IS '标签名称，如「感染」「AI 预测」「多中心」';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.tag_color IS '展示色枚举：blue/teal/green/amber/red/gray；不存色值，换配色不改数据';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.tag_desc  IS '标签含义说明：这个词在本平台指什么';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.status    IS '状态：ACTIVE 启用 / DISABLED 停用';

CREATE TABLE zing_ccr_db_prod.research_topic_tag_rel (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    topic_code  VARCHAR(64) NOT NULL,
    tag_code    VARCHAR(64) NOT NULL,
    tenant_id   VARCHAR(32),
    del_flag    CHAR(1)     DEFAULT '0' NOT NULL,
    del_by      VARCHAR(32),
    del_time    TIMESTAMP,
    create_by   VARCHAR(32),
    create_time TIMESTAMP,
    update_by   VARCHAR(32),
    update_time TIMESTAMP,
    sort_no     INT,
    status      VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_tag_rel UNIQUE (topic_code, tag_code)
);

CREATE INDEX idx_research_topic_tag_rel_tag
    ON zing_ccr_db_prod.research_topic_tag_rel (tag_code);

COMMENT ON TABLE zing_ccr_db_prod.research_topic_tag_rel
    IS '主题与标签的多对多关联（一个主题可同时是「感染」与「AI 预测」）';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.topic_code IS '主题编码，引用 research_topic.topic_code';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.tag_code   IS '标签编码，引用 research_topic_tag.tag_code';

CREATE TABLE zing_ccr_db_prod.research_topic_project (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    topic_code    VARCHAR(64) NOT NULL,
    project_code  VARCHAR(64) NOT NULL,
    relation_type VARCHAR(16) DEFAULT 'CORE' NOT NULL,
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)     DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP,
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_project UNIQUE (topic_code, project_code)
);

CREATE INDEX idx_research_topic_project_prj
    ON zing_ccr_db_prod.research_topic_project (project_code);

COMMENT ON TABLE zing_ccr_db_prod.research_topic_project
    IS '主题与课题的多对多关联（跨项目聚合的唯一依据）';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.topic_code    IS '主题编码，引用 research_topic.topic_code';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.project_code  IS '课题编码，引用 research_project.project_code';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.relation_type IS '关系：CORE 主课题 / RELATED 相关 / DERIVED 派生；决定聚合口径';

CREATE TABLE zing_ccr_db_prod.research_topic_achievement (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    achieve_code  VARCHAR(64)  NOT NULL,
    topic_code    VARCHAR(64)  NOT NULL,
    achieve_type  VARCHAR(16)  DEFAULT 'PAPER' NOT NULL,
    title         VARCHAR(300) NOT NULL,
    authors       VARCHAR(500),
    journal       VARCHAR(200),
    publish_date  DATE,
    doi           VARCHAR(200),
    impact_factor DECIMAL(6,3),
    note          VARCHAR(1000),
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP,
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_achievement_code UNIQUE (achieve_code)
);

CREATE INDEX idx_research_topic_achievement_topic
    ON zing_ccr_db_prod.research_topic_achievement (topic_code, achieve_type);

COMMENT ON TABLE zing_ccr_db_prod.research_topic_achievement
    IS '主题成果（论文/专利/获奖/数据集/报告；挂主题不挂课题，因一篇论文常支撑多个课题）';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.achieve_code  IS '成果编码，如 A-20261109-001';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.topic_code    IS '所属主题编码；成果挂主题而非课题——一篇论文常同时支撑两个课题';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.achieve_type  IS '类型：PAPER 论文 / PATENT 专利 / AWARD 获奖 / DATASET 数据集 / REPORT 报告 / GUIDELINE 指南共识';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.title         IS '成果标题（论文题名、专利名称、奖项名称）';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.authors       IS '作者/发明人，按署名顺序';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.journal       IS '期刊或授予单位；专利填受理局，获奖填颁奖机构';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.publish_date  IS '发表日期 / 授权日 / 获奖日';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.doi           IS 'DOI 或专利号、证书编号';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.impact_factor IS '影响因子（论文类）；其他类型留空，不要填 0';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.note          IS '备注：卷期页、分区、他引次数等';

-- 字段注释（本批补齐）：DM8 里 -- 行注释不进 information_schema，
-- 现场查字段含义只认 COMMENT ON COLUMN。文案与 mysql 版逐字一致。
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_tag_rel.status IS '状态';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_project.status IS '状态';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_achievement.status IS '状态';

-- 初始数据：一棵最小的树 + 一组常用标签。理由同 mysql 版：
-- 不种示例课题关联与示例成果，避免被当成真实数据展示。
-- 【种子为什么写成 INSERT ... SELECT ... WHERE NOT EXISTS】
-- 裸 INSERT 在「表已存在、种子已存在」的重跑下必然撞唯一键，建库整轮以 rc=1
-- 结束。而其余语句都已幂等（对象存在即跳过），只有种子会让「断了就重跑」在
-- 最后一步前功尽弃 —— 现场看到的是「关键表几乎全命中、只报一个唯一键冲突」，
-- 很难相信是种子那一行造成的（013 当年就是这样改的）。
-- 不用 INSERT IGNORE / ON DUPLICATE KEY UPDATE：那是 MySQL 专有写法
-- （DM8 实测报 -2007），两版脚本就无法保持同构了。
INSERT INTO zing_ccr_db_prod.research_topic
    (topic_code, topic_name, parent_code, topic_level, topic_path, topic_desc, research_field, owner_username, start_year, status, create_by, create_time, sort_no)
SELECT 'T-20261109-001', '脓毒症与感染性休克', NULL, 1, '/T-20261109-001/', '围绕脓毒症早期识别、集束化治疗依从性与预后分层的系列研究。', '脓毒症', 'admin', 2026, 'ACTIVE', 'system', CURRENT_TIMESTAMP, 10
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code = 'T-20261109-001');
INSERT INTO zing_ccr_db_prod.research_topic
    (topic_code, topic_name, parent_code, topic_level, topic_path, topic_desc, research_field, owner_username, start_year, status, create_by, create_time, sort_no)
SELECT 'T-20261109-002', '呼吸支持与机械通气', NULL, 1, '/T-20261109-002/', 'ARDS 通气策略、俯卧位治疗时长与撤机失败的预测。', '机械通气', 'admin', 2026, 'ACTIVE', 'system', CURRENT_TIMESTAMP, 20
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code = 'T-20261109-002');
INSERT INTO zing_ccr_db_prod.research_topic
    (topic_code, topic_name, parent_code, topic_level, topic_path, topic_desc, research_field, owner_username, start_year, status, create_by, create_time, sort_no)
SELECT 'T-20261109-003', '器官功能与评分体系', NULL, 1, '/T-20261109-003/', 'SOFA/APACHE II 的本地化校准、动态轨迹与预后价值。', '器官功能', 'admin', 2026, 'ACTIVE', 'system', CURRENT_TIMESTAMP, 30
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic WHERE topic_code = 'T-20261109-003');

INSERT INTO zing_ccr_db_prod.research_topic_tag
    (tag_code, tag_name, tag_color, tag_desc, status, create_by, create_time, sort_no)
SELECT 'TAG-SEPSIS', '感染', 'red', '以感染/脓毒症为核心暴露或结局', 'ACTIVE', 'system', CURRENT_TIMESTAMP, 10
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_tag WHERE tag_code = 'TAG-SEPSIS');
INSERT INTO zing_ccr_db_prod.research_topic_tag
    (tag_code, tag_name, tag_color, tag_desc, status, create_by, create_time, sort_no)
SELECT 'TAG-AI', 'AI 预测', 'teal', '含机器学习或统计预测模型', 'ACTIVE', 'system', CURRENT_TIMESTAMP, 20
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_tag WHERE tag_code = 'TAG-AI');
INSERT INTO zing_ccr_db_prod.research_topic_tag
    (tag_code, tag_name, tag_color, tag_desc, status, create_by, create_time, sort_no)
SELECT 'TAG-MULTI', '多中心', 'blue', '跨院区、跨机构数据', 'ACTIVE', 'system', CURRENT_TIMESTAMP, 30
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_tag WHERE tag_code = 'TAG-MULTI');
INSERT INTO zing_ccr_db_prod.research_topic_tag
    (tag_code, tag_name, tag_color, tag_desc, status, create_by, create_time, sort_no)
SELECT 'TAG-COHORT', '队列研究', 'green', '以随访与时间事件分析为主', 'ACTIVE', 'system', CURRENT_TIMESTAMP, 40
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_tag WHERE tag_code = 'TAG-COHORT');
INSERT INTO zing_ccr_db_prod.research_topic_tag
    (tag_code, tag_name, tag_color, tag_desc, status, create_by, create_time, sort_no)
SELECT 'TAG-RCT', '干预研究', 'amber', '含前瞻性干预或类实验设计', 'ACTIVE', 'system', CURRENT_TIMESTAMP, 50
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_topic_tag WHERE tag_code = 'TAG-RCT');
