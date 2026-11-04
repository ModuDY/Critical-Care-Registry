-- MariaDB/MySQL：科研课题 + 数据集资产登记
-- 与 dm/015_research_project.sql 逐列一致，仅自增写法与表选项不同。
-- 命名遵循《表与字段命名规范》：全小写、主键 id、时间字段 _time 结尾、审计字段全套。
--
-- 【为什么这两张表现在才建】
-- 课题页原先返回 PlaceholderData.projects() 的 4 条写死数据（张医生/李医生），
-- 数据集页更是把「1,642 行」「38 个数据集」直接写在 HTML 里。
-- 这两处是「看起来有内容、实际全是演的」，而评审的人无从分辨。
-- 要做真功能就必须有实体表：课题要能被创建、推进阶段、绑定队列快照；
-- 数据集要能被登记、追溯来源、记录行数与构建时间。
--
-- 【为什么按 research_ 前缀】
-- 规范 §2.2 规定科研库只有 7 个合法层前缀，research_ 是研究层。
-- 课题与数据集属研究者直接产出的资产，落研究层语义正确。
-- 用 job_ 会被理解成运维层，用 dim_/fact_ 会被误当成临床源数据。

-- ---------- 课题 ----------
CREATE TABLE zing_ccr_db_prod.research_project (
    id             BIGINT AUTO_INCREMENT NOT NULL,
    -- 课题编码：对外引用用这个，不用自增 id（id 会随重装变化）
    project_code   VARCHAR(64)   NOT NULL,
    project_name   VARCHAR(255)  NOT NULL,
    -- 负责人。varchar 而非外键：负责人可能就是没开账号的临床医生
    owner_name     VARCHAR(64),
    -- 阶段：draft（方案设计）/ data_prep（数据准备）/ analysis（统计分析）
    --       / writing（论文撰写）/ closed（已结题）
    stage          VARCHAR(32)   DEFAULT 'draft' NOT NULL,
    -- 进度百分比。与 stage 并存而不是由 stage 推算：
    -- 同一阶段内进度也会变（数据准备 30% → 80%），只看阶段会丢失信息
    progress       INT           DEFAULT 0 NOT NULL,
    -- 状态：active（在研）/ closed（已结题）/ paused（暂停）
    project_status VARCHAR(32)   DEFAULT 'active' NOT NULL,
    -- 课题绑定的队列筛选条件（与 /api/cohort 的 filter_json 同构）。
    -- 存快照而不是实时计算：同样的条件在不同时间跑出的队列不同，
    -- 论文必须能复现当时那一批患者，否则结论无法回溯。
    cohort_filter  TEXT,
    -- 绑定的队列规模快照。构建数据集时写入，之后不再随源数据变化
    cohort_size    INT,
    -- 伦理批件号。医院伦理办会查，缺这个的数据不能外发
    ethic_no       VARCHAR(128),
    description    VARCHAR(2000),
    tenant_id      VARCHAR(32),
    del_flag       CHAR(1)       DEFAULT '0' NOT NULL,
    del_by         VARCHAR(32),
    del_time       TIMESTAMP     NULL,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP     NULL,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP     NULL,
    sort_no        INT,
    status         VARCHAR(16),
    PRIMARY KEY (id),
    -- 课题编码唯一。软删后允许复用同名编码（del_flag 不进唯一键），
    -- 与 job_sys_user 的处理同理
    CONSTRAINT uq_research_project_code UNIQUE (project_code),
    KEY idx_research_project_stage (stage, project_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='科研课题（含队列快照，保证可复现）';

-- ---------- 数据集 ----------
CREATE TABLE zing_ccr_db_prod.research_dataset (
    id             BIGINT AUTO_INCREMENT NOT NULL,
    dataset_code   VARCHAR(64)   NOT NULL,
    dataset_name   VARCHAR(255)  NOT NULL,
    -- 所属课题。NULL 表示「独立数据集」，不强迫每个数据集都必须挂在课题下
    project_code   VARCHAR(64),
    -- 关联的物理表名（research_* 宽表）。构建数据集时由系统生成，
    -- 名字里带课题编码与时间戳，保证多次构建互不覆盖
    table_name     VARCHAR(128),
    -- 行数。构建时写入真实值，不是估算
    row_count      BIGINT        DEFAULT 0 NOT NULL,
    -- 列数。同上，构建时统计
    column_count   INT           DEFAULT 0 NOT NULL,
    -- 构建状态：pending / building / ready / failed
    build_status   VARCHAR(16)   DEFAULT 'pending' NOT NULL,
    -- 数据层级：core / derived / research，便于前端按层分组展示
    data_layer     VARCHAR(16)   DEFAULT 'research' NOT NULL,
    cohort_filter  TEXT,
    -- 脱敏规则说明。导出给院外时必须写清做了什么处理
    desensitize_note VARCHAR(1000),
    last_build_time TIMESTAMP    NULL,
    last_error     VARCHAR(2000),
    description    VARCHAR(2000),
    tenant_id      VARCHAR(32),
    del_flag       CHAR(1)       DEFAULT '0' NOT NULL,
    del_by         VARCHAR(32),
    del_time       TIMESTAMP     NULL,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP     NULL,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP     NULL,
    sort_no        INT,
    status         VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_dataset_code UNIQUE (dataset_code),
    KEY idx_research_dataset_project (project_code),
    KEY idx_research_dataset_layer (data_layer, build_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='科研数据集资产登记（行数列数为构建时真实值）';
