-- DM8（达梦）：科研课题 + 数据集资产登记
-- 与 mysql/015_research_project.sql 逐列一致，仅自增写法与表选项不同。
-- DM8 用 IDENTITY(1,1) 自增；不写 ENGINE / CHARSET（那是 MySQL 专有）。
-- 注释用 COMMENT ON，DM8 不支持列内联 COMMENT 在部分版本上。
--
-- 【为什么两版必须同构】
-- §17.7 的教训：两版脚本一旦列名或类型不同，同一个 Java 实体在其中一侧
-- 就会静默丢字段。而 B 院（DM8）才是默认部署目标之一，
-- 「A 院能用、B 院报错」等于没做。

CREATE TABLE zing_ccr_db_prod.research_project (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    project_code   VARCHAR(64)   NOT NULL,
    project_name   VARCHAR(255)  NOT NULL,
    owner_name     VARCHAR(64),
    stage          VARCHAR(32)   DEFAULT 'draft' NOT NULL,
    progress       INT           DEFAULT 0 NOT NULL,
    project_status VARCHAR(32)   DEFAULT 'active' NOT NULL,
    cohort_filter  CLOB,
    cohort_size    INT,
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
    CONSTRAINT uq_research_project_code UNIQUE (project_code)
);

CREATE INDEX idx_research_project_stage
    ON zing_ccr_db_prod.research_project (stage, project_status);

CREATE TABLE zing_ccr_db_prod.research_dataset (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    dataset_code     VARCHAR(64)   NOT NULL,
    dataset_name     VARCHAR(255)  NOT NULL,
    project_code     VARCHAR(64),
    table_name       VARCHAR(128),
    row_count        BIGINT        DEFAULT 0 NOT NULL,
    column_count     INT           DEFAULT 0 NOT NULL,
    build_status     VARCHAR(16)   DEFAULT 'pending' NOT NULL,
    data_layer       VARCHAR(16)   DEFAULT 'research' NOT NULL,
    cohort_filter    CLOB,
    desensitize_note VARCHAR(1000),
    last_build_time  TIMESTAMP     NULL,
    last_error       VARCHAR(2000),
    description      VARCHAR(2000),
    tenant_id        VARCHAR(32),
    del_flag         CHAR(1)       DEFAULT '0' NOT NULL,
    del_by           VARCHAR(32),
    del_time         TIMESTAMP     NULL,
    create_by        VARCHAR(32),
    create_time      TIMESTAMP     NULL,
    update_by        VARCHAR(32),
    update_time      TIMESTAMP     NULL,
    sort_no          INT,
    status           VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_dataset_code UNIQUE (dataset_code)
);

CREATE INDEX idx_research_dataset_project
    ON zing_ccr_db_prod.research_dataset (project_code);
CREATE INDEX idx_research_dataset_layer
    ON zing_ccr_db_prod.research_dataset (data_layer, build_status);
