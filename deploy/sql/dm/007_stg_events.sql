-- DM8：STG 事件层 —— observe / io / measure（任务 T2.5）
--
-- STG 定位是「一对一映射源表，只改名/转类型」（方案 §11、命名规范 §2.3），
-- 不是建模层：这里不合并、不派生、不改语义，只为把源表的 varchar 值、
-- 时区、审计字段原样搬过来，供 CORE 层做一次可控的转换。
--
-- ============ 取 _record 而非 _history：实测结论 ============
-- 两张表同时存在且 id 交集为 0，容易被误读成「互补，应 UNION」。
-- 实测（CRRT 单张上机单 computer_record_id=1848641764557111297）：
--   _record  48 行 / 48 个唯一 (item_code,item_time)
--   _history 49 行 / 48 个唯一 (item_code,item_time)
-- 多出的 1 行是 (5%tsqn, 17:08) 的旧值 34，_record 中该时点只有当前值 344。
-- 即 _history = _record 全部当前值 + 被改写前的旧值，语义是留痕，不是补充数据。
-- 因此科研数据集必须取 _record：取 _history 会把同一时点的旧值当成另一条观测，
-- 在统计里造成重复计数，且这种错误不会报错，只会让分母偏大。
-- 方案 §1.8 对 CRRT/ECMO 写的「取此表」指的是历史留痕用途，与 §1.2
-- 「做科研数据集应取 _record 并按 del_flag=0 过滤」冲突；此处按 §1.2 取 _record，
-- 因为本层唯一的用途就是科研数据集。该冲突已在任务清单记为待确认。
--
-- ============ 列策略 ============
-- 不镜像源表全部列。理由：源表含大量本项目永不使用的列
-- （record_staff_name / back_name / alert_name / doc_record_id / ca_record_id 等），
-- 镜像它们会让 STG 体积与源表持平（11–15 GB 预算直接翻倍），
-- 且新增列越多，后续每次源库升级都要跟一次 DDL。
-- 保留原则是「CORE 层建模确实要读到」的列，加上审计与增量游标列。
-- 被舍弃的列全部在表尾注释里列出，避免后来者以为漏了。
--
-- 类型映射（单向、可逆）：
--   varchar(32) 标识      -> VARCHAR(96)       （规范 §3.1 引用字段）
--   varchar(500) 自由文本  -> VARCHAR(1500)     （中文 ×3，§17.6 LENGTH_IN_CHAR=0）
--   datetime              -> TIMESTAMP
--   tinyint(1) 布尔        -> CHAR(1)           （0/1 与 del_flag 统一风格）

CREATE TABLE zing_ccr_db_prod.stg_observe_module_item_record (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,   -- 源 patient_observe_module_item_record.id
    src_patient_id    VARCHAR(96)   NOT NULL,   -- 源 patient_id，CORE 层据此 JOIN 停留
    item_code         VARCHAR(96)   NOT NULL,
    -- 源 item_name 注释为【废弃】，实测两院 100% 为 NULL（勘查报告 §3）。
    -- 仍保留：名称要 JOIN config_observe_item 取，但那一步在 CORE 层做，
    -- STG 保留原列是为了让「源确实为空」这件事可验证，而不是靠文档断言。
    item_name         VARCHAR(150),
    item_value        VARCHAR(1500),            -- 源 varchar(500)，多为数值但存在范围/文本形态
    item_json_value   VARCHAR(900),             -- 源 varchar(300)，Checkbox/Radio 选项
    item_unit         VARCHAR(96),
    item_time         TIMESTAMP     NOT NULL,   -- 源 item_time，增量高水位基准
    is_auto           CHAR(1)       DEFAULT '0',-- 源 tinyint(1)
    doc_record_id     VARCHAR(96),              -- 评分单关联，SOFA/APACHE 条目的来源
    src_del_flag      CHAR(1)       DEFAULT '0',-- 源 tinyint(1)，1=已删除
    src_del_time      TIMESTAMP,
    load_batch        VARCHAR(96)   NOT NULL,
    -- 本层审计字段（规范 §3.1 要求每张表齐全）。
    -- 注意与 src_del_flag 的区别：src_del_flag 表示「源库里被删了」，
    -- del_flag 表示「本层逻辑删除」。两者不可合并——合并后就无法回答
    -- 「这行是源侧删的还是我们这边剔的」，而对账恰恰要分清这两类。
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    CONSTRAINT pk_stg_observe_module_item_record PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_observe_module_item_record
    IS 'STG：观测/监测记录（源 patient_observe_module_item_record，取 _record 当前值）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_observe_module_item_record.src_record_id
    IS '源主键，与 load_batch 共同保证重跑幂等';
COMMENT ON COLUMN zing_ccr_db_prod.stg_observe_module_item_record.item_time
    IS '临床时点，增量抽取的高水位列';
COMMENT ON COLUMN zing_ccr_db_prod.stg_observe_module_item_record.src_del_flag
    IS '源删除标记；CORE 只取 0。STG 保留 1 是为了让对账能算出「明确过滤数」';

CREATE INDEX idx_stg_observe_item_time
    ON zing_ccr_db_prod.stg_observe_module_item_record (item_time);
CREATE INDEX idx_stg_observe_patient
    ON zing_ccr_db_prod.stg_observe_module_item_record (src_patient_id, item_time);
CREATE UNIQUE INDEX uq_stg_observe_src
    ON zing_ccr_db_prod.stg_observe_module_item_record (src_record_id, load_batch);

CREATE TABLE zing_ccr_db_prod.stg_io_module_item_record (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(96),
    -- 源为 double(8,2)；仍按字符串落地，因为出量存在「-」「范围」等非数值录入，
    -- 转 DECIMAL 会在 STG 阶段就把那些行弄丢，而丢在哪一步必须可见。
    item_value        VARCHAR(96),
    item_json_value   VARCHAR(765),             -- 源 varchar(255)
    item_unit         VARCHAR(90),
    item_time         TIMESTAMP,                -- 源可空，见下方说明
    item_remark       VARCHAR(96),
    item_out_remark   VARCHAR(96),
    drainage_remark   VARCHAR(1500),            -- 源 varchar(500)
    is_auto           CHAR(1)       DEFAULT '0',
    record_type       VARCHAR(96),              -- input 手工 / refresh 刷新
    src_del_flag      CHAR(1)       DEFAULT '0',
    src_del_time      TIMESTAMP,
    load_batch        VARCHAR(96)   NOT NULL,
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    CONSTRAINT pk_stg_io_module_item_record PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_io_module_item_record
    IS 'STG：出入量记录（源 patient_io_module_item_record，取 _record 当前值）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_io_module_item_record.item_time
    IS '源 item_time 可空（与 observe 的 NOT NULL 不同）；CORE 层需对空时点做隔离计数，不能静默丢弃';

CREATE INDEX idx_stg_io_item_time
    ON zing_ccr_db_prod.stg_io_module_item_record (item_time);
CREATE INDEX idx_stg_io_patient
    ON zing_ccr_db_prod.stg_io_module_item_record (src_patient_id, item_time);
CREATE UNIQUE INDEX uq_stg_io_src
    ON zing_ccr_db_prod.stg_io_module_item_record (src_record_id, load_batch);

CREATE TABLE zing_ccr_db_prod.stg_measure_module_item_record (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96)   NOT NULL,
    item_code         VARCHAR(96)   NOT NULL,
    item_name         VARCHAR(150),
    item_value        VARCHAR(1500),            -- 源 varchar(500)
    item_json_value   VARCHAR(1500),            -- 源 varchar(500)
    item_unit         VARCHAR(96),
    item_time         TIMESTAMP     NOT NULL,
    is_auto           CHAR(1)       DEFAULT '0',
    doc_record_id     VARCHAR(96),
    src_del_flag      CHAR(1)       DEFAULT '0',
    src_del_time      TIMESTAMP,
    load_batch        VARCHAR(96)   NOT NULL,
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0',
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    CONSTRAINT pk_stg_measure_module_item_record PRIMARY KEY (id)
);

COMMENT ON TABLE zing_ccr_db_prod.stg_measure_module_item_record
    IS 'STG：措施记录（源 patient_measure_module_item_record，取 _record 当前值）';
COMMENT ON COLUMN zing_ccr_db_prod.stg_measure_module_item_record.src_del_flag
    IS '源删除标记；与 observe 不同，本表无 is_confirmed，故不列';

CREATE INDEX idx_stg_measure_item_time
    ON zing_ccr_db_prod.stg_measure_module_item_record (item_time);
CREATE INDEX idx_stg_measure_patient
    ON zing_ccr_db_prod.stg_measure_module_item_record (src_patient_id, item_time);
CREATE UNIQUE INDEX uq_stg_measure_src
    ON zing_ccr_db_prod.stg_measure_module_item_record (src_record_id, load_batch);
