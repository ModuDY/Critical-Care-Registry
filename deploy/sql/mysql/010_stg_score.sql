-- MariaDB/MySQL：STG 评分层 —— 文书评分（任务 T2.5 补充）
-- 与 dm/010_stg_score.sql 逐列一致；取数实测依据见本文件头部。

-- 为什么不建两张表（上级文书 + 明细评分）：
--
--   patient_doc_record      1,039,905 行（文书头，含 doc_code / record_time）
--   patient_doc_record_score 1,040,247 行（明细，含 score_value / score_json_value）
--
-- 明细表**没有时间列也没有分项列**（13 列里只有 score_value / score_json_value），
-- 时间必须回填上级 record_time，评分类型必须回填上级 doc_code。
-- 拆成两张 STG 表，下游每次取数都要重新 JOIN 一遍——而 JOIN 键在源表上
-- 实测无索引，A 院那边 200 行就要 8 秒（见 StgMappings.abs 的注释）。
-- 故在此一次性铺平成单表，下游只读 STG。
--
-- 实测关联情况（全量，不是抽样）：
--
--   明细未删总数        1,040,247
--   与上级关联成功      1,040,247   （孤儿 0 行）
--   其中上级已作废         19,603   （上级 del_flag<>0）
--   其中上级有效        1,020,644
--
-- 孤儿 0 行意味着这里的 JOIN 不会偷偷丢行；但"上级已作废"的 19,603 行
-- 属主动执行的口径（单子作废，明细跟着不采），必须作为「明确过滤」计入对账，
-- 否则那 19,603 行去向不明，对账永远差一截。
--
-- patient_id 两种形态混存（19 位雪花 / 32 位 UUID），存原文不转数值：
-- 转数值会让 UUID 形态的 3,287 行变成 NULL，CORE 层就看不出
-- "填了但填错形态"和"根本没填"的区别。形态判定放在 FactScoreMapper。

CREATE TABLE zing_ccr_db_prod.stg_doc_record_score (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    src_record_id     VARCHAR(96)   NOT NULL,
    src_doc_record_id VARCHAR(96)   NOT NULL,
    src_patient_id    VARCHAR(96),
    doc_code          VARCHAR(96),
    record_time       TIMESTAMP NULL,
    store_time        TIMESTAMP NULL,
    score_value       VARCHAR(500),
    score_json_value  VARCHAR(1500),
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
    UNIQUE KEY uq_stg_doc_score_src (src_record_id, load_batch),
    KEY idx_stg_doc_score_time (record_time),
    KEY idx_stg_doc_score_patient (src_patient_id, record_time),
    KEY idx_stg_doc_score_code (doc_code, record_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：文书评分（源 patient_doc_record_score + 上级 patient_doc_record）';
