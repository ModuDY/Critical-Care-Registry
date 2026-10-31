-- MariaDB/MySQL：STG 事件层 —— observe / io / measure（任务 T2.5）
-- 与 dm/007_stg_events.sql 逐列一致，仅自增写法、索引声明位置不同。
--
-- 取 _record 而非 _history 的实测依据见 DM 侧脚本头部：
-- _history = _record 全部当前值 + 被改写前的旧值，取它会让同一时点重复计数。
--
-- 与 DM 侧的差异只有两处：
-- 1. 自增：AUTO_INCREMENT 代替 IDENTITY(1,1)
-- 2. 索引写在表内 KEY / UNIQUE KEY，DM 需独立 CREATE INDEX 语句
-- 字符宽度两侧一致（MySQL 侧按字符数声明，DM 侧按字符×3 声明结果同为 1500，
--  见 §17.6 说明：本项目 DM 侧已按 ×3 换算，故此处写 500 与 DM 的 1500 对应）。

CREATE TABLE zing_ccr_db_prod.stg_observe_module_item_record (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(50),
    item_value        VARCHAR(500),
    item_json_value   VARCHAR(300),
    item_unit         VARCHAR(96),
    item_time         TIMESTAMP     NOT NULL,
    is_auto           CHAR(1)       DEFAULT '0',
    doc_record_id     VARCHAR(96),
    src_del_flag      CHAR(1)       DEFAULT '0',
    src_del_time      TIMESTAMP NULL,
    load_batch        VARCHAR(96)   NOT NULL,
    create_time       TIMESTAMP NULL,
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP NULL,
    create_by         VARCHAR(32),
    update_by         VARCHAR(32),
    update_time       TIMESTAMP NULL,
    sort_no           INT,
    status            VARCHAR(16),
    PRIMARY KEY (id),
    UNIQUE KEY uq_stg_observe_src (src_record_id, load_batch),
    KEY idx_stg_observe_item_time (item_time),
    KEY idx_stg_observe_patient (src_patient_id, item_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：观测/监测记录（源 patient_observe_module_item_record，取 _record 当前值）';

CREATE TABLE zing_ccr_db_prod.stg_io_module_item_record (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(96),
    item_value        VARCHAR(96),
    item_json_value   VARCHAR(255),
    item_unit         VARCHAR(90),
    item_time         TIMESTAMP NULL,
    item_remark       VARCHAR(96),
    item_out_remark   VARCHAR(96),
    drainage_remark   VARCHAR(500),
    is_auto           CHAR(1)       DEFAULT '0',
    record_type       VARCHAR(96),
    src_del_flag      CHAR(1)       DEFAULT '0',
    src_del_time      TIMESTAMP NULL,
    load_batch        VARCHAR(96)   NOT NULL,
    create_time       TIMESTAMP NULL,
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP NULL,
    create_by         VARCHAR(32),
    update_by         VARCHAR(32),
    update_time       TIMESTAMP NULL,
    sort_no           INT,
    status            VARCHAR(16),
    PRIMARY KEY (id),
    UNIQUE KEY uq_stg_io_src (src_record_id, load_batch),
    KEY idx_stg_io_item_time (item_time),
    KEY idx_stg_io_patient (src_patient_id, item_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：出入量记录（源 patient_io_module_item_record，取 _record 当前值）';

CREATE TABLE zing_ccr_db_prod.stg_measure_module_item_record (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(50),
    item_value        VARCHAR(500),
    item_json_value   VARCHAR(500),
    item_unit         VARCHAR(96),
    item_time         TIMESTAMP     NOT NULL,
    is_auto           CHAR(1)       DEFAULT '0',
    doc_record_id     VARCHAR(96),
    src_del_flag      CHAR(1)       DEFAULT '0',
    src_del_time      TIMESTAMP NULL,
    load_batch        VARCHAR(96)   NOT NULL,
    create_time       TIMESTAMP NULL,
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP NULL,
    create_by         VARCHAR(32),
    update_by         VARCHAR(32),
    update_time       TIMESTAMP NULL,
    sort_no           INT,
    status            VARCHAR(16),
    PRIMARY KEY (id),
    UNIQUE KEY uq_stg_measure_src (src_record_id, load_batch),
    KEY idx_stg_measure_item_time (item_time),
    KEY idx_stg_measure_patient (src_patient_id, item_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：措施记录（源 patient_measure_module_item_record，取 _record 当前值）';
