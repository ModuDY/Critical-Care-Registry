-- DM8：P1 维表（dim_patient / dim_encounter / dim_stay / dim_item）。
-- 依据《工程方案》§5 的 DDL 与 §4.5 结局规则。命名遵循《表与字段命名规范》。
--
-- 三条 DM8 硬约束（§17.6 / §17.7 实测）：
-- 1. 中文列一律 VARCHAR(目标字符数 × 3)：LENGTH_IN_CHAR=0，VARCHAR(128) 仅存 42 汉字
-- 2. 索引与注释必须独立语句，建表内写 KEY/ENGINE/内联 COMMENT 会报 -2007
-- 3. IDENTITY 列不允许显式赋值，MERGE 写回该列会报 -2723
--
-- 代理键统一 BIGINT IDENTITY(1,1)；审计字段十项全套。

-- ============ dim_patient ============
-- 患者维度。patient_hash = HMAC(in_hospital_no)，患者稳定标识。
CREATE TABLE zing_ccr_db_prod.dim_patient (
    id           BIGINT IDENTITY(1,1) NOT NULL,
    patient_hash CHAR(64)    NOT NULL,
    gender       VARCHAR(24),
    birth_year   SMALLINT,
    is_deceased  CHAR(1)     DEFAULT '0',
    tenant_id    VARCHAR(96),
    del_flag     CHAR(1)     DEFAULT '0',
    del_by       VARCHAR(96),
    del_time     TIMESTAMP,
    create_by    VARCHAR(96),
    create_time  TIMESTAMP,
    update_by    VARCHAR(96),
    update_time  TIMESTAMP,
    sort_no      INT,
    status       VARCHAR(48),
    CONSTRAINT pk_dim_patient PRIMARY KEY (id),
    CONSTRAINT uq_dim_patient_hash UNIQUE (patient_hash)
);
COMMENT ON TABLE zing_ccr_db_prod.dim_patient IS '患者维度（HMAC 脱敏）';
COMMENT ON COLUMN zing_ccr_db_prod.dim_patient.patient_hash IS 'HMAC-SHA256(in_hospital_no)；不可用裸 SHA-256，连续整数可整表反查';
COMMENT ON COLUMN zing_ccr_db_prod.dim_patient.is_deceased IS '是否死亡 0否1是；跨库统一 CHAR(1)';

-- ============ dim_encounter ============
-- 住院维度。唯一键 (patient_id, in_hospital_no)。
-- 不用 serial_no 生成住院标识：§1.4 结论四实测它一半 UUID 一半数字，
-- 按它 join 只能匹配上新格式那一半（3,606 / 6,615）。
CREATE TABLE zing_ccr_db_prod.dim_encounter (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    patient_id            BIGINT       NOT NULL,
    in_hospital_no        VARCHAR(192) NOT NULL,
    in_hospital_serial_no VARCHAR(192),
    admit_time            TIMESTAMP,
    discharge_time        TIMESTAMP,
    discharge_type        VARCHAR(96),
    tenant_id             VARCHAR(96),
    del_flag              CHAR(1)      DEFAULT '0',
    del_by                VARCHAR(96),
    del_time              TIMESTAMP,
    create_by             VARCHAR(96),
    create_time           TIMESTAMP,
    update_by             VARCHAR(96),
    update_time           TIMESTAMP,
    sort_no               INT,
    status                VARCHAR(48),
    CONSTRAINT pk_dim_encounter PRIMARY KEY (id),
    CONSTRAINT uq_dim_encounter_no UNIQUE (patient_id, in_hospital_no)
);
COMMENT ON TABLE zing_ccr_db_prod.dim_encounter IS '住院维度（一次住院）';
COMMENT ON COLUMN zing_ccr_db_prod.dim_encounter.in_hospital_serial_no IS '源住院流水号，格式不统一（一半 UUID 一半数字），仅作追溯不用于关联';

-- ============ dim_stay ============
-- ICU 停留维度。行粒度是「一次 ICU 停留」，不是一次住院（§1.1 注 4）。
-- encounter_id 非空：§4.7 要求未匹配/一对多不进入停留事实。
CREATE TABLE zing_ccr_db_prod.dim_stay (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    patient_id       BIGINT       NOT NULL,
    encounter_id     BIGINT       NOT NULL,
    ward_code        VARCHAR(192),
    ward_name        VARCHAR(192),
    in_depart_time   TIMESTAMP    NOT NULL,
    out_depart_time  TIMESTAMP,
    los_hours        DECIMAL(10,2),
    stay_seq         SMALLINT,
    admission_source VARCHAR(96),
    is_planned       CHAR(1)      DEFAULT '0',
    is_readmit_48h   CHAR(1)      DEFAULT '0',
    outcome          VARCHAR(60),
    is_finalized     CHAR(1)      DEFAULT '0',
    src_stay_id      VARCHAR(96),
    tenant_id        VARCHAR(96),
    del_flag         CHAR(1)      DEFAULT '0',
    del_by           VARCHAR(96),
    del_time         TIMESTAMP,
    create_by        VARCHAR(96),
    create_time      TIMESTAMP,
    update_by        VARCHAR(96),
    update_time      TIMESTAMP,
    sort_no          INT,
    status           VARCHAR(48),
    CONSTRAINT pk_dim_stay PRIMARY KEY (id),
    -- 同一源停留不得出现两次：ETL 重跑必须幂等，
    -- 靠应用层「先查再插」挡不住并发与中断重试，只有唯一约束能保证
    CONSTRAINT uq_dim_stay_src UNIQUE (src_stay_id)
);
COMMENT ON TABLE zing_ccr_db_prod.dim_stay IS 'ICU 停留维度（行粒度=一次 ICU 停留）';
COMMENT ON COLUMN zing_ccr_db_prod.dim_stay.outcome IS '转归 death/hospice/transfer_ward/discharge/transfer_hospital/unknown；只由 out_vest_type 映射';
COMMENT ON COLUMN zing_ccr_db_prod.dim_stay.is_finalized IS '结局是否已结算 0否1是；未结算不得计为存活';
COMMENT ON COLUMN zing_ccr_db_prod.dim_stay.src_stay_id IS '源 patient_info.id，用于回溯';
CREATE INDEX idx_dim_stay_encounter ON zing_ccr_db_prod.dim_stay (encounter_id);
CREATE INDEX idx_dim_stay_patient ON zing_ccr_db_prod.dim_stay (patient_id);

-- ============ dim_item ============
-- 项目维度：各模块 config_* 字典的合并视图。
-- source_module 区分来源（observe / measure / crrt / ecmo / tube / lab）。
-- 唯一键 (source_module, item_code)：不同模块允许有同名 item_code，
-- 拼在一起会串味（observe 的 HR 与 measure 的 HR 不是一回事）。
CREATE TABLE zing_ccr_db_prod.dim_item (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    source_module VARCHAR(48)  NOT NULL,
    item_code     VARCHAR(192) NOT NULL,
    item_name     VARCHAR(384),
    item_unit     VARCHAR(96),
    sign_code     VARCHAR(192),
    val_min       DECIMAL(12,2),
    val_max       DECIMAL(12,2),
    risk_min      DECIMAL(12,2),
    risk_max      DECIMAL(12,2),
    is_number     CHAR(1)      DEFAULT '1',
    tenant_id     VARCHAR(96),
    del_flag      CHAR(1)      DEFAULT '0',
    del_by        VARCHAR(96),
    del_time      TIMESTAMP,
    create_by     VARCHAR(96),
    create_time   TIMESTAMP,
    update_by     VARCHAR(96),
    update_time   TIMESTAMP,
    sort_no       INT,
    status        VARCHAR(48),
    CONSTRAINT pk_dim_item PRIMARY KEY (id),
    CONSTRAINT uq_dim_item_code UNIQUE (source_module, item_code)
);
COMMENT ON TABLE zing_ccr_db_prod.dim_item IS '项目维度（各模块 config_* 字典合并）';
COMMENT ON COLUMN zing_ccr_db_prod.dim_item.source_module IS '来源模块，与 item_code 共同构成唯一键';
COMMENT ON COLUMN zing_ccr_db_prod.dim_item.item_name IS '项目名称；A 院 record.item_name 实测全 NULL，名称须从字典取';
CREATE INDEX idx_dim_item_sign ON zing_ccr_db_prod.dim_item (sign_code);
