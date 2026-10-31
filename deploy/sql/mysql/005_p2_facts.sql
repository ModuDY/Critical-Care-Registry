-- MariaDB/MySQL：P2 事实层 —— fact_observation（方案 §4.3）
--
-- 只实现 fact_observation：方案 §4.3 仅对这张表给了完整 DDL，
-- 其余 6 张只有文字规则、列清单未经确认，不臆造。见待确认事项 Q5。
--
-- MySQL 分区硬约束：分区列必须是每个唯一键的一部分。
-- 本表主键已含 item_time，满足要求（DM8 侧无此限制，但仍统一写法）。

CREATE TABLE zing_ccr_db_prod.fact_observation (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    item_value      DECIMAL(12,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    source_type     VARCHAR(16)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id),
    KEY idx_fact_obs_item_time (item_id, item_time),
    KEY idx_fact_obs_stay_time (stay_id, item_time),
    KEY idx_fact_obs_encounter (encounter_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='观测事实（observe/measure/crrt/ecmo 当前值）'
PARTITION BY RANGE (item_time) (
    PARTITION p_2024h2 VALUES LESS THAN ('2025-01-01 00:00:00'),
    PARTITION p_2025   VALUES LESS THAN ('2026-01-01 00:00:00'),
    PARTITION p_2026   VALUES LESS THAN ('2027-01-01 00:00:00'),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

-- ============ fact_lab ============
-- 列契约 §2.1：复用 fact_observation 骨架，但
--   1. 无 stay_id —— 检验是住院级，停留归属由研究视图按
--      encounter_id + check_time + 出入科时间分配（方案 §4.4 规则 4）。
--      直接落 stay_id 会把「入 ICU 前的基线检验」强行塞进某个停留，
--      而基线肌酐正是 KDIGO 分期最敏感的一步。
--   2. check_time 替代 item_time。
--   3. 增 raw_value / comparator / parse_status / lis_item_code。
--
-- 不分区：方案 §13.4 要求容量按 ICU 白名单实测行数估算，
-- ICU 相关 LIS 规模在百万级而非亿级，分区收益不足以承担维护成本。
CREATE TABLE zing_ccr_db_prod.fact_lab (
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    check_time      TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    -- 解析后的数值部分；非数值或不可无损存储时为 NULL（见 parse_status）
    item_value      DECIMAL(12,4),
    -- 文本结果原文（阳性/阴性/描述）；数值型为 NULL，避免同一信息写两处
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    -- 源值原文，长度与源列 varchar(500) 对齐。永不修剪：
    -- 审计要看的是源里究竟写了什么，包括 "<0.01" 的符号与前后空格。
    raw_value       VARCHAR(500),
    -- 关系符：'<' / '<=' / '>' / '>='；无符号为 NULL。
    -- 判据见 LabComparator：<0.01 的数值是边界值而非精确测量值。
    comparator      VARCHAR(2),
    -- 解析状态，取值域见 LabParseStatus。这一列是本表的可靠性核心：
    -- 没有它，item_value 为 NULL 时无法区分「源里没有」「文本结果」「格式坏了」
    parse_status    VARCHAR(16),
    -- LIS 项目编码。与 item_id 并存：item_id 走本地字典归一，
    -- lis_item_code 保留源侧编码，便于与 LIS 原始系统对账
    lis_item_code   VARCHAR(64),
    source_type     VARCHAR(16)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    PRIMARY KEY (encounter_id, item_id, check_time, source_type, src_record_id),
    KEY idx_fact_lab_enc_time (encounter_id, check_time),
    KEY idx_fact_lab_item_time (item_id, check_time),
    KEY idx_fact_lab_lis (lis_item_code, check_time),
    -- 取值域约束：只允许 LabParseStatus / LabComparator 枚举内的值。
    -- 留自由文本的话，后续加一个拼写变体就会让下游过滤条件静默漏掉那一类。
    CONSTRAINT ck_fact_lab_comparator
        CHECK (comparator IS NULL OR comparator IN ('<', '<=', '>', '>=')),
    CONSTRAINT ck_fact_lab_parse_status
        CHECK (parse_status IS NULL OR parse_status IN
            ('numeric', 'below_limit', 'above_limit', 'text', 'empty',
             'overflow_scale', 'overflow_range'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检验事实（原始值与解析结果并存）';
