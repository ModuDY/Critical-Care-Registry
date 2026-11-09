-- ============================================================================
-- 025 STG：患者诊断记录（源 patient_info_diagnosis）
-- ============================================================================
-- 与 mysql/025_stg_diagnosis.sql 逐列同义：列集合、语义、索引一一对应，
-- 仅方言写法不同（IDENTITY 代替 AUTO_INCREMENT、COMMENT ON 代替内联 COMMENT、
-- CREATE INDEX 独立成句）。列裁剪与三个实测坑的理由见 MySQL 侧文件头。
--
-- 字符宽度按 DM 的 LENGTH_IN_CHAR=0（按字节计）给出，中文列取 MySQL 侧的 3 倍：
--   diag_name 150 字符 -> 450 字节；diag_type_name/diag_type_code 150 -> 450；
--   diag_code 60 -> 180；diag_kind_* / diag_level 30 -> 90；src_status 16 -> 48。
-- 编码类列（in_hospital_no / src_patient_id / src_record_id / load_batch）是 ASCII，
-- 两侧同宽，不做 3 倍换算——按 3 倍放大会让索引页白白变大。
-- ============================================================================

CREATE TABLE zing_ccr_db_prod.stg_diagnosis (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    in_hospital_no    VARCHAR(96),
    src_patient_id    VARCHAR(96),
    diag_name         VARCHAR(450),
    diag_code         VARCHAR(180),
    diag_kind_code    VARCHAR(90),
    diag_kind_name    VARCHAR(90),
    diag_type_code    VARCHAR(450),
    diag_type_name    VARCHAR(450),
    diag_level        VARCHAR(90),
    diag_time         TIMESTAMP     NULL,
    is_auto           TINYINT,
    diag_type         TINYINT,
    src_status        VARCHAR(48),
    src_sort_no       INT,
    src_del_flag      CHAR(1)       DEFAULT '0',
    src_del_time      TIMESTAMP,
    load_batch        VARCHAR(96)   NOT NULL,
    create_time       TIMESTAMP,
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    CONSTRAINT pk_stg_diagnosis PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_diagnosis
    IS 'STG：患者诊断记录（源 patient_info_diagnosis，23 列中保留 16 列）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.id
    IS '代理主键';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.src_record_id
    IS '源 patient_info_diagnosis.id';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.in_hospital_no
    IS '住院号；A 院为病案号，跨住院不变，不能单独定位一次住院';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.src_patient_id
    IS '源 patient_id = patient_info.id = 一次 ICU 停留；诊断挂回住院的唯一可靠入口';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_name
    IS '诊断名称';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_code
    IS '诊断编码，兼容院内码与 ICD-10';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_kind_code
    IS '诊断方式代码：1-西医 / 2-中医';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_kind_name
    IS '诊断方式名称';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_type_code
    IS '诊断类别代码';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_type_name
    IS '诊断类别名称；判主要诊断的唯一依据';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_level
    IS '源注释 01主要/02次要，实测 69,974 行全为 NULL，不可用';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_time
    IS '诊断时间；事实层按住院窗过滤的依据';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.is_auto
    IS '是否自动导入：1 自动 / 0 手工';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.diag_type
    IS '诊断类型：1 补充 / 2 修正；修正诊断与旧诊断共存不覆盖';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.src_status
    IS '源 status(1正常/0不启用)：与平台审计列 status 同名不同义，故加 src_ 前缀';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.src_sort_no
    IS '源 sort_no；同批多诊断时的源侧展示顺序';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.src_del_flag
    IS '源 del_flag：0 正常 / 1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.src_del_time
    IS '源删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.load_batch
    IS '装载批次，按批清理与重做的依据';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.create_time
    IS '本平台落库时间';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.tenant_id
    IS '租户标识，源侧字段';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.del_flag
    IS '逻辑删除标记';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.del_by
    IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.del_time
    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.create_by
    IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.update_by
    IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.update_time
    IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.sort_no
    IS '平台排序号';
COMMENT ON COLUMN zing_ccr_db_prod.stg_diagnosis.status
    IS '平台行状态';

CREATE UNIQUE INDEX uq_stg_diagnosis_src
    ON zing_ccr_db_prod.stg_diagnosis (src_record_id, load_batch);
CREATE INDEX idx_stg_diagnosis_patient
    ON zing_ccr_db_prod.stg_diagnosis (src_patient_id);
CREATE INDEX idx_stg_diagnosis_inhosp
    ON zing_ccr_db_prod.stg_diagnosis (in_hospital_no);
CREATE INDEX idx_stg_diagnosis_time
    ON zing_ccr_db_prod.stg_diagnosis (diag_time);
