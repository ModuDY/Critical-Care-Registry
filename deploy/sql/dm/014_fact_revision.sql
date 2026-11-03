-- DM8：修订层（方案 §4.3「修订层只回答当时记的是什么」）
--
-- 与 mysql/014_fact_revision.sql 逐列一致，仅方言差异：
--   1. AUTO_INCREMENT -> IDENTITY(1,1)
--   2. 表内 KEY / UNIQUE KEY -> 独立 CREATE INDEX 语句
--   3. 表注释 -> COMMENT ON TABLE
--
-- 【为什么没有 STG 落地表 —— 这是一处刻意的架构例外】
-- 设计依据详见 MySQL 侧脚本头部：四张 history 合计约 1,690 万行，
-- 落 STG 要占十几 GB，而它唯一用途是筛出约 130 万行旧值，
-- 等于为 8% 的结果付 100% 的存储与一次额外全表扫描。
-- 因此装载器直接按患者流式读源 history、内存中去重后写入本表，中间不落盘。
--
-- DM 的 VARCHAR 按字节声明（LENGTH_IN_CHAR=0 已实测），故中文列一律 ×3：
-- 255 对应 MySQL 侧的 255 字符，按 ×3 取 765。

CREATE TABLE zing_ccr_db_prod.fact_observation_revision (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    stay_id           BIGINT        NOT NULL,
    patient_id        BIGINT        NOT NULL,
    encounter_id      BIGINT        NOT NULL,
    item_id           BIGINT        NOT NULL,
    module            VARCHAR(48)   NOT NULL,
    item_time         TIMESTAMP     NOT NULL,
    record_time       TIMESTAMP,
    item_value        DECIMAL(12,4),
    item_json_value   VARCHAR(765),
    item_unit         VARCHAR(96),
    source_type       VARCHAR(48),
    superseded_time   TIMESTAMP,
    src_record_id     VARCHAR(96)   NOT NULL,
    del_flag          CHAR(1)       DEFAULT '0',
    load_batch        VARCHAR(96)   NOT NULL,
    CONSTRAINT pk_fact_observation_revision PRIMARY KEY (id)
);
COMMENT ON TABLE zing_ccr_db_prod.fact_observation_revision
    IS '观测修订层（仅被改写掉的旧值；统计须用 fact_observation）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_observation_revision.superseded_time
    IS '该版本被哪一次改写取代（同组下一个版本的 record_time）';

CREATE UNIQUE INDEX uq_fact_obs_rev_src
    ON zing_ccr_db_prod.fact_observation_revision (src_record_id, load_batch);
CREATE INDEX idx_fact_obs_rev_stay
    ON zing_ccr_db_prod.fact_observation_revision (stay_id, item_time);
CREATE INDEX idx_fact_obs_rev_item
    ON zing_ccr_db_prod.fact_observation_revision (item_id, item_time);
CREATE INDEX idx_fact_obs_rev_batch
    ON zing_ccr_db_prod.fact_observation_revision (load_batch);
