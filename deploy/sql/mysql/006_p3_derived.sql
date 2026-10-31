-- MariaDB/MySQL：P3 派生层 —— derived_sofa（方案 §5.1、§13.5；列契约 §3.7）
-- 与 dm/006_p3_derived.sql 逐列一致，仅自增写法、索引内联与表选项不同。
--
-- 【关键设计：唯一键含 algorithm_version 与 load_batch】
-- 方案 §5.1 要求「同时支持两套版本并允许并行计算，老队列不因换版本而漂移」。
-- 唯一键若只是 (stay_id, score_time)，插入 sofa2_2025 会覆盖 sofa_1996，
-- 历史队列复现直接失效。
--
-- derived_* 不享受 fact_* 例外（命名规范 §3.1）：必须有 id 主键 + 审计字段全套。

CREATE TABLE zing_ccr_db_prod.derived_sofa (
    id                 BIGINT AUTO_INCREMENT NOT NULL,
    stay_id            BIGINT       NOT NULL,
    score_time         TIMESTAMP    NOT NULL,

    -- 缺项写 NULL 不写 0：§6.3 实测「null 仍给 0 分」导致缺 3 项者得 3 分，
    -- 误跨 Sepsis-3 阈值。写 0 让"没测"和"正常"无法区分。
    sofa_total         INT,
    resp_score         INT,
    coag_score         INT,
    liver_score        INT,
    cardio_score       INT,
    cns_score          INT,
    renal_score        INT,

    missing_item_count INT          NOT NULL,
    missing_item_codes VARCHAR(255),

    resp_data          VARCHAR(255),
    coag_data          VARCHAR(255),
    liver_data         VARCHAR(255),
    cardio_data        VARCHAR(255),
    cns_data           VARCHAR(255),
    renal_data         VARCHAR(255),

    -- 版本化三列（§5.1、§13.5）：不可为空，参与唯一键
    algorithm_version  VARCHAR(32)  NOT NULL,
    window_rule        VARCHAR(128) NOT NULL,
    baseline_rule      VARCHAR(128) NOT NULL,

    load_batch         VARCHAR(32)  NOT NULL,
    tenant_id          VARCHAR(32),
    del_flag           CHAR(1)      DEFAULT '0',
    del_by             VARCHAR(32),
    del_time           TIMESTAMP NULL,
    create_by          VARCHAR(32),
    create_time        TIMESTAMP NULL,
    update_by          VARCHAR(32),
    update_time        TIMESTAMP NULL,
    sort_no            INT,
    status             VARCHAR(16),

    PRIMARY KEY (id),
    CONSTRAINT uq_derived_sofa_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch),
    KEY idx_derived_sofa_stay (stay_id, score_time),
    KEY idx_derived_sofa_ver (algorithm_version, load_batch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='SOFA 评分（按算法版本并行保留，不覆盖历史）';

-- ============ derived_kdigo ============
-- 与 dm/006 逐列一致，仅自增写法、索引内联与表选项不同。
-- 列含义与版本化设计理由见 dm 侧注释。
CREATE TABLE zing_ccr_db_prod.derived_kdigo (
    id                  BIGINT AUTO_INCREMENT NOT NULL,
    stay_id             BIGINT        NOT NULL,
    score_time          TIMESTAMP     NOT NULL,

    stage               INT,
    creatinine_stage    INT,
    urine_stage         INT,

    creatinine_current  DECIMAL(12,4),
    creatinine_baseline DECIMAL(12,4),
    urine_rate          DECIMAL(8,4),
    urine_hours         DECIMAL(8,2),
    rrt_started         CHAR(1)       DEFAULT '0',

    missing_item_count  INT           NOT NULL,
    missing_item_codes  VARCHAR(255),

    algorithm_version   VARCHAR(32)   NOT NULL,
    window_rule         VARCHAR(128)  NOT NULL,
    baseline_rule       VARCHAR(128)  NOT NULL,

    load_batch          VARCHAR(32)   NOT NULL,
    tenant_id           VARCHAR(32),
    del_flag            CHAR(1)       DEFAULT '0',
    del_by              VARCHAR(32),
    del_time            TIMESTAMP NULL,
    create_by           VARCHAR(32),
    create_time         TIMESTAMP NULL,
    update_by           VARCHAR(32),
    update_time         TIMESTAMP NULL,
    sort_no             INT,
    status              VARCHAR(16),

    PRIMARY KEY (id),
    CONSTRAINT uq_derived_kdigo_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch),
    KEY idx_derived_kdigo_stay (stay_id, score_time),
    KEY idx_derived_kdigo_ver (algorithm_version, baseline_rule)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='KDIGO AKI 分期（基线口径与算法版本并行保留）';

-- ============ derived_apache2 ============
-- 与 dm/006 逐列一致，仅自增写法、索引内联与表选项不同。
-- 列含义与设计理由见 dm 侧注释。
CREATE TABLE zing_ccr_db_prod.derived_apache2 (
    id                  BIGINT AUTO_INCREMENT NOT NULL,
    stay_id             BIGINT        NOT NULL,
    score_time          TIMESTAMP     NOT NULL,

    age_score           INT,
    chronic_score       INT,
    gcs_score           INT,
    physiology_score    INT,
    total_score         INT,

    temp_score          INT,
    map_score           INT,
    hr_score            INT,
    rr_score            INT,
    oxygenation_score   INT,
    ph_score            INT,
    sodium_score        INT,
    potassium_score     INT,
    creatinine_score    INT,
    hematocrit_score    INT,
    wbc_score           INT,

    temp_value          DECIMAL(8,2),
    map_value           DECIMAL(8,2),
    hr_value            DECIMAL(8,2),
    rr_value            DECIMAL(8,2),
    pao2_value          DECIMAL(8,2),
    fio2_value          DECIMAL(8,4),
    ph_value            DECIMAL(8,4),
    sodium_value        DECIMAL(10,2),
    potassium_value     DECIMAL(8,2),
    creatinine_value    DECIMAL(12,4),
    hematocrit_value    DECIMAL(8,2),
    wbc_value           DECIMAL(10,2),
    gcs_value           INT,
    acute_renal_failure CHAR(1)       DEFAULT '0',

    predicted_mortality DECIMAL(8,6),
    missing_item_count  INT           NOT NULL,
    missing_item_codes  VARCHAR(255),

    algorithm_version   VARCHAR(32)   NOT NULL,
    window_rule         VARCHAR(128)  NOT NULL,
    baseline_rule       VARCHAR(128)  NOT NULL,

    load_batch          VARCHAR(32)   NOT NULL,
    tenant_id           VARCHAR(32),
    del_flag            CHAR(1)       DEFAULT '0',
    del_by              VARCHAR(32),
    del_time            TIMESTAMP NULL,
    create_by           VARCHAR(32),
    create_time         TIMESTAMP NULL,
    update_by           VARCHAR(32),
    update_time         TIMESTAMP NULL,
    sort_no             INT,
    status              VARCHAR(16),

    PRIMARY KEY (id),
    CONSTRAINT uq_derived_apache2_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch),
    KEY idx_derived_apache2_stay (stay_id, score_time),
    KEY idx_derived_apache2_ver (algorithm_version, load_batch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='APACHE II 评分（12 项生理分逐列保留，供与 doctor 记录逐项核对）';
