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

CREATE INDEX idx_fact_lab_enc_time ON zing_ccr_db_prod.fact_lab (encounter_id, check_time);
CREATE INDEX idx_fact_lab_item_time ON zing_ccr_db_prod.fact_lab (item_id, check_time);
CREATE INDEX idx_fact_lab_lis ON zing_ccr_db_prod.fact_lab (lis_item_code, check_time);
