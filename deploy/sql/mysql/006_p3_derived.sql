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
    -- 评分窗口起点 = 入科时间，不是装载时刻。装载时刻由 create_time 承载：
    -- 若写装载时刻，全表会退化成同一个常量，按 score_time 排序等于按 id 排序。
    score_time         TIMESTAMP    NOT NULL COMMENT '评分窗口起点=入科时间；装载时刻见 create_time',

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
    score_time          TIMESTAMP     NOT NULL COMMENT '分期窗口起点=入科时间；装载时刻见 create_time',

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
    score_time          TIMESTAMP     NOT NULL COMMENT '评分窗口起点=入科时间；装载时刻见 create_time',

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

-- ============ derived_fluid ============
-- 液体平衡（课题 2）。与 dm/006 逐列一致，仅自增写法、索引内联与表选项不同。
--
-- 【为什么这张表必须有，而不是让查询侧每次现算】
-- 课题 2 的核心指标是「入 ICU 后 72 小时累积液体平衡」。这一个数字依赖四件事：
-- 日桶怎么切、空桶怎么处理、单位怎么归一、体重用哪一个。任何一件在查询侧各写一遍，
-- 两个课题就会得出不同的「72 小时平衡」——这正是方案 §13.5「同指标不同实现不可比」
--
-- 【空桶绝不按 0 平衡计入】
-- 0 表示「进出恰好相等」，是一个有意义的临床状态；没记录是「不知道」。
-- 若把没记录的日桶按 0 计入，累积平衡会朝 0 方向收缩，
-- 而收缩量随停留长度增长，看起来完全正常。
--
-- 【单位不是 ml 的记录必须显式排除】
-- 出入量模块里混有输血「2 U」之类非体积单位。把 2 U 当 2 ml 相加，
-- 会让累积平衡出现任意方向的偏差，且不报错。排除条数记入 missing_item_codes。
CREATE TABLE zing_ccr_db_prod.derived_fluid (
    id                  BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    stay_id             BIGINT        NOT NULL COMMENT 'dim_stay.id',
    -- 窗口起点：入科时间（与 derived_sofa 的 score_time 同构造，便于按时点关联）
    score_time          TIMESTAMP     NOT NULL COMMENT '窗口起点=入科时间，与 derived_sofa 同构造；装载时刻见 create_time',

    -- 连续覆盖段的合计。三项缺一不可：只存净平衡会让「入出都很大」与「入出都小」
    -- 两种情况无法区分，而临床意义完全不同
    intake_total_ml     DECIMAL(14,4) COMMENT '连续覆盖段入量合计 mL',
    output_total_ml     DECIMAL(14,4) COMMENT '连续覆盖段出量合计 mL',
    net_total_ml        DECIMAL(14,4) COMMENT '连续覆盖段净平衡=入-出；空桶不计 0，段被空桶中断',

    -- 轨迹三时点。数据不足对应时点时写 NULL，不外推、不用更短窗口顶替
    net_24h_ml          DECIMAL(14,4) COMMENT '第24小时累积平衡；覆盖不足24h时为NULL，不外推',
    net_48h_ml          DECIMAL(14,4) COMMENT '第48小时累积平衡；覆盖不足48h时为NULL，不外推',
    net_72h_ml          DECIMAL(14,4) COMMENT '第72小时累积平衡；覆盖不足72h时为NULL，不外推',

    -- 绝对值最大的那一日净平衡（负平衡同样是重要事件，只取最大值会漏掉）
    max_daily_net_ml    DECIMAL(14,4) COMMENT '单日净平衡绝对值最大者；负平衡优先',
    -- 首个「日净平衡 < 0」的日序号（从 1 计）；不曾出现时 NULL
    first_negative_day  INT           COMMENT '首个日净平衡<0 的日序号(从1计)；从未为负时NULL',
    -- 液体过负荷百分比 = 累积平衡(L) ÷ 入科体重(kg) × 100。
    -- 体重不可用时写 NULL——用固定体重代会让肥胖者被系统性低估
    overload_percent    DECIMAL(10,4) COMMENT '累积平衡(L)/体重(kg)×100；体重不可用时NULL，不代入默认体重',
    -- 计算过负荷时实际用到的体重，供复核「这个百分比是用哪个体重算的」
    weight_kg           DECIMAL(10,3) COMMENT '计算过负荷时实际用到的体重 kg；缺失时NULL',

    -- 没有可用日桶时写 0（"确实没有"，是一个可陈述的事实），与 NULL（"不知道"）不同
    day_count           INT           NOT NULL COMMENT '可用日桶数；无可用日桶时为0（非NULL）',
    hours_covered       DECIMAL(10,2) NOT NULL COMMENT '实际覆盖小时数之和',
    -- 桶内首末记录的时间跨度之和。显著小于 hours_covered 说明记录稀疏，
    -- 摊分假设（窗口内匀速）的可信度随之下降
    recorded_hours      DECIMAL(10,2) COMMENT '桶内首末记录时间跨度之和；远小于hours_covered说明记录稀疏',
    -- 记录跨度过短的日桶个数，供 DQ 观察；不影响主指标
    sparse_bucket_count INT           NOT NULL COMMENT '记录跨度过短的日桶个数，供DQ观察',

    missing_item_count  INT           NOT NULL COMMENT '缺项数；每项都有具名编码，见 missing_item_codes',
    missing_item_codes  VARCHAR(255)  COMMENT '缺项清单，如 intake,weight_for_overload；带计数的项形如 unit_not_volume_excluded:12',

    -- 版本化三列（§5.1、§13.5）：不可为空，参与唯一键
    algorithm_version   VARCHAR(32)   NOT NULL COMMENT 'fluid_v1；换桶宽或截断方式必须换版本号',
    window_rule         VARCHAR(128)  NOT NULL COMMENT '含桶宽与摊分规则，如 icu_first_72h_24h_bucket_linear',
    baseline_rule       VARCHAR(128)  NOT NULL COMMENT '体重口径，如 admission_first_weight',

    load_batch          VARCHAR(32)   NOT NULL COMMENT '装载批次号，参与唯一键',
    tenant_id           VARCHAR(32)   COMMENT '租户标识',
    del_flag            CHAR(1)       DEFAULT '0' COMMENT '逻辑删除标记 0=有效',
    del_by              VARCHAR(32)   COMMENT '删除人',
    del_time            TIMESTAMP NULL COMMENT '删除时间',
    create_by           VARCHAR(32)   COMMENT '创建人',
    create_time         TIMESTAMP NULL COMMENT '创建时间',
    update_by           VARCHAR(32)   COMMENT '更新人',
    update_time         TIMESTAMP NULL COMMENT '更新时间',
    sort_no             INT           COMMENT '排序号',
    status              VARCHAR(16)   COMMENT '状态',

    PRIMARY KEY (id),
    CONSTRAINT uq_derived_fluid_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch),
    KEY idx_derived_fluid_stay (stay_id, score_time),
    KEY idx_derived_fluid_ver (algorithm_version, load_batch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='液体平衡（日桶从入科起连续切分，空桶中断，不足时点写 NULL）';
