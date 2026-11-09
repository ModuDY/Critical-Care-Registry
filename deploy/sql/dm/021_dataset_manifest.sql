-- DM8：数据集快照 manifest。
-- 与 mysql/021_dataset_manifest.sql 逐列一致，仅自增写法、约束声明位置与注释写法不同。
--
-- 【这张表回答的问题：论文被质疑时，能不能自证「这个数字是怎么算出来的」】
-- 现有 research_dataset 只记「框住了哪批人」（cohort_filter 是原始 JSON），
-- 没有记「用的是哪一版算法、哪一批数据、哪一版字典」。
-- 三年后重跑同一份 filter_json，结果不会一样——因为派生表被重算过、
-- 字典补过项、单位映射改过。那时无法回答审稿人的「请复现表 1」。
-- 本表就是那一次构建的不可变证据包。
--
-- 【为什么证据项大量允许 NULL】
-- 现阶段有三样证据确实取不到，而编造一个值比留空更危险：
-- 留空能被读者看见并追问，编造的值会被当成事实写进论文方法学章节。
-- 本表契约是：取不到就写 NULL 并记入 missing_evidence，绝不填默认值。
--
-- 【为什么注释用 COMMENT ON 独立语句】
-- §4.1 方言对照实测：DM8 不支持 MySQL 的列内联 COMMENT 落库。

CREATE TABLE zing_ccr_db_prod.research_dataset_manifest (
    id                 BIGINT IDENTITY(1,1) NOT NULL,

    -- 与数据集的一对一对应
    dataset_code       VARCHAR(64)   NOT NULL,
    table_name         VARCHAR(128)  NOT NULL,

    -- ① 队列口径
    cohort_filter      TEXT,
    cohort_where_sql   TEXT,
    cohort_params      TEXT,
    base_row_count     BIGINT,

    -- ② 数据水位
    source_watermark   VARCHAR(512),
    load_batches       VARCHAR(512),

    -- ③ 算法版本
    algorithm_versions VARCHAR(1000),

    -- ④ 代码与字典版本
    app_version        VARCHAR(64),
    git_commit         VARCHAR(192),
    dictionary_version VARCHAR(384),

    -- ⑤ 数据指纹
    content_hash       VARCHAR(64),
    hash_columns       VARCHAR(3000),
    hash_algorithm     VARCHAR(32),

    -- ⑥ 环境
    build_timezone     VARCHAR(32),
    build_time         TIMESTAMP     NULL,
    build_by           VARCHAR(64),

    -- 完整性声明
    evidence_status    VARCHAR(16)   DEFAULT 'partial' NOT NULL,
    missing_evidence   VARCHAR(1536),
    evidence_note      VARCHAR(3000),

    tenant_id          VARCHAR(32),
    del_flag           CHAR(1)       DEFAULT '0' NOT NULL,
    del_by             VARCHAR(32),
    del_time           TIMESTAMP     NULL,
    create_by          VARCHAR(32),
    create_time        TIMESTAMP     NULL,
    update_by          VARCHAR(32),
    update_time        TIMESTAMP     NULL,
    sort_no            INT,
    status             VARCHAR(16),

    CONSTRAINT pk_research_ds_manifest PRIMARY KEY (id),
    CONSTRAINT uq_research_ds_manifest_code UNIQUE (dataset_code)
);

CREATE INDEX idx_research_ds_manifest_hash
    ON zing_ccr_db_prod.research_dataset_manifest (content_hash);

COMMENT ON TABLE zing_ccr_db_prod.research_dataset_manifest
    IS '数据集快照 manifest（源水位/算法版本/代码版本/内容哈希，不可变）';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.id
    IS '自增主键；数据集重新构建会生成新 dataset_code 与新行，本列只用于内部关联';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.dataset_code
    IS '数据集编码，与 research_dataset.dataset_code 一一对应';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.table_name
    IS '物化宽表名（含时间戳），重建生成新表新 code，旧行不动';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.cohort_filter
    IS '原始 filter_json 原样保存；不反查 research_dataset，manifest 必须自证';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.cohort_where_sql
    IS '编译后的 WHERE 文本（只含列名与占位符）；同 filter_json 在不同代码版本可能编译成不同 SQL';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.cohort_params
    IS '绑定参数 JSON 数组；与 WHERE 文本配合才完整';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.base_row_count
    IS '构建时的基线停留总数（未加条件前）；纳排流程图的分母';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.source_watermark
    IS '源抽取水位快照；watermark 表为空时写 NULL 并记入 missing_evidence';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.load_batches
    IS '逐指标装载来源：key=batch@装载时刻，多批用逗号、指标间用分号（如 sofa=full-20261101@2026-11-01 23:10:05;fluid=fluid-dm-probe-20261108@2026-11-08 21:31:59）；只统计实际参与本次构建的行，各指标批次不一致即说明该数据集跨快照';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.algorithm_versions
    IS '算法三件套（algorithm_version:window_rule:baseline_rule）逐指标列出';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.app_version
    IS '应用版本号，取自 jar 的 Implementation-Version';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.git_commit
    IS '源码提交；未注入 build-info 时写 NULL，不写 unknown（那会被当成真版本号）';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.dictionary_version
    IS 'dim_item 指纹（行数+最大更新时间+内容哈希）；字典补项会让同 ID 语义变化';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.content_hash
    IS '宽表内容 SHA-256；行数相同但内容不同时只有它能发现';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.hash_columns
    IS '参与哈希的列清单，逗号分隔；哈希算法或列序变更时旧新哈希不可比';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.hash_algorithm
    IS '哈希算法标识，如 sha256';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.build_timezone
    IS '构建时区；跨时区会让 DATE 边界差一天，而入科日期是纳排条件之一';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.build_time
    IS '构建完成时刻';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.build_by
    IS '构建发起人';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.evidence_status
    IS 'complete / partial；partial 不等于失败，数据集可用但证据链有缺口，须在导出与论文中声明';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.missing_evidence
    IS '缺失证据项清单，逗号分隔；状态位只说有没有缺口，这一列才说缺哪几项';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.evidence_note
    IS '给数据使用者看的说明，导出时随说明页一并给出';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.tenant_id
    IS '租户/院区标识；单院部署可为空';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.del_flag
    IS '软删除标记 0正常 1已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.del_by
    IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.del_time
    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.create_by
    IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.create_time
    IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.update_by
    IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.update_time
    IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.sort_no
    IS '排序号（审计字段，本表不使用）';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_manifest.status
    IS '状态（审计字段，本表不使用）';
