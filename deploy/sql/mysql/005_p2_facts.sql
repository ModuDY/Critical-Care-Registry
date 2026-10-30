-- MariaDB/MySQL：P2 事实层 —— fact_observation（方案 §4.3）
--
-- 只实现 fact_observation：方案 §4.3 仅对这张表给了完整 DDL，
-- 其余 6 张只有文字规则、列清单未经确认，不臆造。见待确认事项 Q5。
--
-- MySQL 分区硬约束：分区列必须是每个唯一键的一部分。
-- 本表主键已含 item_time，满足要求（DM8 侧无此限制，但仍统一写法）。

CREATE TABLE ICU_CORE.fact_observation (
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
