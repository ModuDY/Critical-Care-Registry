-- DM8：P3 派生层 —— derived_sofa（方案 §5.1、§13.5；列契约 §3.7）
--
-- 一句话说明这张表为什么长这样：SOFA 的"同一个名字"在不同实现下不可比，
-- 所以版本化三列（algorithm_version / window_rule / baseline_rule）不是可选项，
-- 而是这张表存在的前提（§13.5）。
--
-- 【关键设计：唯一键含 algorithm_version 与 load_batch】
-- 方案 §5.1 要求「同时支持两套版本并允许并行计算，老队列不因换版本而漂移」。
-- 若唯一键只是 (stay_id, score_time)，插入 sofa2_2025 会覆盖掉 sofa_1996，
-- 于是同一个病人在库里只剩一个新版结果——历史队列的复现直接失效。
-- 加 algorithm_version 后两套可并存；加 load_batch 后同版本的重跑也留痕。
--
-- derived_* 不享受 fact_* 的例外（命名规范 §3.1）：
-- 必须有 id 代理主键 + 审计字段全套。

CREATE TABLE zing_ccr_db_prod.derived_sofa (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    stay_id            BIGINT       NOT NULL,
    score_time         TIMESTAMP    NOT NULL,

    -- 六项分项与总分。缺项写 NULL 而不是 0：
    -- §6.3 实测过「resp/coag/liver 为 null 仍给 0 分」，缺 3 项的患者得 3 分，
    -- 误跨 Sepsis-3 阈值。写 0 会让"没测"和"正常"在数据上完全无法区分。
    sofa_total         INT,
    resp_score         INT,
    coag_score         INT,
    liver_score        INT,
    cardio_score       INT,
    cns_score          INT,
    renal_score        INT,

    -- DQ 6 的判据列（sofa_missing_rate 用 missing_item_count >= 2）
    missing_item_count INT          NOT NULL,
    -- 缺失项清单（如 'coag,liver'），供研究导出与人工复核定位缺哪项
    -- 长度按 ×3：列契约 §3.7 定 MySQL 侧 255，DM 侧须 765（LENGTH_IN_CHAR=0 按字节计）
    missing_item_codes VARCHAR(765),

    -- 原始取值，供临床复核与双算差异诊断（§5.1 第 4 条）
    resp_data          VARCHAR(765),
    coag_data          VARCHAR(765),
    liver_data         VARCHAR(765),
    cardio_data        VARCHAR(765),
    cns_data           VARCHAR(765),
    renal_data         VARCHAR(765),

    -- 版本化三列（§5.1、§13.5）：不可为空，且参与唯一键
    algorithm_version  VARCHAR(96)  NOT NULL,
    window_rule        VARCHAR(384) NOT NULL,
    baseline_rule      VARCHAR(384) NOT NULL,

    load_batch         VARCHAR(96)  NOT NULL,
    tenant_id          VARCHAR(96),
    del_flag           CHAR(1)      DEFAULT '0',
    del_by             VARCHAR(96),
    del_time           TIMESTAMP,
    create_by          VARCHAR(96),
    create_time        TIMESTAMP,
    update_by          VARCHAR(96),
    update_time        TIMESTAMP,
    sort_no            INT,
    status             VARCHAR(48),

    CONSTRAINT pk_derived_sofa PRIMARY KEY (id),
    -- 版本化唯一键：换算法不覆盖旧版，重跑同批次幂等
    CONSTRAINT uq_derived_sofa_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch)
);

COMMENT ON TABLE zing_ccr_db_prod.derived_sofa IS 'SOFA 评分（按算法版本并行保留，不覆盖历史）';
COMMENT ON COLUMN zing_ccr_db_prod.derived_sofa.score_time IS '评分窗口起点=入科时间；装载时刻见 create_time';
COMMENT ON COLUMN zing_ccr_db_prod.derived_sofa.sofa_total IS '总分；分项缺失时不做 0 填充';
COMMENT ON COLUMN zing_ccr_db_prod.derived_sofa.missing_item_count IS '缺失项数，DQ 6 判据（>=2 告警）';
COMMENT ON COLUMN zing_ccr_db_prod.derived_sofa.algorithm_version IS 'sofa_1996 / sofa2_2025，同一停留可并存';
COMMENT ON COLUMN zing_ccr_db_prod.derived_sofa.window_rule IS '如 24h-worst / first-24h / daily-worst，学术上不等价';
COMMENT ON COLUMN zing_ccr_db_prod.derived_sofa.baseline_rule IS '基线取值规则，肾项依赖肌酐基线定义';

-- 派生层最常按停留+版本取数，DQ 6 扫全表
CREATE INDEX idx_derived_sofa_stay ON zing_ccr_db_prod.derived_sofa (stay_id, score_time);
CREATE INDEX idx_derived_sofa_ver ON zing_ccr_db_prod.derived_sofa (algorithm_version, load_batch);

-- ============ derived_kdigo ============
-- KDIGO AKI 分期（方案 §5.1、§13.5）。与 derived_sofa 同构：版本化三列参与唯一键。
--
-- 【为什么 baseline_rule 单独建列而不是合并进 window_rule】
-- 方案 §13.5 明确「KDIGO 基线肌酐至少三种定义（入院首次值 / 入ICU前3天最低值 /
-- MDRD 反推 eGFR75），替代基线是 AKI 分类误差的主要来源」。
-- 把它与窗口规则混在一列，就无法按基线口径筛选队列——
-- 而写论文时必须能说清「本研究的 AKI 是按哪种基线定义的」。
--
-- 【为什么保留 creatinine_stage 与 urine_stage 两个分项】
-- 双标准取较高期会掩盖信息：一个肌酐 0 期、尿量 3 期的患者与
-- 一个肌酐 3 期、尿量 3 期的患者总期相同，但临床意义完全不同。
-- 分项留着，临床复核才能看出是哪条标准触发的。
CREATE TABLE zing_ccr_db_prod.derived_kdigo (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    stay_id            BIGINT       NOT NULL,
    score_time         TIMESTAMP    NOT NULL,

    -- 分期。stage 为 NULL 表示双项都缺，不是 0 期。
    stage              INT,
    creatinine_stage   INT,
    urine_stage        INT,

    -- 原始值，供复核与双算差异诊断
    creatinine_current DECIMAL(12,4),   -- µmol/L，窗口内最差值
    creatinine_baseline DECIMAL(12,4),  -- µmol/L，按 baseline_rule 取
    urine_rate         DECIMAL(8,4),    -- ml/kg/h
    urine_hours        DECIMAL(8,2),    -- 该速率持续的时长
    rrt_started        CHAR(1)     DEFAULT '0',

    missing_item_count INT          NOT NULL,
    missing_item_codes VARCHAR(765),

    -- 版本化三列（§5.1、§13.5）：不可为空，且参与唯一键
    algorithm_version  VARCHAR(96)  NOT NULL,   -- kdigo_2012 / kdigo_2025
    window_rule        VARCHAR(384) NOT NULL,   -- rolling_48h / first_7d_worst
    baseline_rule      VARCHAR(384) NOT NULL,   -- admission_first / min_3d_before_icu / mdrd_egfr75

    load_batch         VARCHAR(96)  NOT NULL,
    tenant_id          VARCHAR(96),
    del_flag           CHAR(1)      DEFAULT '0',
    del_by             VARCHAR(96),
    del_time           TIMESTAMP,
    create_by          VARCHAR(96),
    create_time        TIMESTAMP,
    update_by          VARCHAR(96),
    update_time        TIMESTAMP,
    sort_no            INT,
    status             VARCHAR(48),

    CONSTRAINT pk_derived_kdigo PRIMARY KEY (id),
    CONSTRAINT uq_derived_kdigo_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch)
);

COMMENT ON TABLE zing_ccr_db_prod.derived_kdigo IS 'KDIGO AKI 分期（基线口径与算法版本并行保留）';
COMMENT ON COLUMN zing_ccr_db_prod.derived_kdigo.score_time IS '分期窗口起点=入科时间；装载时刻见 create_time';
COMMENT ON COLUMN zing_ccr_db_prod.derived_kdigo.stage IS '总期 0-3；NULL 表示双项都缺，不是 0 期';
COMMENT ON COLUMN zing_ccr_db_prod.derived_kdigo.creatinine_stage IS '仅肌酐标准的期，保留以区分触发来源';
COMMENT ON COLUMN zing_ccr_db_prod.derived_kdigo.urine_stage IS '仅尿量标准的期';
COMMENT ON COLUMN zing_ccr_db_prod.derived_kdigo.baseline_rule IS 'admission_first / min_3d_before_icu / mdrd_egfr75；分类误差主要来源';
COMMENT ON COLUMN zing_ccr_db_prod.derived_kdigo.missing_item_count IS '缺项数；肌酐缺时分期只是已知部分的下界';

CREATE INDEX idx_derived_kdigo_stay ON zing_ccr_db_prod.derived_kdigo (stay_id, score_time);
CREATE INDEX idx_derived_kdigo_ver ON zing_ccr_db_prod.derived_kdigo (algorithm_version, baseline_rule);

-- ============ derived_apache2 ============
-- APACHE II 评分（方案 §5.2）。与 derived_sofa / derived_kdigo 同构。
--
-- 【为什么 12 项生理分要逐列存而不是只存总分】
-- 方案 §5.2 要求「SOFA 分项核对、doctor 记录差异有解释」。
-- 只存总分时，与 doctor 的 88 条对照记录出现差异就无法定位是哪一项错了；
-- 逐列存才能逐项比对。这是 12 列存在的唯一理由，不是设计冗余。
--
-- 【为什么 predicted_mortality 可空】
-- 原模型预测终点是院内死亡；缺项时总分只是下界，代入原式会系统性低估，
-- 因此算法在缺项时返回 null。列可空正是为了承载这个语义，
-- 不能写 0 或写默认值。
CREATE TABLE zing_ccr_db_prod.derived_apache2 (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    stay_id            BIGINT       NOT NULL,
    score_time         TIMESTAMP    NOT NULL,

    -- 四部分（A 年龄 / B 慢性健康 / C GCS / D 12 项生理）
    age_score          INT,
    chronic_score      INT,
    gcs_score          INT,          -- 15 - GCS，0-12
    physiology_score   INT,          -- 12 项之和，0-48
    total_score        INT,

    -- 12 项生理分，供逐项复核。缺项写 NULL 而不是 0。
    temp_score         INT,
    map_score          INT,
    hr_score           INT,
    rr_score           INT,
    oxygenation_score  INT,
    ph_score           INT,
    sodium_score       INT,
    potassium_score    INT,
    creatinine_score   INT,
    hematocrit_score   INT,
    wbc_score          INT,

    -- 原始值，供复核与差异诊断
    temp_value         DECIMAL(8,2),
    map_value          DECIMAL(8,2),
    hr_value           DECIMAL(8,2),
    rr_value           DECIMAL(8,2),
    pao2_value         DECIMAL(8,2),
    fio2_value         DECIMAL(8,4),
    ph_value           DECIMAL(8,4),
    sodium_value       DECIMAL(10,2),
    potassium_value    DECIMAL(8,2),
    creatinine_value   DECIMAL(12,4),
    hematocrit_value   DECIMAL(8,2),
    wbc_value          DECIMAL(10,2),
    gcs_value          INT,
    acute_renal_failure CHAR(1)     DEFAULT '0',

    predicted_mortality DECIMAL(8,6),  -- 0-1；缺项时 NULL，不写默认值
    missing_item_count INT          NOT NULL,
    missing_item_codes VARCHAR(765),

    -- 版本化三列（§5.1、§13.5）
    algorithm_version  VARCHAR(96)  NOT NULL,   -- apache2_1985
    window_rule        VARCHAR(384) NOT NULL,   -- first_24h_worst / admission
    baseline_rule      VARCHAR(384) NOT NULL,   -- 本评分无基线概念，填 not_applicable

    load_batch         VARCHAR(96)  NOT NULL,
    tenant_id          VARCHAR(96),
    del_flag           CHAR(1)      DEFAULT '0',
    del_by             VARCHAR(96),
    del_time           TIMESTAMP,
    create_by          VARCHAR(96),
    create_time        TIMESTAMP,
    update_by          VARCHAR(96),
    update_time        TIMESTAMP,
    sort_no            INT,
    status             VARCHAR(48),

    CONSTRAINT pk_derived_apache2 PRIMARY KEY (id),
    CONSTRAINT uq_derived_apache2_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch)
);

COMMENT ON TABLE zing_ccr_db_prod.derived_apache2 IS 'APACHE II 评分（12 项生理分逐列保留，供与 doctor 记录逐项核对）';
COMMENT ON COLUMN zing_ccr_db_prod.derived_apache2.score_time IS '评分窗口起点=入科时间；装载时刻见 create_time';
COMMENT ON COLUMN zing_ccr_db_prod.derived_apache2.gcs_score IS '15-GCS 线性映射；与 SOFA 的 5 档不同，不可互换';
COMMENT ON COLUMN zing_ccr_db_prod.derived_apache2.creatinine_score IS '已含急性肾衰加倍（ARF 时基础分×2）';
COMMENT ON COLUMN zing_ccr_db_prod.derived_apache2.predicted_mortality IS '院内死亡预测；缺项时为 NULL，不写默认值';
COMMENT ON COLUMN zing_ccr_db_prod.derived_apache2.baseline_rule IS 'APACHE II 无基线概念，固定填 not_applicable';

CREATE INDEX idx_derived_apache2_stay ON zing_ccr_db_prod.derived_apache2 (stay_id, score_time);
CREATE INDEX idx_derived_apache2_ver ON zing_ccr_db_prod.derived_apache2 (algorithm_version, load_batch);

-- ============ derived_fluid ============
-- 液体平衡（课题 2）。与 mysql/006 逐列一致，仅自增写法、索引外建与列注释方式不同。
-- 列含义与设计理由见 mysql 侧文件内注释，此处只补 DM 侧特有约束。
--
-- 【VARCHAR 按字节声明】本实例 LENGTH_IN_CHAR=0，中文按字节计。
-- MySQL 侧 missing_item_codes 为 255，故 DM 侧 765；三列版本号同理 ×3。
--
-- 【空桶不按 0 计入、不足时点写 NULL】
-- 这两条是课题 2 核心指标可比的前提，写在列注释里供复核者直接看到。
CREATE TABLE zing_ccr_db_prod.derived_fluid (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    stay_id             BIGINT        NOT NULL,
    -- 窗口起点 = 入科时间，与 derived_sofa 的 score_time 同构造
    score_time          TIMESTAMP     NOT NULL,

    -- 连续覆盖段的合计；三项都要，只存净值无法区分「大进大出」与「小进小出」
    intake_total_ml     DECIMAL(14,4),
    output_total_ml     DECIMAL(14,4),
    net_total_ml        DECIMAL(14,4),

    -- 轨迹三时点；数据不足时 NULL，不外推
    net_24h_ml          DECIMAL(14,4),
    net_48h_ml          DECIMAL(14,4),
    net_72h_ml          DECIMAL(14,4),

    -- 绝对值最大的那一日净平衡
    max_daily_net_ml    DECIMAL(14,4),
    first_negative_day  INT,
    overload_percent    DECIMAL(10,4),
    -- 计算过负荷时实际用到的体重，供复核百分比的分母
    weight_kg           DECIMAL(10,3),

    day_count           INT           NOT NULL,
    hours_covered       DECIMAL(10,2) NOT NULL,
    recorded_hours      DECIMAL(10,2),
    sparse_bucket_count INT           NOT NULL,

    missing_item_count  INT           NOT NULL,
    missing_item_codes  VARCHAR(765),   -- MySQL 255 × 3

    -- 版本化三列（§5.1、§13.5）
    algorithm_version   VARCHAR(96)   NOT NULL,   -- fluid_v1
    window_rule         VARCHAR(384)  NOT NULL,   -- icu_first_72h_daily_bucket_linear
    baseline_rule       VARCHAR(384)  NOT NULL,   -- admission_first_weight / none

    load_batch          VARCHAR(96)   NOT NULL,
    tenant_id           VARCHAR(96),
    del_flag            CHAR(1)       DEFAULT '0',
    del_by              VARCHAR(96),
    del_time            TIMESTAMP,
    create_by           VARCHAR(96),
    create_time         TIMESTAMP,
    update_by           VARCHAR(96),
    update_time         TIMESTAMP,
    sort_no             INT,
    status              VARCHAR(48),

    CONSTRAINT pk_derived_fluid PRIMARY KEY (id),
    CONSTRAINT uq_derived_fluid_ver
        UNIQUE (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch)
);

COMMENT ON TABLE zing_ccr_db_prod.derived_fluid IS '液体平衡（日桶从入科起连续切分，空桶中断，不足时点写 NULL）';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.stay_id IS 'dim_stay.id';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.score_time IS '窗口起点=入科时间，与 derived_sofa 同构造；装载时刻见 create_time';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.intake_total_ml IS '连续覆盖段入量合计 mL';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.output_total_ml IS '连续覆盖段出量合计 mL';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.net_total_ml IS '连续覆盖段净平衡=入-出；空桶不计 0，段被空桶中断';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.net_24h_ml IS '第 24 小时累积；不足 24 小时覆盖时为 NULL，不外推';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.net_48h_ml IS '第 48 小时累积；不足 48 小时覆盖时为 NULL，不外推';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.net_72h_ml IS '第 72 小时累积；不足 72 小时覆盖时为 NULL，不外推';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.max_daily_net_ml IS '单日净平衡绝对值最大者；负平衡优先';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.first_negative_day IS '首个日净平衡<0 的日序号(从1计)；从未为负时 NULL';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.overload_percent IS '累积平衡(L)/体重(kg)×100；体重不可用时 NULL，不代入默认体重';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.weight_kg IS '计算过负荷时实际用到的体重 kg；缺失时 NULL';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.day_count IS '可用日桶数；无可用日桶时为 0（非 NULL）';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.hours_covered IS '实际覆盖小时数之和；与 recorded_hours 差距大说明记录稀疏';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.recorded_hours IS '桶内首末记录时间跨度之和；远小于 hours_covered 说明记录稀疏';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.sparse_bucket_count IS '记录跨度过短的日桶个数，供 DQ 观察';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.missing_item_count IS '缺项数；每项都有具名编码，见 missing_item_codes';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.missing_item_codes IS '缺项清单；带计数的项形如 unit_not_volume_excluded:12';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.algorithm_version IS 'fluid_v1；换桶宽或截断方式必须换版本号';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.window_rule IS '含桶宽与摊分规则，如 icu_first_72h_24h_bucket_linear';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.baseline_rule IS '体重口径，如 admission_first_weight';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.load_batch IS '装载批次号，参与唯一键';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.del_flag IS '逻辑删除标记 0=有效';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.status IS '状态';
COMMENT ON COLUMN zing_ccr_db_prod.derived_fluid.window_rule IS '含桶宽与摊分规则；换口径必须换 algorithm_version';

CREATE INDEX idx_derived_fluid_stay ON zing_ccr_db_prod.derived_fluid (stay_id, score_time);
CREATE INDEX idx_derived_fluid_ver ON zing_ccr_db_prod.derived_fluid (algorithm_version, load_batch);
