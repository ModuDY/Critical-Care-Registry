-- MariaDB/MySQL：P1 维表（dim_patient / dim_encounter / dim_stay / dim_item）。
-- 与 dm/004_p1_dims.sql 逐列一致，仅自增写法、索引内联与表选项不同。
-- 依据《工程方案》§5 的 DDL 与 §4.5 结局规则。

-- ============ dim_patient ============
-- patient_hash = HMAC(in_hospital_his_no)，患者稳定标识。
-- 【实测订正 2026-10-31】原先按旧文档用 HMAC(in_hospital_no)，不成立：
-- A 院 in_hospital_no 是病案号（同一人跨 2022–2026 只有一个值），
-- B 院 in_hospital_no 是 ICU 停留号（= his_no + 3 位序号）。
-- 两侧唯一稳定的是 in_hospital_his_no。详见 dm/004_p1_dims.sql。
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
-- 唯一键 (patient_id, in_hospital_serial_no) —— 注意是 serial_no，不是 in_hospital_no。
--
-- 【实测订正 2026-10-31】原先是 (patient_id, in_hospital_no)，依据旧文档
-- 「in_hospital_no 是源住院标识」。两院实测证明不成立，且两侧语义相反：
--
--   列               A 院 distinct   B 院 distinct   实际语义
--   in_hospital_no        6,027           3,255      A：病案号（跨年不变）／B：ICU 停留号
--   serial_no             6,483           3,026      两侧都是每住一次院一个
--   his_no                6,279           3,027      两侧都是患者注册号
--
-- A 院样例（his_no=300128296）：in_hospital_no 从 2022-10 到 2026-09 只有 1 个值，
-- 同期 serial_no 有 12 个，对应 12 次独立住院。按 in_hospital_no 建唯一键，
-- 这 12 次会被合并成 1 次，住院次数与再入院率全部算错，且不报任何错。
-- B 院相反：in_hospital_no = his_no + 3 位序号，是 ICU 停留号，
-- 按它建会把一次住院的多次 ICU 停留拆成多次住院。
--
-- 不用 serial_no 做「关联键」的旧结论仍然成立（一半 UUID 一半数字），
-- 但那是说别拿它 JOIN 源表，不影响它作为本层业务键的唯一性。
CREATE TABLE zing_ccr_db_prod.dim_encounter (
    id                    BIGINT AUTO_INCREMENT NOT NULL,
    patient_id            BIGINT       NOT NULL,
    -- 追溯用：A 院是病案号（跨住院不变），B 院是 ICU 停留号
    in_hospital_no        VARCHAR(64),
    in_hospital_serial_no VARCHAR(64)  NOT NULL,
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
    CONSTRAINT uq_dim_encounter_serial UNIQUE (patient_id, in_hospital_serial_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='住院维度（一次住院）；唯一键用 serial_no，见建表注释';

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
    -- 这两列装载器从未写入（见 CoreDimLoader.STAY_INSERT_COLUMNS）。
    -- 默认值必须是 NULL 而不是 '0'：'0' 会把「未知」说成「否」，
    -- Table 1 上于是出现「非计划 100%」这种由默认值生成的假发现。
    is_planned       CHAR(1)      DEFAULT NULL,
    is_readmit_48h   CHAR(1)      DEFAULT NULL,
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
    -- 出入方向，仅 source_module='io' 使用：i=入量(fact_input) / o=出量(fact_output)。
    -- 实测源 config_io_item.io_type 还有 d（描述项，753 项中 11 项），不入事实、不带进本列。
    -- 其它模块（lab/abs/observe/score）无方向概念，保持 NULL。
    io_type       CHAR(1)      DEFAULT NULL,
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

-- 已部署环境的迁移（004 初始脚本已含本列时跳过）：
-- ALTER TABLE zing_ccr_db_prod.dim_item ADD COLUMN io_type CHAR(1) DEFAULT NULL AFTER is_number;
