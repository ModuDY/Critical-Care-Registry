-- MariaDB/MySQL：STG 管线与检验层 —— crrt / ecmo / abs / lis（任务 T2.5）
-- 与 dm/008_stg_pipeline_lab.sql 逐列一致；取 _record 的实测依据见 DM 侧文件头。

CREATE TABLE zing_ccr_db_prod.stg_crrt_module_item_record (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    computer_record_id VARCHAR(96)  NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(96),
    item_value        VARCHAR(30),
    item_json_value   VARCHAR(300),
    item_time         TIMESTAMP NULL,
    item_unit         VARCHAR(30),
    record_type       VARCHAR(96),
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
    UNIQUE KEY uq_stg_crrt_src (src_record_id, load_batch),
    KEY idx_stg_crrt_time (item_time),
    KEY idx_stg_crrt_patient (src_patient_id, item_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：CRRT 小时参数（源 patient_crrt_module_item_record，取 _record 当前值）';

CREATE TABLE zing_ccr_db_prod.stg_ecmo_module_item_record (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    computer_record_id VARCHAR(96)  NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(96),
    item_value        VARCHAR(30),
    item_json_value   VARCHAR(300),
    item_time         TIMESTAMP NULL,
    item_unit         VARCHAR(30),
    record_type       VARCHAR(96),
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
    UNIQUE KEY uq_stg_ecmo_src (src_record_id, load_batch),
    KEY idx_stg_ecmo_time (item_time),
    KEY idx_stg_ecmo_patient (src_patient_id, item_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：ECMO 小时参数（源 patient_ecmo_module_item_record，取 _record 当前值）';

CREATE TABLE zing_ccr_db_prod.stg_abs_record_item (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_abs_record_id VARCHAR(96)   NOT NULL,
    sample_time       TIMESTAMP NULL,
    record_no         VARCHAR(255),
    -- 上级单的患者标识。源明细表 21 列里没有 patient_id，只能由上级
    -- patient_abs_record 铺平；不铺平的话事实层要么再关联一次无索引的源表，
    -- 要么整段丢失患者维度。
    src_patient_id    VARCHAR(96),
    -- 上级单同号多行时不同患者的数量。实测 114 个重复 record_no 中
    -- 114 个（100%）患者不一致——同一单号被多个患者共用，是源数据缺陷。
    -- 记下这个数而不是只取一个 MAX(patient_id)：后者会把明细静默归到
    -- 错误患者，且不报错。>1 时事实层必须隔离，交由源系统核查。
    abs_patient_count INT,
    depart_code       VARCHAR(96),
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(50),
    item_value        VARCHAR(500),
    item_unit         VARCHAR(96),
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
    UNIQUE KEY uq_stg_abs_src (src_record_id, load_batch),
    KEY idx_stg_abs_time (sample_time),
    KEY idx_stg_abs_record (src_abs_record_id, sample_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：血气分析明细（源 patient_abs_record_item；时间来自上级 simple_time）';

CREATE TABLE zing_ccr_db_prod.stg_patient_info_lis_item (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    in_hospital_no    VARCHAR(96),
    in_hospital_serial_no VARCHAR(96),
    lis_code          VARCHAR(96),
    lis_item_code     VARCHAR(96),
    lis_item_name     VARCHAR(255),
    lis_item_result   VARCHAR(255),
    lis_item_alarm_flag VARCHAR(96),
    lis_item_unit     VARCHAR(96),
    lis_item_low_value VARCHAR(96),
    lis_item_height_value VARCHAR(96),
    check_time        TIMESTAMP NULL,
    save_time         TIMESTAMP NULL,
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
    UNIQUE KEY uq_stg_lis_src (src_record_id, load_batch),
    KEY idx_stg_lis_time (check_time),
    KEY idx_stg_lis_hosp (in_hospital_no, check_time),
    -- 【按批号必须能走索引】uq_stg_lis_src 把 load_batch 放在第二列，
    -- 因此 WHERE load_batch = ? 用不上它。而本表是 STG 里唯一按 code 分三片
    -- 抽取的表，每片都要「按批号清理 + 按批号游标读取」，共 6 次；
    -- 表满后是 350 万行，没有这个索引每次都是全表扫。
    -- 实测：缺此索引时分片抽取第一批就 Socket error。
    KEY idx_stg_lis_batch (load_batch, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：检验报告明细（源 patient_info_lis_item；全院级，ICU 过滤在 CORE 层做）';
