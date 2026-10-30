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

CREATE TABLE ICU_DERIVED.derived_sofa (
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

COMMENT ON TABLE ICU_DERIVED.derived_sofa IS 'SOFA 评分（按算法版本并行保留，不覆盖历史）';
COMMENT ON COLUMN ICU_DERIVED.derived_sofa.sofa_total IS '总分；分项缺失时不做 0 填充';
COMMENT ON COLUMN ICU_DERIVED.derived_sofa.missing_item_count IS '缺失项数，DQ 6 判据（>=2 告警）';
COMMENT ON COLUMN ICU_DERIVED.derived_sofa.algorithm_version IS 'sofa_1996 / sofa2_2025，同一停留可并存';
COMMENT ON COLUMN ICU_DERIVED.derived_sofa.window_rule IS '如 24h-worst / first-24h / daily-worst，学术上不等价';
COMMENT ON COLUMN ICU_DERIVED.derived_sofa.baseline_rule IS '基线取值规则，肾项依赖肌酐基线定义';

-- 派生层最常按停留+版本取数，DQ 6 扫全表
CREATE INDEX idx_derived_sofa_stay ON ICU_DERIVED.derived_sofa (stay_id, score_time);
CREATE INDEX idx_derived_sofa_ver ON ICU_DERIVED.derived_sofa (algorithm_version, load_batch);
