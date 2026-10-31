-- DM8：患者—住院—ICU 停留 crosswalk。
-- 命名遵循《表与字段命名规范》：全小写、主键 id、关联键 xxx_id、审计字段全套。
-- 原始键仅保存在 map_* 表；研究者不直接访问本层。
--   单库方案下四层同库，隔离靠授权而非分库：map_* 不得授予研究者。

-- 患者映射：源侧"患者"就是 patient_info 所属的自然人，没有 subject 概念
CREATE TABLE zing_ccr_db_prod.map_patient (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    src_patient_key  VARCHAR(128) NOT NULL,
    src_hash         CHAR(64)     NOT NULL,
    match_status     VARCHAR(16)  DEFAULT 'matched' NOT NULL,
    load_batch       VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32),
    del_flag         CHAR(1)      DEFAULT '0',
    del_by           VARCHAR(32),
    del_time         TIMESTAMP,
    create_by        VARCHAR(32),
    create_time      TIMESTAMP,
    update_by        VARCHAR(32),
    update_time      TIMESTAMP,
    sort_no          INT,
    status           VARCHAR(16),
    CONSTRAINT pk_map_patient PRIMARY KEY (id),
    CONSTRAINT uq_map_patient_src UNIQUE (src_patient_key)
);
COMMENT ON TABLE zing_ccr_db_prod.map_patient IS '患者标识映射（HMAC 脱敏）';

-- 住院映射。
-- 唯一键用 serial_no 而非 in_hospital_no：实测两院 in_hospital_no 语义相反
-- （A 院病案号跨年不变、B 院是 ICU 停留号），只有 serial_no 在两侧都是
-- 「每住一次院一个」。详见 deploy/sql/{dm,mysql}/004_p1_dims.sql 建表注释。
CREATE TABLE zing_ccr_db_prod.map_encounter (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    patient_id        BIGINT      NOT NULL,
    in_hospital_no    VARCHAR(128),
    in_hospital_serial_no VARCHAR(128) NOT NULL,
    serial_format     VARCHAR(16),
    valid_from        TIMESTAMP,
    valid_to          TIMESTAMP,
    match_status      VARCHAR(16) DEFAULT 'matched' NOT NULL,
    load_batch        VARCHAR(32) NOT NULL,
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)     DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    CONSTRAINT pk_map_encounter PRIMARY KEY (id),
    CONSTRAINT uq_map_encounter_src UNIQUE (patient_id, in_hospital_serial_no)
);
COMMENT ON TABLE zing_ccr_db_prod.map_encounter IS '住院标识映射；唯一键用 serial_no';
CREATE INDEX idx_map_encounter_no ON zing_ccr_db_prod.map_encounter (in_hospital_no);
CREATE INDEX idx_map_encounter_serial ON zing_ccr_db_prod.map_encounter (in_hospital_serial_no);

-- 停留映射：源侧停留主键是 patient_info.id
-- 未匹配/一对多源停留可留痕，但 encounter_id 为空时不得进入 dim_stay。
CREATE TABLE zing_ccr_db_prod.map_stay (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    encounter_id   BIGINT,
    patient_id     BIGINT,
    src_stay_id    VARCHAR(128) NOT NULL,
    match_status   VARCHAR(16)  DEFAULT 'matched' NOT NULL,
    match_detail   VARCHAR(255),
    load_batch     VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(32),
    del_flag       CHAR(1)      DEFAULT '0',
    del_by         VARCHAR(32),
    del_time       TIMESTAMP,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP,
    sort_no        INT,
    status         VARCHAR(16),
    CONSTRAINT pk_map_stay PRIMARY KEY (id),
    CONSTRAINT uq_map_stay_src UNIQUE (src_stay_id)
);
COMMENT ON TABLE zing_ccr_db_prod.map_stay IS 'ICU 停留映射（src_stay_id = patient_info.id）';
CREATE INDEX idx_map_stay_encounter ON zing_ccr_db_prod.map_stay (encounter_id);
CREATE INDEX idx_map_stay_status ON zing_ccr_db_prod.map_stay (match_status);
