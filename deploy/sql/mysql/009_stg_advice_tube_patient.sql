-- MariaDB/MySQL：STG 医嘱 / 导管 / 患者主表（任务 T2.5）
-- 与 dm/009_stg_advice_tube_patient.sql 逐列一致；列裁剪与隐私红线的理由见 DM 侧文件头。
--
-- ============ birth_time 必须是 DATETIME，不能是 TIMESTAMP（实测） ============
-- MySQL/MariaDB 的 TIMESTAMP 范围是 1970-01-01 ~ 2038-01-19。
-- 实测 A 院 patient_info 6,623 人里 5,467 人（82.5%）出生于 1970 年之前，
-- 最早 1922-08-19。用 TIMESTAMP 存 birth_time，第一次全量抽取就会报
--   1292 Incorrect datetime value: '1950-04-02 00:00:00'
-- 整批失败——这不是边缘数据，是 ICU 患者的主路径。
-- DATETIME 范围是 1000-01-01 ~ 9999-12-31，无此问题。
-- DM 侧 TIMESTAMP 本身支持 1922 年，故 DM 侧保持 TIMESTAMP，两侧语义一致。
--
-- 其余时间列（入科/入科时间/出科/死亡）均在 1970 年后，TIMESTAMP 足够；详见各列注释。

CREATE TABLE zing_ccr_db_prod.stg_patient_info (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    in_hospital_no    VARCHAR(96),
    in_hospital_serial_no VARCHAR(96),
    -- 患者注册号：crosswalk 判「患者级」用的是这一列，不是 in_hospital_no。
    -- 两者粒度不同：A 院实测 6,623 次停留里 distinct his_no 只有 6,279，
    -- 即同一患者多次入 ICU 是常态。用 in_hospital_no 当患者键，
    -- 会把同一患者的多次入院算成多个人，样本量直接算错。
    in_hospital_his_no VARCHAR(96),
    -- 性别：dim_patient 必用列。源取值实测只有「男」「女」两种（4,027 / 2,596），
    -- 不做编码翻译，原样搬运——翻译要有个地方落映射表，而映射错了
    -- 就是从「女」变成「男」这种一眼看不出的错误。
    gender            VARCHAR(30),
    age               VARCHAR(10),
    age_unit          VARCHAR(10),
    -- DATETIME 而非 TIMESTAMP：82.5% 的患者生于 1970 年前，见文件头实测
    birth_time        DATETIME      NULL,
    ward_code         VARCHAR(96),
    ward_name         VARCHAR(50),
    depart_code       VARCHAR(32),
    depart_name       VARCHAR(50),
    bed_code          VARCHAR(20),
    in_hospital_time  TIMESTAMP NULL,
    -- 出院时间：dim_encounter.discharge_time 的唯一来源。
    -- 不能拿 out_depart_time 代替——那是出 ICU 的时间，不等于出院。
    out_hospital_time TIMESTAMP NULL,
    in_depart_time    TIMESTAMP NULL,
    out_depart_time   TIMESTAMP NULL,
    out_vest_type     CHAR(1),
    out_vest_remark   VARCHAR(200),
    die_time          TIMESTAMP NULL,
    is_in_hospital    CHAR(1),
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
    UNIQUE KEY uq_stg_patient_src (src_record_id, load_batch),
    KEY idx_stg_patient_hosp (in_hospital_no),
    KEY idx_stg_patient_serial (in_hospital_serial_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：患者/ICU停留主表（源 patient_info，一次停留一行；姓名等直接标识不入 STG）';

CREATE TABLE zing_ccr_db_prod.stg_advice_execute (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    in_hospital_no    VARCHAR(96),
    in_hospital_serial_no VARCHAR(96),
    name              VARCHAR(500),
    his_id            VARCHAR(100),
    open_time         TIMESTAMP NULL,
    stop_advice_time  TIMESTAMP NULL,
    check_time        TIMESTAMP NULL,
    plan_start_time   TIMESTAMP NULL,
    plan_end_time     TIMESTAMP NULL,
    start_time        TIMESTAMP NULL,
    end_time          TIMESTAMP NULL,
    drug_start_speed  VARCHAR(500),
    drug_now_speed    VARCHAR(500),
    -- 泵速单位：实测全为 'ml/h'（体积速率）。原样搬运，不归一，
    -- 万一将来出现 μg/kg/min 与 ml/h 混存，这里能看见而不是混算。
    drug_speed_unit   VARCHAR(96),
    -- group_id：同一次泵注的溶媒行与主药行靠它分组。
    -- 实测 execute.group_id → advice.group_id 命中 97%，而 → advice.id 命中 0。
    group_id          VARCHAR(96),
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
    UNIQUE KEY uq_stg_advice_src (src_record_id, load_batch),
    KEY idx_stg_advice_time (start_time),
    KEY idx_stg_advice_patient (src_patient_id, start_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：医嘱执行（源 patient_advice_execute，94 列中保留执行与剂量相关列）';

CREATE TABLE zing_ccr_db_prod.stg_tube_record (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    src_patient_tube_id VARCHAR(96) NOT NULL,
    record_user_id    VARCHAR(96),
    audit_staff_code  VARCHAR(96),
    record_time       TIMESTAMP     NOT NULL,
    ca_record_id      VARCHAR(96),
    src_del_flag      CHAR(3)       DEFAULT '0',
    src_del_time      TIMESTAMP NULL,
    is_add_tube_num   INT           DEFAULT 0,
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
    UNIQUE KEY uq_stg_tube_src (src_record_id, load_batch),
    KEY idx_stg_tube_time (record_time),
    KEY idx_stg_tube_patient (src_patient_id, record_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：管路观察（源 patient_tube_record）';

-- ============ 医嘱执行药品明细（fact_medication 的唯一结构化来源）============
-- 源表 patient_advice_execute_drug 有 28 列，此处保留 9 列。
--
-- 【为什么要有这张表】方案 §4.3 原写「drug_code / drug_dose 从 patient_advice 取」，
-- 但实测 patient_advice 是按名称全表扫（单条 LIKE '%去甲%' 需 141 秒），
-- 且一个 group_id 固定对应 2 行（1 溶媒 is_master=1 + 1 附加药 is_master=0），
-- 直接 JOIN 会丢 739 行血管活性药执行记录。
-- 而 patient_advice_execute_drug 自带结构化的 drug_code / drug_dose /
-- drug_dose_unit / liquid_amount，按 execute_id 关联即可，不必回查 patient_advice。
--
-- 【粒度实测】1,847,402 行分布于 1,239,895 个 execute_id，
-- 明细数分布 1=736,191 / 2=463,322 / 3–13=50,048。
-- 一个 execute 最多 13 条明细，故事实表必须以本表 src_record_id 为粒度，
-- 不能按 execute_id 聚合——聚合会让多种药物组分互相覆盖。
--
-- 【speed 单位全是 ml/h】实测 1,569,157 行 drug_speed_unit 全部为 'ml/h'，
-- 是泵注的<b>体积速率</b>而非 μg/kg/min 剂量速率。
-- 要得到剂量速率必须结合 drug_dose 与 liquid_amount 折算：
--   剂量速率 = 泵速(ml/h) × drug_dose / liquid_amount
-- 折算规则在 Java 侧实现（见 FactMedicationMapper），STG 只保留原始值。
-- drug_dose_unit 量纲混杂（mg 48 万 / ml 87 万 / g 36 万 / iu 3.7 万 ...），
-- 必须原样保留，不能在 STG 层归一。
CREATE TABLE zing_ccr_db_prod.stg_advice_execute_drug (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,   -- 源 patient_advice_execute_drug.id
    src_execute_id    VARCHAR(96),              -- 源 execute_id（关联医嘱执行）
    src_patient_id    VARCHAR(96),              -- 源表自带 patient_id
    drug_code         VARCHAR(96),              -- 药品编码（97% 能对上 config_drug）
    drug_name         VARCHAR(1500),            -- 药品名称，源 varchar(500)
    drug_dose         VARCHAR(300),             -- 剂量（数值形态字符串，实测全为数值）
    drug_dose_unit    VARCHAR(96),              -- 剂量单位，量纲混杂，原样保留
    liquid_amount     DOUBLE,                   -- 溶媒量（浓度折算的分母）
    liquid_unit       VARCHAR(96),
    is_master         TINYINT,                  -- 1=溶媒行 / 0=附加药行
    src_del_flag      CHAR(1)       DEFAULT '0',
    src_del_time      TIMESTAMP NULL,
    load_batch        VARCHAR(96)   NOT NULL,
    del_flag          CHAR(1)       DEFAULT '0',
    tenant_id         VARCHAR(32),
    del_by            VARCHAR(32),
    del_time          TIMESTAMP NULL,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP NULL,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP NULL,
    sort_no           INT,
    status            VARCHAR(16),
    PRIMARY KEY (id),
    UNIQUE KEY uq_stg_advice_drug_src (src_record_id, load_batch),
    KEY idx_stg_advice_drug_exec (src_execute_id),
    KEY idx_stg_advice_drug_code (drug_code),
    KEY idx_stg_advice_drug_patient (src_patient_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：医嘱执行药品明细（源 patient_advice_execute_drug，28 列中保留 9 列）';
