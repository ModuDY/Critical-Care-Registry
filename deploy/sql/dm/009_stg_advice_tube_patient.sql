-- DM8：STG 医嘱 / 导管 / 患者主表（任务 T2.5）
--
-- 本文件三张表是 CORE 的「骨架输入」：
--   stg_advice_execute      -> 液体平衡、血管活性药、医嘱执行
--   stg_tube_record         -> 管路日、VAP/CLABSI 相关分析
--   stg_patient_info        -> dim_patient / dim_encounter / dim_stay 的唯一来源
--
-- 隐私红线（规范 §3.1、方案 §4.7）：
-- 患者姓名、身份证、联系电话等直接标识一律不进 STG。
-- patient_info 有 123 列，其中姓名类字段不做镜像——一旦进了 STG，
-- 后面每层都要记得"别把它带出去"，靠纪律维持不如一开始就不搬。

-- ============ 患者 / ICU 停留主表 ============
-- 行粒度实测：patient_info 一次 ICU 停留一行（6,616 行 / 6,272 住院号，勘查报告 §6）。
-- 这个粒度决定了 dim_stay 与 dim_encounter 的拆分方式：本表既是患者也是停留，
-- CORE 层靠 in_hospital_serial_no 区分住院次。
CREATE TABLE zing_ccr_db_prod.stg_patient_info (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,   -- 源 patient_info.id，语义是「一次停留」
    in_hospital_no    VARCHAR(96),
    in_hospital_serial_no VARCHAR(96),          -- 每一次住院产生一个，用于区分住院次
    -- 患者注册号：crosswalk 判「患者级」用的是这一列，不是 in_hospital_no。
    -- 两者粒度不同：A 院实测 6,623 次停留里 distinct his_no 只有 6,279，
    -- 即同一患者多次入 ICU 是常态。用 in_hospital_no 当患者键，
    -- 会把同一患者的多次入院算成多个人，样本量直接算错。
    in_hospital_his_no VARCHAR(96),
    -- 性别：dim_patient 必用列。源取值实测只有「男」「女」两种（4,027 / 2,596），
    -- 不做编码翻译，原样搬运——翻译要有个地方落映射表，而映射错了
    -- 就是从「女」变成「男」这种一眼看不出的错误。
    gender            VARCHAR(30),
    age               VARCHAR(30),              -- 源为字符串 + 单位，转数值在 CORE
    age_unit          VARCHAR(30),
    -- 源列名 birthday；按规范 §3.3「时间列须以 _time/_date 结尾」改为 birth_time。
    -- 该列只被 dim_patient 使用，CORE 层会用它重算年龄，
    -- 所以改名不会切断任何既有引用；LD 侧同样改。
    -- DM 的 TIMESTAMP 支持 1922 年起的日期，故保持 TIMESTAMP；
    -- MySQL 侧必须是 DATETIME（TIMESTAMP 下界 1970，实测 82.5% 患者越界），
    -- 两侧取值语义一致，仅存储类型不同。
    birth_time        TIMESTAMP,
    ward_code         VARCHAR(96),
    ward_name         VARCHAR(150),
    -- 源列名是 depart_code / depart_name（不是 department_）。
    -- 这里沿用源名：规范 §3.2 的引用字段要求"全部沿用源表写法"，
    -- 擅自展开成 department_ 会让 ETL 映射多写一层改名，且与源库对不上账。
    depart_code       VARCHAR(90),
    depart_name       VARCHAR(150),
    bed_code          VARCHAR(60),
    in_hospital_time  TIMESTAMP,
    -- 出院时间：dim_encounter.discharge_time 的唯一来源。
    -- 不能拿 out_depart_time 代替——那是出 ICU 的时间，不等于出院；
    -- 用错会把「转去普通病房后再住 10 天」的住院时长整体算短。
    out_hospital_time TIMESTAMP,
    -- 源列名 in_depart_time（入科时间），不是 transfer_in_time。
    -- 我第一版按语义猜名写错了，实际源表没有 transfer_in_time 这一列。
    in_depart_time    TIMESTAMP,
    -- 出科时间：dim_stay 的停留终点必须靠它。
    -- 第一版整列漏掉了——只记入科不记出科，算不出 ICU 停留时长，
    -- 而停留时长是几乎所有围术期指标的分母。
    out_depart_time   TIMESTAMP,
    -- 结局三件套：out_vest_type 是唯一可靠结局来源
    -- （patient_doc_out_hospital_case 两院全空，实测确认）。
    out_vest_type     CHAR(1),                  -- 1转科 2出院 3死亡 4临终 5自动转院
    out_vest_remark   VARCHAR(600),             -- 源 varchar(200)
    die_time          TIMESTAMP,
    is_in_hospital    CHAR(1),                  -- 1在院 0出院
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
    CONSTRAINT pk_stg_patient_info PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_patient_info
    IS 'STG：患者/ICU停留主表（源 patient_info，一次停留一行；姓名等直接标识不入 STG）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_patient_info.src_record_id
    IS '源 patient_info.id，全库关联的事实基准（方案 §5 的 src_stay_id）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_patient_info.out_vest_type
    IS '结局：1转科 2出院 3死亡 4临终 5自动转院；die_time 仅作告警对照，不参与阻断检查';

CREATE INDEX idx_stg_patient_hosp ON zing_ccr_db_prod.stg_patient_info (in_hospital_no);
CREATE INDEX idx_stg_patient_serial ON zing_ccr_db_prod.stg_patient_info (in_hospital_serial_no);
CREATE UNIQUE INDEX uq_stg_patient_src ON zing_ccr_db_prod.stg_patient_info (src_record_id, load_batch);

-- ============ 医嘱执行 ============
-- 源表 94 列，此处保留 30 列。被舍弃的是人员组（open_staff_* / check_staff_* /
-- start_staff_* / reviewer_staff_* / remain_staff_* / operator_staff_* 共 20 余列）
-- 与加药辅助字段（back_name / alert_name / group_id_mark）。
-- 判断依据：科研分析需要的是「什么医嘱、什么时候执行、剂量多少」，
-- 不需要「谁开的」；且人员工号属可识别信息，保留只会扩大泄露面。
CREATE TABLE zing_ccr_db_prod.stg_advice_execute (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,   -- 源 patient_advice_execute.id
    src_patient_id    VARCHAR(96)   NOT NULL,   -- 源表自带，无需 JOIN patient_advice 获取
    in_hospital_no    VARCHAR(96),
    in_hospital_serial_no VARCHAR(96),
    name              VARCHAR(1500),            -- 医嘱名称，源 varchar(500)
    his_id            VARCHAR(300),
    open_time         TIMESTAMP,                -- 开立时间
    stop_advice_time  TIMESTAMP,                -- 停嘱时间
    check_time        TIMESTAMP,                -- 审核时间
    plan_start_time   TIMESTAMP,
    plan_end_time     TIMESTAMP,
    start_time        TIMESTAMP,                -- 实际开始，液体平衡的时间轴
    end_time          TIMESTAMP,                -- 实际结束
    -- 血管活性药当量计算依赖的是「速率」而不是总剂量，故必须保留这两列。
    -- 勘查报告 §3 已确认关联键是 execute_id 而非 advice_id。
    drug_start_speed  VARCHAR(1500),
    drug_now_speed    VARCHAR(1500),
    -- 泵速单位：实测全为 'ml/h'（体积速率）。原样搬运，不归一。
    drug_speed_unit   VARCHAR(288),
    -- group_id：同一次泵注的溶媒行与主药行靠它分组。
    -- 实测 execute.group_id → advice.group_id 命中 97%，而 → advice.id 命中 0。
    group_id          VARCHAR(288),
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
    CONSTRAINT pk_stg_advice_execute PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_advice_execute
    IS 'STG：医嘱执行（源 patient_advice_execute，94 列中保留执行与剂量相关列）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_advice_execute.src_patient_id
    IS '源表自带 patient_id；关联 patient_advice 在本院为 0 条，不可用 advice_id 关联';

CREATE INDEX idx_stg_advice_time ON zing_ccr_db_prod.stg_advice_execute (start_time);
CREATE INDEX idx_stg_advice_patient ON zing_ccr_db_prod.stg_advice_execute (src_patient_id, start_time);
CREATE UNIQUE INDEX uq_stg_advice_src ON zing_ccr_db_prod.stg_advice_execute (src_record_id, load_batch);

-- ============ 管路观察 ============
-- 源 patient_tube_record 22 列，保留 13 列。
-- 注意源 del_flag 注释是「0正常 1已删除 2已拔管」——2 不是删除，
-- 拔管是临床事件，不能当删除过滤掉，否则会丢掉全部管路终点。
CREATE TABLE zing_ccr_db_prod.stg_tube_record (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    src_patient_tube_id VARCHAR(96) NOT NULL,   -- 患者导管关系，一行一次置管
    record_user_id    VARCHAR(96),
    audit_staff_code  VARCHAR(96),
    record_time       TIMESTAMP     NOT NULL,
    ca_record_id      VARCHAR(96),
    src_del_flag      CHAR(3)       DEFAULT '0',-- 源 0/1/2，2 表示已拔管
    src_del_time      TIMESTAMP,
    is_add_tube_num   INT           DEFAULT 0,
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
    CONSTRAINT pk_stg_tube_record PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_tube_record
    IS 'STG：管路观察（源 patient_tube_record）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_tube_record.src_del_flag
    IS '源语义 0正常/1已删除/2已拔管：2 是临床事件，不可当删除丢弃';

CREATE INDEX idx_stg_tube_time ON zing_ccr_db_prod.stg_tube_record (record_time);
CREATE INDEX idx_stg_tube_patient ON zing_ccr_db_prod.stg_tube_record (src_patient_id, record_time);
CREATE UNIQUE INDEX uq_stg_tube_src ON zing_ccr_db_prod.stg_tube_record (src_record_id, load_batch);

-- ============ 医嘱执行药品明细（fact_medication 的唯一结构化来源）============
-- 源表 patient_advice_execute_drug 有 28 列，此处保留 9 列。
-- 列裁剪与「为什么必须独立成表」的理由见 mysql/009 同名表的文件头，
-- 两侧逐列一致，不再重复。
CREATE TABLE zing_ccr_db_prod.stg_advice_execute_drug (
    id                BIGINT IDENTITY(1,1) NOT NULL,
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
    src_del_time      TIMESTAMP,
    load_batch        VARCHAR(96)   NOT NULL,
    del_flag          CHAR(1)       DEFAULT '0',
    tenant_id         VARCHAR(32),
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    CONSTRAINT pk_stg_advice_execute_drug PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_advice_execute_drug
    IS 'STG：医嘱执行药品明细（源 patient_advice_execute_drug，28 列中保留 9 列）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_advice_execute_drug.drug_dose_unit
    IS '量纲混杂（mg/ml/g/iu 等），必须原样保留；归一化错误会把 ml 与 mg 混为一谈';
COMMENT ON COLUMN zing_ccr_db_prod.stg_advice_execute_drug.liquid_amount
    IS '浓度折算的分母；实测 13.3% 为空或 0，为 0 时不能算剂量速率';

CREATE INDEX idx_stg_advice_drug_exec ON zing_ccr_db_prod.stg_advice_execute_drug (src_execute_id);
CREATE INDEX idx_stg_advice_drug_code ON zing_ccr_db_prod.stg_advice_execute_drug (drug_code);
CREATE INDEX idx_stg_advice_drug_patient ON zing_ccr_db_prod.stg_advice_execute_drug (src_patient_id);
CREATE UNIQUE INDEX uq_stg_advice_drug_src ON zing_ccr_db_prod.stg_advice_execute_drug (src_record_id, load_batch);
