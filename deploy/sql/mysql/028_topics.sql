-- 028：科研主题管理 —— 主题树、标签、主题与课题的关联、成果登记。
--
-- 【为什么需要这一层】
-- 平台此前只有「课题」（research_project）这一级容器：一个课题一份数据、
-- 一份研究包。但临床研究的真实组织方式是主题式的 —— 「脓毒症早期识别」
-- 下面挂着 3 个课题、5 篇论文、2 项专利，而且会跨科室、跨年份延续。
-- 没有主题层，验收要求的「树形分类 / 标签 / 跨项目聚合 / 成果展示」
-- 四件事都无处落：课题表装不下「主题」，更装不下论文与专利。
--
-- 【为什么是五张表而不是一张表加几个字段】
--   ① research_topic            主题本体，靠 parent_code 自引用成树；
--   ② research_topic_tag        标签字典（颜色、含义），独立维护才能「改一处全站变」；
--   ③ research_topic_tag_rel    主题↔标签多对多 —— 一个主题既是「感染」又是「AI 预测」；
--   ④ research_topic_project    主题↔课题多对多 —— 跨项目聚合的唯一依据；
--   ⑤ research_topic_achievement 成果在主题下，不在课题下：一篇论文常同时
--      支撑两个课题，挂到课题上就必须二选一，挂到主题上才符合实际。
--
-- 【为什么树用 parent_code 而不是嵌套集 / 物化路径单独一列存】
-- 主题树是三级以内、几十个节点的手工维护结构，不是需要频繁移动的大树。
-- parent_code + topic_path（如 /T01/T0102/）已经够做「子树前缀查询」，
-- 再加嵌套集的左右值只会让人工改数据变成危险操作。
--
-- 【为什么路径列要冗余存一份】
-- 取某主题的全部子孙只需 `topic_path LIKE '/T01/%'` 一条语句；
-- 否则要递归查询或多次往返。代价是移动节点时必须同步更新子孙的 path，
-- 这在本模块里由 TopicService.move() 一处负责，不散落在各处。

-- ---------- 主题 ----------
CREATE TABLE zing_ccr_db_prod.research_topic (
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    topic_code     VARCHAR(64)  NOT NULL COMMENT '主题编码，如 T-20261109-001；对外引用一律用它，自增 id 会随重装变化',
    topic_name     VARCHAR(128) NOT NULL COMMENT '主题名称，如「脓毒症早期识别」',
    -- 父主题编码，NULL 表示根节点。不建外键：主题可软删后复用编码
    parent_code    VARCHAR(64) COMMENT '父主题编码；NULL 为根节点。不建外键——主题软删后编码可复用',
    -- 层级：1 一级方向 / 2 二级主题 / 3 三级子主题。冗余存是为了列表按层缩进时不必回溯祖先
    topic_level    INT          DEFAULT 1 NOT NULL COMMENT '层级：1 一级方向 / 2 二级主题 / 3 三级子主题；冗余存以免列表渲染时回溯祖先',
    -- 物化路径，如 /T-20261109-001/T-20261109-004/，首尾都带斜杠便于 LIKE '/xxx/%' 精确匹配子树
    topic_path     VARCHAR(512) COMMENT '物化路径，如 /T01/T0102/；首尾带斜杠，取子孙用 LIKE ''/T01/%''',
    topic_desc     VARCHAR(1000) COMMENT '主题说明：研究问题、拟解决什么、边界在哪',
    research_field VARCHAR(64) COMMENT '研究方向：脓毒症/ARDS/AKI/ECMO/机械通气/营养等，用于二级归类与统计',
    owner_username VARCHAR(64) COMMENT '主题负责人登录名，引用 job_sys_user.username',
    start_year     INT          COMMENT '起始年份，用于「在研/已结题」的粗判与时间轴展示',
    status         VARCHAR(16)  DEFAULT 'ACTIVE' NOT NULL COMMENT '状态：ACTIVE 在研 / ARCHIVED 已归档（归档后仍可查，但不计入在研统计）',
    tenant_id      VARCHAR(32)  COMMENT '租户标识',
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by         VARCHAR(32)  COMMENT '删除人',
    del_time       TIMESTAMP    NULL COMMENT '删除时间',
    create_by      VARCHAR(32)  COMMENT '创建人',
    create_time    TIMESTAMP    NULL COMMENT '创建时间',
    update_by      VARCHAR(32)  COMMENT '更新人',
    update_time    TIMESTAMP    NULL COMMENT '更新时间',
    sort_no        INT          COMMENT '同级排序号，小的在前',
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_code UNIQUE (topic_code),
    -- 树渲染按父节点取子节点，这是最频繁的一次查询
    KEY idx_research_topic_parent (parent_code, sort_no),
    KEY idx_research_topic_path (topic_path)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='科研主题（树形分类；主题是课题上一层的组织单元，承载跨课题聚合与成果）';

-- ---------- 标签字典 ----------
CREATE TABLE zing_ccr_db_prod.research_topic_tag (
    id          BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    tag_code    VARCHAR(64)  NOT NULL COMMENT '标签编码，如 TAG-SEPSIS',
    tag_name    VARCHAR(64)  NOT NULL COMMENT '标签名称，如「感染」「AI 预测」「多中心」',
    -- 颜色只存枚举名（blue/teal/green/amber/red/gray），不存 #RRGGBB：
    -- 具体色值由前端样式表决定，换主题时不必改数据
    tag_color   VARCHAR(16)  DEFAULT 'gray' NOT NULL COMMENT '展示色枚举：blue/teal/green/amber/red/gray；不存色值，换配色不改数据',
    tag_desc    VARCHAR(500) COMMENT '标签含义说明：这个词在本平台指什么',
    status      VARCHAR(16)  DEFAULT 'ACTIVE' NOT NULL COMMENT '状态：ACTIVE 启用 / DISABLED 停用',
    tenant_id   VARCHAR(32)  COMMENT '租户标识',
    del_flag    CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by      VARCHAR(32)  COMMENT '删除人',
    del_time    TIMESTAMP    NULL COMMENT '删除时间',
    create_by   VARCHAR(32)  COMMENT '创建人',
    create_time TIMESTAMP    NULL COMMENT '创建时间',
    update_by   VARCHAR(32)  COMMENT '更新人',
    update_time TIMESTAMP    NULL COMMENT '更新时间',
    sort_no     INT          COMMENT '排序号',
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_tag_code UNIQUE (tag_code),
    CONSTRAINT uq_research_topic_tag_name UNIQUE (tag_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='主题标签字典（感染/AI 预测/多中心等；标签名唯一，避免同义标签各建一个）';

-- ---------- 主题 ↔ 标签 ----------
CREATE TABLE zing_ccr_db_prod.research_topic_tag_rel (
    id          BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    topic_code  VARCHAR(64) NOT NULL COMMENT '主题编码，引用 research_topic.topic_code',
    tag_code    VARCHAR(64) NOT NULL COMMENT '标签编码，引用 research_topic_tag.tag_code',
    tenant_id   VARCHAR(32) COMMENT '租户标识',
    del_flag    CHAR(1)     DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by      VARCHAR(32) COMMENT '删除人',
    del_time    TIMESTAMP   NULL COMMENT '删除时间',
    create_by   VARCHAR(32) COMMENT '创建人',
    create_time TIMESTAMP   NULL COMMENT '创建时间',
    update_by   VARCHAR(32) COMMENT '更新人',
    update_time TIMESTAMP   NULL COMMENT '更新时间',
    sort_no     INT         COMMENT '排序号',
    status      VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    -- 同一主题打同一个标签只应有一条：重复打标会让「按标签筛主题」出现重复行
    CONSTRAINT uq_research_topic_tag_rel UNIQUE (topic_code, tag_code),
    KEY idx_research_topic_tag_rel_tag (tag_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='主题与标签的多对多关联（一个主题可同时是「感染」与「AI 预测」）';

-- ---------- 主题 ↔ 课题 ----------
CREATE TABLE zing_ccr_db_prod.research_topic_project (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    topic_code    VARCHAR(64) NOT NULL COMMENT '主题编码，引用 research_topic.topic_code',
    project_code  VARCHAR(64) NOT NULL COMMENT '课题编码，引用 research_project.project_code',
    -- 关系类型决定聚合时的口径：CORE 主课题（数据主要来源）/ RELATED 相关课题
    -- / DERIVED 派生课题（同一批数据的不同分析方向）。只做计数会把三种混成一个数
    relation_type VARCHAR(16) DEFAULT 'CORE' NOT NULL COMMENT '关系：CORE 主课题 / RELATED 相关 / DERIVED 派生；决定聚合口径',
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
    CONSTRAINT uq_research_topic_project UNIQUE (topic_code, project_code),
    KEY idx_research_topic_project_prj (project_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='主题与课题的多对多关联（跨项目聚合的唯一依据）';

-- ---------- 成果 ----------
CREATE TABLE zing_ccr_db_prod.research_topic_achievement (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    achieve_code  VARCHAR(64)  NOT NULL COMMENT '成果编码，如 A-20261109-001',
    topic_code    VARCHAR(64)  NOT NULL COMMENT '所属主题编码；成果挂主题而非课题——一篇论文常同时支撑两个课题',
    -- PAPER 论文 / PATENT 专利 / AWARD 获奖 / DATASET 数据集 / REPORT 报告 / GUIDELINE 指南共识
    achieve_type  VARCHAR(16)  DEFAULT 'PAPER' NOT NULL COMMENT '类型：PAPER 论文 / PATENT 专利 / AWARD 获奖 / DATASET 数据集 / REPORT 报告 / GUIDELINE 指南共识',
    title         VARCHAR(300) NOT NULL COMMENT '成果标题（论文题名、专利名称、奖项名称）',
    authors       VARCHAR(500) COMMENT '作者/发明人，按署名顺序',
    journal       VARCHAR(200) COMMENT '期刊或授予单位；专利填受理局，获奖填颁奖机构',
    publish_date  DATE         NULL COMMENT '发表日期 / 授权日 / 获奖日',
    doi           VARCHAR(200) COMMENT 'DOI 或专利号、证书编号',
    impact_factor DECIMAL(6,3) NULL COMMENT '影响因子（论文类）；其他类型留空，不要填 0',
    note          VARCHAR(1000) COMMENT '备注：卷期页、分区、他引次数等',
    tenant_id     VARCHAR(32)  COMMENT '租户标识',
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by        VARCHAR(32)  COMMENT '删除人',
    del_time      TIMESTAMP    NULL COMMENT '删除时间',
    create_by     VARCHAR(32)  COMMENT '创建人',
    create_time   TIMESTAMP    NULL COMMENT '创建时间',
    update_by     VARCHAR(32)  COMMENT '更新人',
    update_time   TIMESTAMP    NULL COMMENT '更新时间',
    sort_no       INT          COMMENT '排序号',
    status        VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_achievement_code UNIQUE (achieve_code),
    KEY idx_research_topic_achievement_topic (topic_code, achieve_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='主题成果（论文/专利/获奖/数据集/报告；挂主题不挂课题，因一篇论文常支撑多个课题）';

-- ---------- 初始主题与标签 ----------
-- 只种一棵最小的树与一组常用标签，让页面第一次打开不是空白。
-- 刻意不种「示例课题关联」与「示例成果」：那两处是最容易被当成真数据展示的，
-- 而它们一旦进了库，没人分得清哪条是真的。留空由用户自己建，比事后清理便宜。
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
