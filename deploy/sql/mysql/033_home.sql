-- 033：首页三件套 —— 用户偏好、保存的检索条件、管理员运营内容。
--
-- 【为什么首页需要落库，而不是"前端自己记一下"】
-- 首页此前是九个区块的固定排列（KPI / 趋势 / ETL / 队列…），对科主任与
-- 对刚入职的录入员长得一模一样。甲方清单里"首页按角色个性化"这条要求，
-- 本质是要求「每个人打开系统第一眼看到的是自己今天要干的事」。
-- 这件事只能靠落库：偏好存在浏览器里，换台机器就回到出厂状态，
-- 而院内查房车、办公机、会诊室三处切换是常态。
--
-- 【三张表为什么分开】
--   ① job_home_pref          一人一行，粒度=用户；写入频率=用户改一次偏好一次；
--   ② job_home_saved_search  一人多行，粒度=用户×检索条件；会被反复套用；
--   ③ job_home_content       全员共享，粒度=管理员发布的公告/热门/重点课题。
-- 三者的写权限、变更节奏、审计要求完全不同（②是用户自己写，③必须 ADMIN 写），
-- 合成一张"首页配置表"就要在每行上再挂一个类型字段与两套权限判断。
--
-- 【为什么置顶课题用逗号串而不是子表】
-- 置顶最多 5 条，且语义只有"顺序"一项。为 5 个字符串开一张表，
-- 换来的是首页每次渲染多一次 JOIN 与一套顺序字段维护；而逗号串的
-- 唯一缺点（不能按置顶排序做 SQL 排序）在"只有 5 条"面前不成立 ——
-- 排序由 Java 侧按串内出现顺序重排即可（见 HomeService.projects()）。
-- 若将来要求"置顶可加备注"，再拆子表，不必现在预付这笔复杂度。
--
-- 【为什么 params_json 存 URL query 原样快照，不拆成结构化列】
-- "保存当前筛选"这个动作的价值全部在于「点一下回到当时那一屏」。
-- 拆成 q/losMin/sofaMin/stayType… 二十个列，等于把队列页的筛选器
-- 再实现一遍，而筛选器一改列就漏。存 query 串则套用动作就是"拼回 URL"，
-- 无论筛选器怎么演进都不会丢字段。

-- ---------- 用户首页偏好（一人一行） ----------
CREATE TABLE zing_ccr_db_prod.job_home_pref (
    id                 BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    -- 登录名。唯一键绑在这里，故"保存偏好"必须走 UPSERT（先 UPDATE，0 行再 INSERT）
    username        VARCHAR(64)  NOT NULL COMMENT '登录名，引用 job_sys_user.username；一人一行，保存走 UPSERT',
    default_page    VARCHAR(32)  DEFAULT 'dashboard' NOT NULL COMMENT '登录后默认落点，必须属于 CCR.NAV 的 key 集合（dashboard/projects/cohort…）',
    -- 置顶课题编码，逗号分隔。不建子表：最多 5 条、只需顺序，见文件头说明
    pinned_projects VARCHAR(1000) COMMENT '置顶课题编码，逗号分隔且顺序即显示顺序；最多 5 条，故不建子表',
    -- 隐藏卡片：被隐藏的区块不渲染，且前端连请求都不发（省一次往返）
    hidden_cards    VARCHAR(500) COMMENT '隐藏的首页卡片 key，逗号分隔：ANNOUNCE/PROMO/MY_PROJECTS/RECOMMEND/KPI/TREND；隐藏即不渲染且不发请求',
    focus_topics    VARCHAR(1000) COMMENT '关注的科研主题编码，逗号分隔；推荐规则"同主题"一项的依据',
    tenant_id          VARCHAR(32)  COMMENT '租户标识',
    del_flag           CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by             VARCHAR(32)  COMMENT '删除人',
    del_time           TIMESTAMP    NULL COMMENT '删除时间',
    create_by          VARCHAR(32)  COMMENT '创建人',
    create_time        TIMESTAMP    NULL COMMENT '创建时间',
    update_by          VARCHAR(32)  COMMENT '更新人',
    update_time        TIMESTAMP    NULL COMMENT '更新时间',
    sort_no            INT          COMMENT '排序号',
    status             VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_home_pref_username UNIQUE (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='用户首页偏好（默认落点/置顶课题/隐藏卡片/关注主题；一人一行）';

-- ---------- 保存的检索条件 ----------
CREATE TABLE zing_ccr_db_prod.job_home_saved_search (
    id                 BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    search_code VARCHAR(64)  NOT NULL COMMENT '检索条件编码，如 S-20261120-001；对外引用一律用它',
    username    VARCHAR(64)  NOT NULL COMMENT '归属登录名，引用 job_sys_user.username；只能看/改自己的',
    search_name VARCHAR(128) NOT NULL COMMENT '用户起的名字，如「SOFA≥8 且 LOS>7 天」；同用户同类型内唯一',
    -- 与页面一一对应。固定五值，写入前校验，不做开放值域：
    -- 开放值域会让"保存了但套用不了"变成运行时才暴露的问题（没有对应的套用页面）
    search_type VARCHAR(16)  NOT NULL COMMENT '所属页面：cohort 队列 / projects 课题 / datasets 数据集 / quality 质量 / etl 抽取；五值封闭',
    -- 存 URL query 原样快照而非结构化列，理由见文件头
    params_json TEXT         NOT NULL COMMENT '检索条件的 URL query 原样快照（如 q=&sofaMin=8&losMin=7），套用即拼回 URL',
    is_default  CHAR(1)      DEFAULT '0' NOT NULL COMMENT '是否该用户该类型下的默认条件：0 否 1 是；唯一性由应用层保证（DM8 无部分索引）',
    tenant_id          VARCHAR(32)  COMMENT '租户标识',
    del_flag           CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by             VARCHAR(32)  COMMENT '删除人',
    del_time           TIMESTAMP    NULL COMMENT '删除时间',
    create_by          VARCHAR(32)  COMMENT '创建人',
    create_time        TIMESTAMP    NULL COMMENT '创建时间',
    update_by          VARCHAR(32)  COMMENT '更新人',
    update_time        TIMESTAMP    NULL COMMENT '更新时间',
    sort_no            INT          DEFAULT 100 COMMENT '排序号，小的在前',
    status             VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_home_saved_search_code UNIQUE (search_code),
    -- 同用户同类型内重名会让"套用哪个"变成猜，故绑唯一键
    CONSTRAINT uq_job_home_saved_search_name UNIQUE (username, search_type, search_name),
    KEY idx_job_home_saved_search_user (username, search_type, sort_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='用户保存的检索条件（存 URL query 快照，套用即拼回 URL）';

-- ---------- 管理员首页运营内容 ----------
CREATE TABLE zing_ccr_db_prod.job_home_content (
    id                 BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    content_code       VARCHAR(64)  NOT NULL COMMENT '内容编码，如 HC-20261120-001',
    content_type       VARCHAR(16)  NOT NULL COMMENT '类型：ANNOUNCE 公告 / HOT 热门入口 / KEY_PROJECT 重点课题；三值封闭',
    title              VARCHAR(200) NOT NULL COMMENT '标题，首页一行显示',
    -- 纯文本，不存 HTML：本平台没有富文本编辑器，也没有 XSS 过滤链。
    -- 存 HTML 等于让 ADMIN 账号可以直接往所有用户的首页注入脚本
    -- 正文用 TEXT 而不是 VARCHAR(2000)：公告正文长度不可预估，而 DM 侧
    -- VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计，2000 只装 666 个汉字 ——
    -- 贴一条 700 字公告就会出现「MySQL 院正常、DM 院截断报错」。
    -- 调大 VARCHAR 只是把墙往后挪，大文本列该用大文本类型（与 params_json 同理）。
    body               TEXT         COMMENT '正文，纯文本（不存 HTML：无富文本编辑器与 XSS 过滤链，存 HTML 等于开放脚本注入）',
    link_url           VARCHAR(500) COMMENT '跳转地址，HOT 类型使用；只允许站内相对路径',
    ref_code           VARCHAR(64)  COMMENT '关联对象编码，KEY_PROJECT 存 project_code；不建外键，对象删除后仍保留原值',
    -- 生效期：空=立即生效/永久。过期自动不显示，不报错也不删除 ——
    -- 运营内容的价值在"什么时候该出现"，删掉就再也查不到当时发过什么
    effect_start_time  TIMESTAMP    NULL COMMENT '生效开始时间；NULL 表示立即生效',
    effect_end_time    TIMESTAMP    NULL COMMENT '失效时间；NULL 表示永久。过期自动不显示，不报错不删除',
    -- 空=全员可见。匹配用 CONCAT(',',target_roles,',') LIKE '%,PI,%'（两端都支持 CONCAT）
    target_roles       VARCHAR(200) COMMENT '可见角色，逗号分隔（ADMIN/PI/RA/ANALYST/VIEWER）；NULL 表示全员可见',
    enabled            CHAR(1)      DEFAULT '1' NOT NULL COMMENT '启用标志：1 启用 0 停用（停用不影响生效期判断，但一律不显示）',
    tenant_id          VARCHAR(32)  COMMENT '租户标识',
    del_flag           CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by             VARCHAR(32)  COMMENT '删除人',
    del_time           TIMESTAMP    NULL COMMENT '删除时间',
    create_by          VARCHAR(32)  COMMENT '创建人',
    create_time        TIMESTAMP    NULL COMMENT '创建时间',
    update_by          VARCHAR(32)  COMMENT '更新人',
    update_time        TIMESTAMP    NULL COMMENT '更新时间',
    sort_no            INT          DEFAULT 100 COMMENT '排序号，小的在前',
    status             VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_home_content_code UNIQUE (content_code),
    -- 首页取数 = 按类型 + 启用 + 生效期，故索引按这个顺序建
    KEY idx_job_home_content_effect (content_type, enabled, effect_start_time, effect_end_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='管理员发布的首页运营内容（公告/热门入口/重点课题；按生效期与目标角色过滤）';

-- ---------- 初始内容 ----------
-- 只种一条公告，且它不是"示例数据"：它告诉第一个打开首页的人
-- 这个位置是干什么的、由谁维护。刻意不种 HOT / KEY_PROJECT ——
-- 那两类要指向真实课题与真实页面，种进去就会被当成真数据点击。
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
