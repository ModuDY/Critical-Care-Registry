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
CREATE TABLE ICU_CORE.fact_observation (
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

COMMENT ON TABLE ICU_CORE.fact_observation IS '观测事实（observe/measure/crrt/ecmo 当前值）';
COMMENT ON COLUMN ICU_CORE.fact_observation.src_record_id IS '源记录单/事件标识，保证同刻合法测量可并存';
COMMENT ON COLUMN ICU_CORE.fact_observation.source_type IS 'device/nurse，源 is_auto';
COMMENT ON COLUMN ICU_CORE.fact_observation.store_time IS '入库时间，与临床时点 item_time 区分';
COMMENT ON COLUMN ICU_CORE.fact_observation.item_value IS '数值；源 item_value 为 varchar(500)，入库时 CAST';
COMMENT ON COLUMN ICU_CORE.fact_observation.item_json_value IS '选项类项目（Checkbox/Radio），非 value_text';

CREATE INDEX idx_fact_obs_item_time ON ICU_CORE.fact_observation (item_id, item_time);
CREATE INDEX idx_fact_obs_stay_time ON ICU_CORE.fact_observation (stay_id, item_time);
-- DQ 3/4 按 stay_id 查孤儿与时间窗，DQ 5 按 (stay_id,item_id,小时) 分组
CREATE INDEX idx_fact_obs_encounter ON ICU_CORE.fact_observation (encounter_id);
