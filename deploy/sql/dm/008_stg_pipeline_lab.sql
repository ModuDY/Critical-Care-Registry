-- DM8：STG 管线与检验层 —— crrt / ecmo / abs / lis（任务 T2.5）
--
-- 取 _record 的理由同 007_stg_events.sql：_history 含被改写前的旧值，
-- 取它会让同一时点出现两条值，科研统计直接重复计数。
-- 特别地，CRRT/ECMO 的 _history 连 item_unit 都没有（源表本身缺该列），
-- 而 _record 有——取 _history 会同时丢掉单位，方案 §1.2 已就此纠正过 v3.0。
-- 实测补充：patient_crrt_module_item_record.item_unit 在 814,037 行中全为 NULL，
-- 所以单位实际来自 config_crrt_module_item 关联，STG 保留该列只为让 CORE 可判断"源是否为空"。
--
-- 列裁剪原则：只留 CORE 建模要读的列。patient_advice_execute 源表 94 列，
-- 其中 open_staff_* / check_staff_* / reviewer_staff_* / remain_staff_* 等
-- 十余组人员字段与科研分析无关（人员标识属隐私，保留反而扩大泄露面），全部舍弃。

CREATE TABLE zing_ccr_db_prod.stg_crrt_module_item_record (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    -- 上机单：CRRT 的一次治疗过程。CORE 用它把小时参数归到同一次治疗
    computer_record_id VARCHAR(96)  NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(96),
    item_value        VARCHAR(90),              -- 源 varchar(30)，多为数值但存在文本
    item_json_value   VARCHAR(900),             -- 源 varchar(300)
    item_time         TIMESTAMP,                -- 源可空
    item_unit         VARCHAR(90),              -- 源全为 NULL，见文件头
    record_type       VARCHAR(96),
    doc_record_id     VARCHAR(96),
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
    CONSTRAINT pk_stg_crrt_module_item_record PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_crrt_module_item_record
    IS 'STG：CRRT 小时参数（源 patient_crrt_module_item_record，取 _record 当前值）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_crrt_module_item_record.computer_record_id
    IS '上机记录ID，关联 patient_crrt_record；CORE 用它切分治疗段';
COMMENT ON COLUMN zing_ccr_db_prod.stg_crrt_module_item_record.item_unit
    IS '源列全为 NULL（814,037 行实测），实际单位需 JOIN config_crrt_module_item';

CREATE INDEX idx_stg_crrt_time ON zing_ccr_db_prod.stg_crrt_module_item_record (item_time);
CREATE INDEX idx_stg_crrt_patient ON zing_ccr_db_prod.stg_crrt_module_item_record (src_patient_id, item_time);
CREATE UNIQUE INDEX uq_stg_crrt_src ON zing_ccr_db_prod.stg_crrt_module_item_record (src_record_id, load_batch);

CREATE TABLE zing_ccr_db_prod.stg_ecmo_module_item_record (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    computer_record_id VARCHAR(96)  NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(96),
    item_value        VARCHAR(90),
    item_json_value   VARCHAR(900),
    item_time         TIMESTAMP,
    item_unit         VARCHAR(90),
    record_type       VARCHAR(96),
    doc_record_id     VARCHAR(96),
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
    CONSTRAINT pk_stg_ecmo_module_item_record PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_ecmo_module_item_record
    IS 'STG：ECMO 小时参数（源 patient_ecmo_module_item_record，取 _record 当前值）';

CREATE INDEX idx_stg_ecmo_time ON zing_ccr_db_prod.stg_ecmo_module_item_record (item_time);
CREATE INDEX idx_stg_ecmo_patient ON zing_ccr_db_prod.stg_ecmo_module_item_record (src_patient_id, item_time);
CREATE UNIQUE INDEX uq_stg_ecmo_src ON zing_ccr_db_prod.stg_ecmo_module_item_record (src_record_id, load_batch);

-- 血气：patient_abs_record_item（21 列）。
-- 注意它的上级是 patient_abs_record（141,857 行），明细靠 record_id 挂靠；
-- CORE 的 fact_bloodgas 需要「一次血气」的粒度，故 STG 保留上级 id。
CREATE TABLE zing_ccr_db_prod.stg_abs_record_item (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    src_abs_record_id VARCHAR(96),              -- 源 patient_abs_record.id，一次血气分析
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(150),
    item_value        VARCHAR(1500),
    item_unit         VARCHAR(96),
    item_time         TIMESTAMP,                -- 实际时点在上级，见注释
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
    CONSTRAINT pk_stg_abs_record_item PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_abs_record_item
    IS 'STG：血气分析明细（源 patient_abs_record_item）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_abs_record_item.src_abs_record_id
    IS '血气单 id；时点若本表为空则回填上级 patient_abs_record，需在 CORE 层显式处理';

CREATE INDEX idx_stg_abs_time ON zing_ccr_db_prod.stg_abs_record_item (item_time);
CREATE INDEX idx_stg_abs_patient ON zing_ccr_db_prod.stg_abs_record_item (src_patient_id, item_time);
CREATE UNIQUE INDEX uq_stg_abs_src ON zing_ccr_db_prod.stg_abs_record_item (src_record_id, load_batch);

-- 检验：patient_info_lis_item（1.05 亿行 / 49.9 GB，是全库最大表）。
-- 关键约束（勘查报告 §3）：LIS 是全院级，45.3 万住院号中 ICU 仅 3,230（8.4%）。
-- STG 保留 in_hospital_no / in_hospital_serial_no 而不在此过滤：
-- 过滤属"明确过滤数"，必须发生在可对账的那一步，且要在 CORE 层按
-- patient_info 的实际 ICU 停留集合来过滤，STG 阶段还不知道这个集合。
CREATE TABLE zing_ccr_db_prod.stg_patient_info_lis_item (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    in_hospital_no    VARCHAR(96),
    in_hospital_serial_no VARCHAR(96),
    lis_code          VARCHAR(96),              -- 报告单号
    lis_item_code     VARCHAR(96),              -- 项目编码
    lis_item_name     VARCHAR(765),             -- 源 varchar(255)
    lis_item_result   VARCHAR(765),             -- 结果原文，数值转换在 CORE
    lis_item_alarm_flag VARCHAR(96),            -- L 低 / H 高
    lis_item_unit     VARCHAR(96),
    lis_item_low_value VARCHAR(96),
    lis_item_height_value VARCHAR(96),
    check_time        TIMESTAMP,                -- 报告时间，增量高水位
    save_time         TIMESTAMP,                -- 标本接收时间
    src_del_flag      CHAR(1)       DEFAULT '0',-- 1=报告取消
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
    CONSTRAINT pk_stg_patient_info_lis_item PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_patient_info_lis_item
    IS 'STG：检验报告明细（源 patient_info_lis_item；全院级，ICU 过滤在 CORE 层做）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_patient_info_lis_item.src_del_flag
    IS '源 del_flag 语义为"报告取消"（非一般删除），CORE 需区别对待';

CREATE INDEX idx_stg_lis_time ON zing_ccr_db_prod.stg_patient_info_lis_item (check_time);
CREATE INDEX idx_stg_lis_hosp ON zing_ccr_db_prod.stg_patient_info_lis_item (in_hospital_no, check_time);
CREATE UNIQUE INDEX uq_stg_lis_src ON zing_ccr_db_prod.stg_patient_info_lis_item (src_record_id, load_batch);
