-- MariaDB/MySQL：P1 维表（dim_patient / dim_encounter / dim_stay / dim_item）。
-- 与 dm/004_p1_dims.sql 逐列一致，仅自增写法、索引内联与表选项不同。
-- 依据《工程方案》§5 的 DDL 与 §4.5 结局规则。

-- ============ dim_patient ============
CREATE TABLE zing_ccr_db_prod.dim_patient (
    id           BIGINT AUTO_INCREMENT NOT NULL,
    patient_hash CHAR(64)    NOT NULL,
    gender       VARCHAR(8),
    birth_year   SMALLINT,
    is_deceased  CHAR(1)     DEFAULT '0',
    tenant_id    VARCHAR(32),
    del_flag     CHAR(1)     DEFAULT '0',
    del_by       VARCHAR(32),
    del_time     TIMESTAMP NULL,
    create_by    VARCHAR(32),
    create_time  TIMESTAMP NULL,
    update_by    VARCHAR(32),
    update_time  TIMESTAMP NULL,
    sort_no      INT,
    status       VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_dim_patient_hash UNIQUE (patient_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='患者维度（HMAC 脱敏）';

-- ============ dim_encounter ============
-- 不用 serial_no 生成住院标识：§1.4 结论四实测它一半 UUID 一半数字，
-- 按它 join 只能匹配上新格式那一半（3,606 / 6,615）。
CREATE TABLE zing_ccr_db_prod.dim_encounter (
    id                    BIGINT AUTO_INCREMENT NOT NULL,
    patient_id            BIGINT       NOT NULL,
    in_hospital_no        VARCHAR(64)  NOT NULL,
    in_hospital_serial_no VARCHAR(64),
    admit_time            TIMESTAMP NULL,
    discharge_time        TIMESTAMP NULL,
    discharge_type        VARCHAR(32),
    tenant_id             VARCHAR(32),
    del_flag              CHAR(1)      DEFAULT '0',
    del_by                VARCHAR(32),
    del_time              TIMESTAMP NULL,
    create_by             VARCHAR(32),
    create_time           TIMESTAMP NULL,
    update_by             VARCHAR(32),
    update_time           TIMESTAMP NULL,
    sort_no               INT,
    status                VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_dim_encounter_no UNIQUE (patient_id, in_hospital_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='住院维度（一次住院）';

-- ============ dim_stay ============
-- 行粒度是「一次 ICU 停留」，不是一次住院（§1.1 注 4）。
CREATE TABLE zing_ccr_db_prod.dim_stay (
    id               BIGINT AUTO_INCREMENT NOT NULL,
    patient_id       BIGINT       NOT NULL,
    encounter_id     BIGINT       NOT NULL,
    ward_code        VARCHAR(64),
    ward_name        VARCHAR(64),
    in_depart_time   TIMESTAMP    NOT NULL,
    out_depart_time  TIMESTAMP NULL,
    los_hours        DECIMAL(10,2),
    stay_seq         SMALLINT,
    admission_source VARCHAR(32),
    is_planned       CHAR(1)      DEFAULT '0',
    is_readmit_48h   CHAR(1)      DEFAULT '0',
    outcome          VARCHAR(20),
    is_finalized     CHAR(1)      DEFAULT '0',
    src_stay_id      VARCHAR(32),
    tenant_id        VARCHAR(32),
    del_flag         CHAR(1)      DEFAULT '0',
    del_by           VARCHAR(32),
    del_time         TIMESTAMP NULL,
    create_by        VARCHAR(32),
    create_time      TIMESTAMP NULL,
    update_by        VARCHAR(32),
    update_time      TIMESTAMP NULL,
    sort_no          INT,
    status           VARCHAR(16),
    PRIMARY KEY (id),
    -- 同一源停留不得出现两次（重跑必须幂等）
    UNIQUE KEY uq_dim_stay_src (src_stay_id),
    KEY idx_dim_stay_encounter (encounter_id),
    KEY idx_dim_stay_patient (patient_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='ICU 停留维度（行粒度=一次 ICU 停留）';

-- ============ dim_item ============
-- 唯一键 (source_module, item_code)：不同模块允许同名 item_code，
-- 拼在一起会串味（observe 的 HR 与 measure 的 HR 不是一回事）。
CREATE TABLE zing_ccr_db_prod.dim_item (
    id            BIGINT AUTO_INCREMENT NOT NULL,
    source_module VARCHAR(16)  NOT NULL,
    item_code     VARCHAR(64)  NOT NULL,
    item_name     VARCHAR(128),
    item_unit     VARCHAR(32),
    sign_code     VARCHAR(64),
    val_min       DECIMAL(12,2),
    val_max       DECIMAL(12,2),
    risk_min      DECIMAL(12,2),
    risk_max      DECIMAL(12,2),
    is_number     CHAR(1)      DEFAULT '1',
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0',
    del_by        VARCHAR(32),
    del_time      TIMESTAMP NULL,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP NULL,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP NULL,
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_dim_item_code UNIQUE (source_module, item_code),
    KEY idx_dim_item_sign (sign_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目维度（各模块 config_* 字典合并）';
