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
--
-- ============ 血气明细没有自己的时间列（实测） ============
-- 明细表 21 列里没有任何时间列，我第一版写的 item_time 在源表根本不存在。
-- 时点在上级 patient_abs_record：
--   simple_time  采样时间   ← 血气分析的临床时点是这个
--   send_time    送检时间
--   report_time  报告日期   ← 这是出报告的时间，不是采样时间
-- 科研要用采样时间：用报告时间会把「上午抽血、下午出报告」的血气算到下午，
-- 与同一时点的其他观测对不上，算出的 P/F 比值时间轴整体偏移。
-- 因此这里不叫 item_time（那会让人以为是明细自带），叫 sample_time，
-- 并保留上级 id 供 CORE 回填与溯源。
--
-- 另补 depart_code：血气明细自带科室，跨科分析要用；源表确有此列。
CREATE TABLE zing_ccr_db_prod.stg_abs_record_item (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,   -- 源 patient_abs_record_item.id
    -- 【决策反转，记录原因】本表最初刻意不放 src_patient_id，理由写的是
    -- 「STG 阶段做这次关联等于给一对一映射加了 JOIN，一旦漏行丢的是血气记录本身」。
    -- 那个前提在实现 abs() 时被推翻了：
    --   1. 标量子查询关联上级表实测 200 行要 8.1 秒（record_no 无索引），
    --      全量 153 万外推约 17 小时。JOIN 已是唯一可行方案，不是可选项。
    --   2. 既然 JOIN 已在做，漏行风险已经存在且必须靠 unmatchedRules 计数，
    --      此时不取 patient_id 只剩「事实层无法完成归属」这一个结果。
    -- 因此补上这一列，并保留 abs_patient_count 让跨患者共单的歧义可见。
    src_patient_id    VARCHAR(96),              -- 来自上级 patient_abs_record.patient_id
    abs_patient_count INT,                      -- 上级同号不同患者数；>1 即源数据缺陷
    src_abs_record_id VARCHAR(96)   NOT NULL,   -- 源 record_id，指向 patient_abs_record
    sample_time       TIMESTAMP,                -- 回填自上级 simple_time，见上
    record_no         VARCHAR(765),             -- 标本号，来自上级
    depart_code       VARCHAR(96),              -- 明细自带科室
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(150),
    item_value        VARCHAR(1500),
    item_unit         VARCHAR(96),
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
    IS 'STG：血气分析明细（源 patient_abs_record_item；时间来自上级 patient_abs_record）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_abs_record_item.sample_time
    IS '采样时间，回填自 patient_abs_record.simple_time；不要用 report_time，那会让时间轴整体后移';
COMMENT ON COLUMN zing_ccr_db_prod.stg_abs_record_item.src_abs_record_id
    IS '血气单ID，回填时点与标本号的关联键';

CREATE INDEX idx_stg_abs_time ON zing_ccr_db_prod.stg_abs_record_item (sample_time);
CREATE INDEX idx_stg_abs_record ON zing_ccr_db_prod.stg_abs_record_item (src_abs_record_id, sample_time);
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
-- 【按批号必须能走索引】uq_stg_lis_src 把 load_batch 放在第二列，WHERE load_batch = ?
-- 用不上它。而本表是 STG 里唯一按 code 分三片抽取的表，每片都要「按批号清理 +
-- 按批号游标读取」，共 6 次；表满后 350 万行，缺此索引每次都是全表扫。
-- 实测：缺此索引时分片抽取第一批就 Socket error。
CREATE INDEX idx_stg_lis_batch ON zing_ccr_db_prod.stg_patient_info_lis_item (load_batch, id);
