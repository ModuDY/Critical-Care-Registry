-- ============================================================================
-- 026 事实表：诊断（fact_diagnosis）
-- ============================================================================
-- 与 mysql/026_fact_diagnosis.sql 逐列同义，仅方言写法不同：
--   · 表级约束用 CONSTRAINT ... PRIMARY KEY / CHECK，不用 MySQL 的 KEY 内联语法；
--   · 列注释用 COMMENT ON COLUMN，不用内联 COMMENT（DM8 不认内联写法）；
--   · 中文列按字节计宽（LENGTH_IN_CHAR=0），取 MySQL 侧的 3 倍。
-- 行粒度、两个时间窗的区别、为什么必须加住院窗、两个主要诊断标志、
-- 为什么不分区的理由与全部实测数字，都写在 MySQL 侧文件头，此处不重复。
-- ============================================================================

CREATE TABLE zing_ccr_db_prod.fact_diagnosis (
    encounter_id      BIGINT        NOT NULL,
    patient_id        BIGINT        NOT NULL,
    stay_id           BIGINT        NULL,
    diag_code         VARCHAR(180),
    diag_name         VARCHAR(450),
    diag_type_name    VARCHAR(450),
    diag_type_code    VARCHAR(450),
    diag_kind_name    VARCHAR(90),
    diag_level        VARCHAR(90),
    diag_time         TIMESTAMP,
    is_primary        CHAR(1)       DEFAULT '0',
    is_primary_final  CHAR(1)       DEFAULT '0',
    src_status        VARCHAR(48),
    del_flag          CHAR(1)       DEFAULT '0',
    src_record_id     VARCHAR(96)   NOT NULL,
    load_batch        VARCHAR(96)   NOT NULL,
    create_time       TIMESTAMP,
    CONSTRAINT pk_fact_diagnosis
        PRIMARY KEY (encounter_id, src_record_id),
    CONSTRAINT ck_fact_diagnosis_primary
        CHECK (is_primary IN ('0', '1') AND is_primary_final IN ('0', '1'))
);

COMMENT ON TABLE zing_ccr_db_prod.fact_diagnosis
    IS '诊断事实（行粒度=一次住院，仅含住院窗内的诊断；源 patient_info_diagnosis）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.encounter_id
    IS '住院维度；诊断的归属单位是这次住院，不是这次 ICU 停留';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.patient_id
    IS 'dim_patient.id';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.stay_id
    IS '建档停留，仅溯源；诊断归属按 encounter_id，不按此列';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_code
    IS '诊断编码，兼容院内码与 ICD-10';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_name
    IS '诊断名称';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_type_name
    IS '诊断类别名称；判据见 052_diag_primary_semantics.sql（不再写死取值）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_type_code
    IS '诊断类别代码；判据见 052_diag_primary_semantics.sql（B 院按 code 配）';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_kind_name
    IS '诊断方式名称：西医/中医';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_level
    IS '源 diag_level，实测全为 NULL，不可用于判定主要诊断';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.diag_time
    IS '诊断时间，可空；【装载不按它过滤】空值仅在挑 is_primary_final 时视为最旧';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.is_primary
    IS '1=该行类型在候选列表内，可多条；判据与选口径见 052_diag_primary_semantics.sql';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.is_primary_final
    IS '1=本次住院唯一挑定的主要诊断，每次住院至多一行；挑选顺序见 052_diag_primary_semantics.sql';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.src_status
    IS '源 status(1正常/0不启用)；与平台审计列 status 不同义';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.del_flag
    IS '逻辑删除标记';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.src_record_id
    IS '源 patient_info_diagnosis.id';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.load_batch
    IS '装载批次，按批清理与重做的依据';
COMMENT ON COLUMN zing_ccr_db_prod.fact_diagnosis.create_time
    IS '本平台落库时间';

CREATE INDEX idx_fact_diagnosis_primary
    ON zing_ccr_db_prod.fact_diagnosis (encounter_id, is_primary_final);
CREATE INDEX idx_fact_diagnosis_name
    ON zing_ccr_db_prod.fact_diagnosis (diag_name);
CREATE INDEX idx_fact_diagnosis_patient
    ON zing_ccr_db_prod.fact_diagnosis (patient_id);
CREATE INDEX idx_fact_diagnosis_stay
    ON zing_ccr_db_prod.fact_diagnosis (stay_id);
CREATE INDEX idx_fact_diagnosis_time
    ON zing_ccr_db_prod.fact_diagnosis (diag_time);
CREATE INDEX idx_fact_diagnosis_load_batch
    ON zing_ccr_db_prod.fact_diagnosis (load_batch);
