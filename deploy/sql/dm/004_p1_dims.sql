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
-- 患者维度。patient_hash = HMAC(in_hospital_his_no)，患者稳定标识。
--
-- 【实测订正 2026-10-31】原注释写的是 HMAC(in_hospital_no)，不成立。
-- A 院 in_hospital_no 是病案号，在同一人身上跨 2022–2026 年只有一个值
-- （样例 300128296），而同期 serial_no 有 12 个、对应 12 次住院；
-- 用它做患者哈希，同一患者的每次住院都会落成同一条 dim_patient，
-- 看似"合并正确"，实际把「住院」当成了「患者」，再入院分析根本做不了。
-- 两侧唯一稳定的是 in_hospital_his_no（A 6,279 / B 3,027，且 B 院
-- in_hospital_no = his_no + 3 位序号，直接证明层级关系）。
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
COMMENT ON COLUMN zing_ccr_db_prod.dim_patient.patient_hash IS 'HMAC-SHA256(in_hospital_his_no)；不可用裸 SHA-256，连续整数可整表反查；也不可用 in_hospital_no（A 院是病案号、B 院是停留号）';
COMMENT ON COLUMN zing_ccr_db_prod.dim_patient.is_deceased IS '是否死亡 0否1是；跨库统一 CHAR(1)';

-- ============ dim_encounter ============
-- 住院维度。唯一键 (patient_id, in_hospital_serial_no) —— 注意是 serial_no，不是 in_hospital_no。
--
-- 【实测订正 2026-10-31】原先写的是 (patient_id, in_hospital_no)，
-- 依据是旧文档「in_hospital_no 是源住院标识」。两院实测证明不成立，且两侧语义相反：
--
--   列               A 院 distinct   B 院 distinct   实际语义
--   in_hospital_no        6,027           3,255      A：病案号（跨年不变）／B：ICU 停留号
--   serial_no             6,483           3,026      两侧都是每住一次院一个
--   his_no                6,279           3,027      两侧都是患者注册号
--
-- A 院样例（his_no=300128296）：in_hospital_no 从 2022 到 2026 一共只 1 个值，
-- 而 serial_no 12 个，对应 12 次独立住院。按 (patient_id, in_hospital_no) 建唯一键，
-- 这 12 次住院会被合并成 1 次 —— 住院次数、再入院率、每次住院的时长全部算错，
-- 而且 dim_encounter 行数「看起来正常」（少了一大截但不会报错）。
--
-- B 院相反：in_hospital_no = his_no + 3 位序号（1000624493 → 1000624493003/004/005），
-- 是 ICU 停留号而不是住院号；按它建唯一键会把一次住院的多次 ICU 停留拆成多次住院。
--
-- serial_no 在两侧都满足「每住一次院一个」，故用它做住院键。
-- 不用它做「关联键」的旧结论仍然成立（格式一半 UUID 一半数字），
-- 但那是说别拿它去 JOIN 源表，不影响它作为本层业务键的唯一性。
CREATE TABLE zing_ccr_db_prod.dim_encounter (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    patient_id            BIGINT       NOT NULL,
    -- 保留 in_hospital_no 供追溯：A 院是病案号，跨多次住院不变，是「同一病案」的线索
    in_hospital_no        VARCHAR(192),
    in_hospital_serial_no VARCHAR(192) NOT NULL,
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
    CONSTRAINT uq_dim_encounter_serial UNIQUE (patient_id, in_hospital_serial_no)
);
COMMENT ON TABLE zing_ccr_db_prod.dim_encounter IS '住院维度（一次住院）；唯一键用 serial_no，见建表注释';
COMMENT ON COLUMN zing_ccr_db_prod.dim_encounter.in_hospital_serial_no
    IS '住院键：两院实测都是每住一次院一个值。A 院格式一半 UUID 一半数字，仅在本层作业务键，不用于 JOIN 源表';
COMMENT ON COLUMN zing_ccr_db_prod.dim_encounter.in_hospital_no
    IS 'A 院=病案号（跨住院不变）／B 院=ICU 停留号（每停留一个），语义两侧不同，仅作追溯线索，不作唯一键';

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
    -- 这两列装载器从未写入（见 CoreDimLoader.STAY_INSERT_COLUMNS）。
    -- 默认值必须是 NULL 而不是 '0'：'0' 会把「未知」说成「否」。
    is_planned       CHAR(1)      DEFAULT NULL,
    is_readmit_48h   CHAR(1)      DEFAULT NULL,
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
    -- 出入方向，仅 source_module='io' 使用：i=入量 / o=出量；d（描述项）不带进本列。
    io_type       CHAR(1)      DEFAULT NULL,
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
-- 已部署环境的迁移（004 初始脚本已含本列时跳过）：
-- ALTER TABLE zing_ccr_db_prod.dim_item ADD COLUMN io_type CHAR(1) DEFAULT NULL;
COMMENT ON TABLE zing_ccr_db_prod.dim_item IS '项目维度（各模块 config_* 字典合并）';
COMMENT ON COLUMN zing_ccr_db_prod.dim_item.source_module IS '来源模块，与 item_code 共同构成唯一键';
COMMENT ON COLUMN zing_ccr_db_prod.dim_item.item_name IS '项目名称；A 院 record.item_name 实测全 NULL，名称须从字典取';
CREATE INDEX idx_dim_item_sign ON zing_ccr_db_prod.dim_item (sign_code);
