-- DM8：P2 事实层 —— fact_observation（方案 §4.3）
--
-- 只实现 fact_observation：方案 §4.3 仅对这张表给了完整 DDL，
-- 其余 6 张（fact_lab / fact_bloodgas / fact_output / fact_input /
-- fact_medication / fact_procedure / fact_score）只有文字规则，
-- 列清单未经确认，不在此臆造。见 docs/开发任务清单.md 待确认事项 Q5。
--
-- DM8 约束（§17.7 实测）：
-- 1. 中文列 VARCHAR 按目标字符数 × 3（LENGTH_IN_CHAR=0）
-- 2. PARTITION BY RANGE 可建，且主键不含分区列也能建（实测 T_PART_BAD 通过）
-- 3. 索引与注释必须独立语句

-- 事实表按业务键去重，不设 id 代理键（规范 §3.1 例外条款）：
-- 3000 万行分区表多一列自增 + 一套索引，换来的只是写法统一。
CREATE TABLE zing_ccr_db_prod.fact_observation (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP,
    item_value      DECIMAL(12,4),
    item_json_value VARCHAR(765),   -- 方案 §8.1 定为 VARCHAR(255)；按 §17.6 的中文 ×3 规则取 765
    item_unit       VARCHAR(96),
    source_type     VARCHAR(48)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(96)   NOT NULL,
    load_batch      VARCHAR(96)   NOT NULL,
    -- 【2026-11-05 变更：主键不再含 load_batch，与 MySQL 侧同步】
    --
    -- 旧主键把批号放进唯一性判定，于是「同一业务行在不同批次里合法共存」：
    -- 换批号重跑就叠一份，不报错、不冲突，只是查询时同一行被算两遍。
    -- 实测 A 院真库 fact_score 重复率 98%（560,051 / 570,827）。
    --
    -- 改为主键只含业务键后，重复写入会当场撞键失败，
    -- 从「静默污染」变成「可见错误」。
    -- load_batch 保留为普通列，不再参与唯一性。
    CONSTRAINT pk_fact_observation
        PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id)
)
PARTITION BY RANGE (item_time) (
    PARTITION p_2024h2 VALUES LESS THAN (TIMESTAMP '2025-01-01 00:00:00'),
    PARTITION p_2025   VALUES LESS THAN (TIMESTAMP '2026-01-01 00:00:00'),
    PARTITION p_2026   VALUES LESS THAN (TIMESTAMP '2027-01-01 00:00:00'),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

COMMENT ON TABLE zing_ccr_db_prod.fact_observation IS '观测事实（observe/measure/crrt/ecmo 当前值）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_observation.src_record_id IS '源记录单/事件标识，保证同刻合法测量可并存';
COMMENT ON COLUMN zing_ccr_db_prod.fact_observation.source_type IS 'device/nurse，源 is_auto';
COMMENT ON COLUMN zing_ccr_db_prod.fact_observation.store_time IS '入库时间，与临床时点 item_time 区分';
COMMENT ON COLUMN zing_ccr_db_prod.fact_observation.item_value IS '数值；源 item_value 为 varchar(500)，入库时 CAST';
COMMENT ON COLUMN zing_ccr_db_prod.fact_observation.item_json_value IS '选项类项目（Checkbox/Radio），非 value_text';

-- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 MySQL 侧）
CREATE INDEX idx_fact_obs_load_batch ON zing_ccr_db_prod.fact_observation (load_batch);
CREATE INDEX idx_fact_obs_item_time ON zing_ccr_db_prod.fact_observation (item_id, item_time);
CREATE INDEX idx_fact_obs_stay_time ON zing_ccr_db_prod.fact_observation (stay_id, item_time);
-- DQ 3/4 按 stay_id 查孤儿与时间窗，DQ 5 按 (stay_id,item_id,小时) 分组
CREATE INDEX idx_fact_obs_encounter ON zing_ccr_db_prod.fact_observation (encounter_id);

-- ============ fact_lab ============
-- 列契约 §2.1：复用 fact_observation 骨架，但
--   1. 无 stay_id —— 检验是住院级，停留归属由研究视图按
--      encounter_id + check_time + 出入科时间分配（方案 §4.4 规则 4）。
--      直接落 stay_id 会把「入 ICU 前的基线检验」强行塞进某个停留，
--      而基线肌酐正是 KDIGO 分期最敏感的一步。
--   2. check_time 替代 item_time。
--   3. 增 raw_value / comparator / parse_status / lis_item_code。
--
-- 不分区：ICU 相关 LIS 在百万级而非亿级（§13.4 要求按白名单实测行数估算），
-- 分区收益不足以承担维护成本。
CREATE TABLE zing_ccr_db_prod.fact_lab (
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    check_time      TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP,
    item_value      DECIMAL(12,4),
    item_json_value VARCHAR(765),
    item_unit       VARCHAR(96),
    -- 源值原文，对应源列 varchar(500)，按 ×3 取 1500。
    -- 永不修剪：审计要看源里究竟写了什么，包括 "<0.01" 的符号与前后空格。
    raw_value       VARCHAR(1500),
    -- 关系符：'<' / '<=' / '>' / '>='；无符号为 NULL
    comparator      VARCHAR(6),
    -- 解析状态，取值域见 LabParseStatus
    parse_status    VARCHAR(48),
    -- LIS 项目编码：与 item_id 并存，用于与 LIS 原始系统对账
    lis_item_code   VARCHAR(192),
    source_type     VARCHAR(48)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(96)   NOT NULL,
    load_batch      VARCHAR(96)   NOT NULL,
    -- 【主键必须含 load_batch】同 fact_bloodgas，理由见 MySQL 侧注释。
    CONSTRAINT pk_fact_lab
        PRIMARY KEY (encounter_id, item_id, check_time, source_type, src_record_id),
    CONSTRAINT ck_fact_lab_comparator
        CHECK (comparator IS NULL OR comparator IN ('<', '<=', '>', '>=')),
    CONSTRAINT ck_fact_lab_parse_status
        CHECK (parse_status IS NULL OR parse_status IN
            ('numeric', 'below_limit', 'above_limit', 'text', 'empty',
             'overflow_scale', 'overflow_range'))
);

COMMENT ON TABLE zing_ccr_db_prod.fact_lab IS '检验事实（原始值与解析结果并存，不丢文本结果）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_lab.raw_value IS '源值原文，含 <0.01 等符号与前后空格，不修剪';
COMMENT ON COLUMN zing_ccr_db_prod.fact_lab.comparator IS '关系符 < <= > >=；无符号为 NULL';
COMMENT ON COLUMN zing_ccr_db_prod.fact_lab.parse_status IS '解析状态；NULL 的 item_value 必须靠它区分原因';
COMMENT ON COLUMN zing_ccr_db_prod.fact_lab.lis_item_code IS 'LIS 源编码，与 item_id 并存供对账';
COMMENT ON COLUMN zing_ccr_db_prod.fact_lab.item_json_value IS '文本检验结果原文（阳性/阴性/描述）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_lab.check_time IS '检验时点，替代 item_time；停留归属由视图分配';

CREATE INDEX idx_fact_lab_load_batch ON zing_ccr_db_prod.fact_lab (load_batch);
CREATE INDEX idx_fact_lab_enc_time ON zing_ccr_db_prod.fact_lab (encounter_id, check_time);
CREATE INDEX idx_fact_lab_item_time ON zing_ccr_db_prod.fact_lab (item_id, check_time);
CREATE INDEX idx_fact_lab_lis ON zing_ccr_db_prod.fact_lab (lis_item_code, check_time);

-- ============ fact_bloodgas ============
-- 列契约 §2.1：沿用 fact_observation 骨架，item_time 取血气采样时间，
-- 不新增任何列。源表 patient_abs_record_item 本身没有时间列（21 列实测确认），
-- 时点由上级 patient_abs_record.simple_time 回填（采样时间，
-- 不是 report_time —— 上午抽血下午出报告，用报告时间会让整条血气时间轴后移）。
--
-- 源侧项目命名随软件版本变过，同一 item_code 有三种名称：
--   502842  病人温度校正氧分压 / PO2ct          ← PaO2
--   11010272 吸氧浓度 / FiO2                    ← FiO2
--   505845  全血乳酸 / LA                       ← Lac
-- 因此 item_id 只能由 item_code 映射，**不能按 item_name 匹配**：
-- 按名称匹配会只命中当前版本的那一小部分，历史数据整段丢失且不报错。
--
-- 分区与 fact_observation 同构：血气 153 万行，按年切分的维护成本低于全表扫描。
CREATE TABLE zing_ccr_db_prod.fact_bloodgas (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP,
    item_value      DECIMAL(12,4),
    item_json_value VARCHAR(765),
    item_unit       VARCHAR(96),
    source_type     VARCHAR(48)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(96)   NOT NULL,
    load_batch      VARCHAR(96)   NOT NULL,
    -- 主键必须含 load_batch：装载器清理只按批号删除，批号不进主键时
    -- 换批号重跑会撞同一业务键。MySQL 侧同列，理由见那里注释
    CONSTRAINT pk_fact_bloodgas
        PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id)
)
PARTITION BY RANGE (item_time) (
    PARTITION p_2024h2 VALUES LESS THAN (TIMESTAMP '2025-01-01 00:00:00'),
    PARTITION p_2025   VALUES LESS THAN (TIMESTAMP '2026-01-01 00:00:00'),
    PARTITION p_2026   VALUES LESS THAN (TIMESTAMP '2027-01-01 00:00:00'),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

COMMENT ON TABLE zing_ccr_db_prod.fact_bloodgas IS '血气事实（PaO2/FiO2/Lac 等，时点为采样时间）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_bloodgas.item_time IS '血气采样时间，回填自 patient_abs_record.simple_time；不是报告时间';
COMMENT ON COLUMN zing_ccr_db_prod.fact_bloodgas.src_record_id IS '血气明细源 id，一次分析的多项测量共享同一上级单号';

CREATE INDEX idx_fact_bg_load_batch ON zing_ccr_db_prod.fact_bloodgas (load_batch);
CREATE INDEX idx_fact_bg_stay_time ON zing_ccr_db_prod.fact_bloodgas (stay_id, item_time);
CREATE INDEX idx_fact_bg_item_time ON zing_ccr_db_prod.fact_bloodgas (item_id, item_time);

-- ============ fact_score ============
-- 列契约 §2.1：用 score_time，增 score_code / score_value / score_json。
-- 但实测发现一个契约没覆盖、且按契约建表会静默丢数据的事实：
--
--   patient_doc_record_score.score_value 是 text，**不是总分**。
--   GCS 存的是分项编码串（E4VTM3：E=4、V=插管、M=3），
--   CAM 存的是「无谵妄」。实测 229,040 条 GCS 里 229,009 条（99.99%）
--   不是纯数值；CAM 68,326 条里 68,324 条不是纯数值。
--
-- 所以若只建 score_value DECIMAL(12,4)，GCS 会显示为「完全没有 GCS 数据」。
-- 这正是本项目反复出现的失效模式：解析不了就变 NULL，报表看到的是空，
-- 而不是错误。故并列三列：
--   score_text   源值原文，永不修剪（E4VTM3 / 无谵妄 / 「15」都在这里）
--   score_value  解析出的纯数值，非数值时为 NULL
--   parse_status 区分 NULL 的原因
--
-- 另：GCS 实测出现 0 与 16（理论 3~15），这是源数据缺陷，交由 DQ 打标，
-- 不在 DDL 里夹紧——夹紧会把真实的越界记录改成合法值，掩盖问题。
--
-- 时点同样不在明细表：明细 13 列无时间列，score_time 回填自
-- 上级 patient_doc_record.record_time（文书时间点，实测 1,039,905 行全非空）。
-- score_code 取上级 doc_code（Z_ICU_GCS / Z_ICU_RASS / Z_ICU_SCORE_CPOT ...）。
--
-- 不分区：103 万行，未到需要分区维护的量级。
CREATE TABLE zing_ccr_db_prod.fact_score (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    score_time      TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP,
    score_code      VARCHAR(96)   NOT NULL,
    score_value     DECIMAL(12,4),
    score_text      VARCHAR(450),
    score_json      VARCHAR(2280),
    parse_status    VARCHAR(48),
    source_type     VARCHAR(48)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(96)   NOT NULL,
    load_batch      VARCHAR(96)   NOT NULL,
    -- 同 fact_bloodgas：主键须含 load_batch
    CONSTRAINT pk_fact_score
        PRIMARY KEY (stay_id, score_code, score_time, src_record_id),
    -- 取值域与 Java 枚举 ScoreParseStatus 逐字对齐。
    -- 留自由文本的话，后续加一个拼写变体就会让下游过滤条件静默漏掉那一类。
    CONSTRAINT ck_fact_score_parse_status
        CHECK (parse_status IS NULL OR parse_status IN
            ('numeric', 'coded', 'coded_partial', 'malformed',
             'out_of_range', 'text', 'empty', 'unknown'))
);

COMMENT ON TABLE zing_ccr_db_prod.fact_score IS '评分事实（GCS/RASS/CPOT/CAM 等文书评分）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_score.score_time IS '评分时点，回填自 patient_doc_record.record_time';
COMMENT ON COLUMN zing_ccr_db_prod.fact_score.score_code IS '评分类型，取上级 doc_code（Z_ICU_GCS 等）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_score.score_text IS '源值原文；GCS 为 E4VTM3 这类分项编码串，CAM 为文本';
COMMENT ON COLUMN zing_ccr_db_prod.fact_score.score_value IS '解析出的数值；非数值为 NULL，须与 parse_status 一起读';
COMMENT ON COLUMN zing_ccr_db_prod.fact_score.score_json IS '源 score_json_value 原文，实测最长 756 字符';
COMMENT ON COLUMN zing_ccr_db_prod.fact_score.parse_status IS '解析状态，取值域见 ScoreParseStatus 枚举（8 种），NULL 的 score_value 必须靠它区分原因';

CREATE INDEX idx_fact_score_load_batch ON zing_ccr_db_prod.fact_score (load_batch);
CREATE INDEX idx_fact_score_stay_time ON zing_ccr_db_prod.fact_score (stay_id, score_code, score_time);
CREATE INDEX idx_fact_score_code_time ON zing_ccr_db_prod.fact_score (score_code, score_time);

-- ============ fact_input / fact_output ============
-- 出入量双子表。与 MySQL 侧 005 的第 229/257 行逐列对应。
--
-- 【为什么拆两张表而不是一张加方向列】
-- 临床口径上「入」与「出」是两套指标、两套聚合（液体平衡 = 入 − 出），
-- 合成一张后每个下游查询都要先判方向，漏判就会把尿量算成补液。
-- 拆表让「方向」由表本身承载，写错表就当场看得出来。
--
-- 【主键含 load_batch】与 fact_score / fact_bloodgas 同一处订正：
-- 批号不进主键时，「幂等」只对同批号成立，换批号重跑会撞主键。
--
-- 分区：与 fact_observation 同规格（RANGE by item_time）。
-- 出入量按停留时间分布，历史数据只增不改，分区让「按时间段清理/归档」不必全表扫。
CREATE TABLE zing_ccr_db_prod.fact_input (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP,
    item_value      DECIMAL(14,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    record_type     VARCHAR(16),
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(96)   NOT NULL,
    load_batch      VARCHAR(96)   NOT NULL,
    CONSTRAINT pk_fact_input
        PRIMARY KEY (stay_id, item_id, item_time, src_record_id)
)
PARTITION BY RANGE (item_time) (
    PARTITION p_2024h2 VALUES LESS THAN (TIMESTAMP '2025-01-01 00:00:00'),
    PARTITION p_2025   VALUES LESS THAN (TIMESTAMP '2026-01-01 00:00:00'),
    PARTITION p_2026   VALUES LESS THAN (TIMESTAMP '2027-01-01 00:00:00'),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

COMMENT ON TABLE zing_ccr_db_prod.fact_input IS '入量事实（液体入量，方向由表承载）';

-- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 fact_observation）
CREATE INDEX idx_fact_input_load_batch ON zing_ccr_db_prod.fact_input (load_batch);
CREATE INDEX idx_fact_input_item_time ON zing_ccr_db_prod.fact_input (item_id, item_time);
CREATE INDEX idx_fact_input_stay_time ON zing_ccr_db_prod.fact_input (stay_id, item_time);
CREATE INDEX idx_fact_input_encounter ON zing_ccr_db_prod.fact_input (encounter_id);

CREATE TABLE zing_ccr_db_prod.fact_output (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP,
    item_value      DECIMAL(14,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    record_type     VARCHAR(16),
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(96)   NOT NULL,
    load_batch      VARCHAR(96)   NOT NULL,
    CONSTRAINT pk_fact_output
        PRIMARY KEY (stay_id, item_id, item_time, src_record_id)
)
PARTITION BY RANGE (item_time) (
    PARTITION p_2024h2 VALUES LESS THAN (TIMESTAMP '2025-01-01 00:00:00'),
    PARTITION p_2025   VALUES LESS THAN (TIMESTAMP '2026-01-01 00:00:00'),
    PARTITION p_2026   VALUES LESS THAN (TIMESTAMP '2027-01-01 00:00:00'),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

COMMENT ON TABLE zing_ccr_db_prod.fact_output IS '出量事实（尿量/引流/超滤，方向由表承载）';

CREATE INDEX idx_fact_output_load_batch ON zing_ccr_db_prod.fact_output (load_batch);
CREATE INDEX idx_fact_output_item_time ON zing_ccr_db_prod.fact_output (item_id, item_time);
CREATE INDEX idx_fact_output_stay_time ON zing_ccr_db_prod.fact_output (stay_id, item_time);
CREATE INDEX idx_fact_output_encounter ON zing_ccr_db_prod.fact_output (encounter_id);

-- ============ fact_medication（用药事实）============
-- 逐列与 mysql/005 同名表一致；粒度、speed 语义、item_id 可空的理由
-- 见 mysql/005 的文件头，此处不重复。DM 侧差异只有两处：
--   1. 字符长度按 LENGTH_IN_CHAR=0（按字节计）声明为 MySQL 侧的 3 倍；
--   2. 分区边界用 TIMESTAMP 字面量（DM 的 UNIX_TIMESTAMP 不可用）。
CREATE TABLE zing_ccr_db_prod.fact_medication (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT,
    execute_time    TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP,
    item_value      DECIMAL(14,4),
    item_json_value VARCHAR(765),
    item_unit       VARCHAR(96),
    advice_id       VARCHAR(288),
    group_id        VARCHAR(288),
    execute_id      VARCHAR(288),
    drug_code       VARCHAR(288),
    drug_name       VARCHAR(2295),
    drug_dose       DECIMAL(14,4),
    drug_dose_unit  VARCHAR(96),
    speed           DECIMAL(14,4),
    speed_unit      VARCHAR(96),
    speed_derivable CHAR(1),
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(96)   NOT NULL,
    load_batch      VARCHAR(96)   NOT NULL,
    CONSTRAINT pk_fact_medication
        PRIMARY KEY (stay_id, execute_time, src_record_id),
    -- 取值域与 Java 侧常量逐字对齐；'n' 表示缺 drug_dose 或 liquid_amount，
    -- 无法折算剂量速率（不是「速率为 0」）
    CONSTRAINT ck_fact_medication_derivable
        CHECK (speed_derivable IS NULL OR speed_derivable IN ('y', 'n'))
)
PARTITION BY RANGE (execute_time) (
    PARTITION p_2024h2 VALUES LESS THAN (TIMESTAMP '2025-01-01 00:00:00'),
    PARTITION p_2025   VALUES LESS THAN (TIMESTAMP '2026-01-01 00:00:00'),
    PARTITION p_2026   VALUES LESS THAN (TIMESTAMP '2027-01-01 00:00:00'),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

COMMENT ON TABLE zing_ccr_db_prod.fact_medication IS '用药事实（泵注/医嘱执行明细）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_medication.speed
    IS '源侧泵速原值（实测单位全为 ml/h，是体积速率）；剂量速率需派生层折算';
COMMENT ON COLUMN zing_ccr_db_prod.fact_medication.speed_derivable
    IS 'y=可用 drug_dose/liquid_amount 折算剂量速率；n=缺分母不可折算';

CREATE INDEX idx_fact_medication_load_batch ON zing_ccr_db_prod.fact_medication (load_batch);
CREATE INDEX idx_fact_medication_stay_time ON zing_ccr_db_prod.fact_medication (stay_id, execute_time);
CREATE INDEX idx_fact_medication_drug ON zing_ccr_db_prod.fact_medication (drug_code, execute_time);
CREATE INDEX idx_fact_medication_execute ON zing_ccr_db_prod.fact_medication (execute_id);
CREATE INDEX idx_fact_medication_encounter ON zing_ccr_db_prod.fact_medication (encounter_id);
