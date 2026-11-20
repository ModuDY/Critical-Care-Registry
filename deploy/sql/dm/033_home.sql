-- 033：首页三件套 —— 用户偏好、保存的检索条件、管理员运营内容。
--
-- 业务理由、字段口径与 mysql/033_home.sql 完全一致，这里只记方言差异，
-- 避免两份注释各自漂移：
--   ① 自增：BIGINT IDENTITY(1,1)，不是 AUTO_INCREMENT
--   ② 索引：建表尾部的 KEY 改为独立 CREATE INDEX
--   ③ 注释：COMMENT ON TABLE / COMMENT ON COLUMN，不是建表尾部的 COMMENT='...'
--   ④ 表选项：无 ENGINE / CHARSET
--   ⑤ 大文本：TEXT → CLOB
--
-- 【VARCHAR 长度 ×3】DM 侧 VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计，而中文
-- UTF-8 占 3 字节，故一律按 MySQL 侧字符数的 3 倍声明（依据
-- docs/事实层与DQ列契约.md §62，做法同 dm/004_p1_dims.sql 文件头）。
-- 两版列宽看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改。
--
-- 【为什么 DM 版必须逐列 COMMENT ON】
-- DM8 里 -- 行注释不进系统视图，现场查"这个字段什么意思"只认
-- ALL_COL_COMMENTS。只写行注释的脚本在 DM 上等于没有字段文档。

-- ---------- 用户首页偏好（一人一行） ----------
CREATE TABLE zing_ccr_db_prod.job_home_pref (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    username        VARCHAR(192)  NOT NULL,
    default_page    VARCHAR(96)  DEFAULT 'dashboard' NOT NULL,
    pinned_projects VARCHAR(3000),
    hidden_cards    VARCHAR(1500),
    focus_topics    VARCHAR(3000),
    tenant_id          VARCHAR(96),
    del_flag           CHAR(1)      DEFAULT '0' NOT NULL,
    del_by             VARCHAR(96),
    del_time           TIMESTAMP,
    create_by          VARCHAR(96),
    create_time        TIMESTAMP,
    update_by          VARCHAR(96),
    update_time        TIMESTAMP,
    sort_no            INT,
    status             VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_home_pref_username UNIQUE (username)
);

COMMENT ON TABLE zing_ccr_db_prod.job_home_pref
    IS '用户首页偏好（默认落点/置顶课题/隐藏卡片/关注主题；一人一行）';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.id              IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.username        IS '登录名，引用 job_sys_user.username；一人一行，保存走 UPSERT';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.default_page    IS '登录后默认落点，必须属于 CCR.NAV 的 key 集合（dashboard/projects/cohort…）';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.pinned_projects IS '置顶课题编码，逗号分隔且顺序即显示顺序；最多 5 条，故不建子表';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.hidden_cards    IS '隐藏的首页卡片 key，逗号分隔：ANNOUNCE/PROMO/MY_PROJECTS/RECOMMEND/KPI/TREND；隐藏即不渲染且不发请求';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.focus_topics    IS '关注的科研主题编码，逗号分隔；推荐规则"同主题"一项的依据';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.tenant_id       IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.del_flag        IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.del_by          IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.del_time        IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.create_by       IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.create_time     IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.update_by       IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.update_time     IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.sort_no         IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_pref.status          IS '状态';

-- ---------- 保存的检索条件 ----------
CREATE TABLE zing_ccr_db_prod.job_home_saved_search (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    search_code VARCHAR(192)  NOT NULL,
    username    VARCHAR(192)  NOT NULL,
    search_name VARCHAR(384) NOT NULL,
    search_type VARCHAR(48)  NOT NULL,
    params_json CLOB         NOT NULL,
    is_default  CHAR(1)      DEFAULT '0' NOT NULL,
    tenant_id          VARCHAR(96),
    del_flag           CHAR(1)      DEFAULT '0' NOT NULL,
    del_by             VARCHAR(96),
    del_time           TIMESTAMP,
    create_by          VARCHAR(96),
    create_time        TIMESTAMP,
    update_by          VARCHAR(96),
    update_time        TIMESTAMP,
    sort_no            INT          DEFAULT 100,
    status             VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_home_saved_search_code UNIQUE (search_code),
    CONSTRAINT uq_job_home_saved_search_name UNIQUE (username, search_type, search_name)
);

CREATE INDEX idx_job_home_saved_search_user
    ON zing_ccr_db_prod.job_home_saved_search (username, search_type, sort_no);

COMMENT ON TABLE zing_ccr_db_prod.job_home_saved_search
    IS '用户保存的检索条件（存 URL query 快照，套用即拼回 URL）';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.id          IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.search_code IS '检索条件编码，如 S-20261120-001；对外引用一律用它';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.username    IS '归属登录名，引用 job_sys_user.username；只能看/改自己的';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.search_name IS '用户起的名字，如「SOFA≥8 且 LOS>7 天」；同用户同类型内唯一';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.search_type IS '所属页面：cohort 队列 / projects 课题 / datasets 数据集 / quality 质量 / etl 抽取；五值封闭';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.params_json IS '检索条件的 URL query 原样快照（如 q=&sofaMin=8&losMin=7），套用即拼回 URL';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.is_default  IS '是否该用户该类型下的默认条件：0 否 1 是；唯一性由应用层保证（DM8 无部分索引）';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.tenant_id   IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.del_flag    IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.del_by      IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.del_time    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.create_by   IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.update_by   IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.sort_no     IS '排序号，小的在前';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_saved_search.status      IS '状态';

-- ---------- 管理员首页运营内容 ----------
CREATE TABLE zing_ccr_db_prod.job_home_content (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    content_code       VARCHAR(192)  NOT NULL,
    content_type       VARCHAR(48)  NOT NULL,
    title              VARCHAR(600) NOT NULL,
    -- 正文用 CLOB 而不是 VARCHAR：公告正文长度不可预估，而 DM 侧
    -- VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计。调大只是把墙往后挪，
    -- 大文本列该用大文本类型（与 params_json 同一做法）。
    body               CLOB,
    link_url           VARCHAR(1500),
    ref_code           VARCHAR(192),
    effect_start_time  TIMESTAMP,
    effect_end_time    TIMESTAMP,
    target_roles       VARCHAR(600),
    enabled            CHAR(1)      DEFAULT '1' NOT NULL,
    tenant_id          VARCHAR(96),
    del_flag           CHAR(1)      DEFAULT '0' NOT NULL,
    del_by             VARCHAR(96),
    del_time           TIMESTAMP,
    create_by          VARCHAR(96),
    create_time        TIMESTAMP,
    update_by          VARCHAR(96),
    update_time        TIMESTAMP,
    sort_no            INT          DEFAULT 100,
    status             VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_home_content_code UNIQUE (content_code)
);

CREATE INDEX idx_job_home_content_effect
    ON zing_ccr_db_prod.job_home_content (content_type, enabled, effect_start_time, effect_end_time);

COMMENT ON TABLE zing_ccr_db_prod.job_home_content
    IS '管理员发布的首页运营内容（公告/热门入口/重点课题；按生效期与目标角色过滤）';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.id                 IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.content_code       IS '内容编码，如 HC-20261120-001';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.content_type       IS '类型：ANNOUNCE 公告 / HOT 热门入口 / KEY_PROJECT 重点课题；三值封闭';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.title              IS '标题，首页一行显示';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.body               IS '正文，纯文本（不存 HTML：无富文本编辑器与 XSS 过滤链，存 HTML 等于开放脚本注入）';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.link_url           IS '跳转地址，HOT 类型使用；只允许站内相对路径';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.ref_code           IS '关联对象编码，KEY_PROJECT 存 project_code；不建外键，对象删除后仍保留原值';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.effect_start_time  IS '生效开始时间；NULL 表示立即生效';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.effect_end_time    IS '失效时间；NULL 表示永久。过期自动不显示，不报错不删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.target_roles       IS '可见角色，逗号分隔（ADMIN/PI/RA/ANALYST/VIEWER）；NULL 表示全员可见';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.enabled            IS '启用标志：1 启用 0 停用（停用不影响生效期判断，但一律不显示）';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.tenant_id          IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.del_flag           IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.del_by             IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.del_time           IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.create_by          IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.create_time        IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.update_by          IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.update_time        IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.sort_no            IS '排序号，小的在前';
COMMENT ON COLUMN zing_ccr_db_prod.job_home_content.status             IS '状态';

-- 初始内容：一条公告，说明该区域由谁维护、偏好在哪里改。
-- 刻意不种 HOT / KEY_PROJECT：那两类必须指向真实课题与真实页面。
-- 【种子为什么写成 INSERT ... SELECT ... WHERE NOT EXISTS】
-- 裸 INSERT 在「表已存在、种子已存在」的重跑下必然撞唯一键，建库整轮以 rc=1
-- 结束。而其余语句都已幂等（对象存在即跳过），只有种子会让「断了就重跑」在
-- 最后一步前功尽弃 —— 现场看到的是「关键表几乎全命中、只报一个唯一键冲突」，
-- 很难相信是种子那一行造成的（013 当年就是这样改的）。
-- 不用 INSERT IGNORE / ON DUPLICATE KEY UPDATE：那是 MySQL 专有写法
-- （DM8 实测报 -2007），两版脚本就无法保持同构了。
INSERT INTO zing_ccr_db_prod.job_home_content
    (content_code, content_type, title, body, target_roles, enabled, create_by, create_time, sort_no)
SELECT 'HC-20261120-001', 'ANNOUNCE', '首页已支持个性化', '本区域由管理员维护，可发布公告、热门入口与重点课题。登录后默认落点、置顶课题与隐藏卡片，请在「系统设置 › 我的偏好」中调整。', NULL, '1', 'system', CURRENT_TIMESTAMP, 10
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_home_content WHERE content_code = 'HC-20261120-001');
