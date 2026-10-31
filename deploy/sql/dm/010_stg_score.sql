-- 达梦(DM8)：STG 评分层 —— 文书评分（任务 T2.5 补充）
-- 与 mysql/010_stg_score.sql 逐列一致；取数实测依据见 MySQL 侧文件头。
--
-- 两侧差异只有三处（与 007~009 同规格）：
-- 1. 自增：IDENTITY(1,1) 代替 AUTO_INCREMENT
-- 2. 索引：DM 需独立 CREATE INDEX，不能写在表内
-- 3. 字符宽度：DM 侧按字符×3 声明（LENGTH_IN_CHAR=0），故 500/1500 保持同值
--    对应 MySQL 的 500/1500 字符
-- 4. 不用 CHAR(n)：DM 的 CHAR 定长会补空格，'abc' 读成 'abc  '，逐值比对全不一致

CREATE TABLE zing_ccr_db_prod.stg_doc_record_score (
    id                BIGINT        IDENTITY(1,1) NOT NULL,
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
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX uq_stg_doc_score_src
    ON zing_ccr_db_prod.stg_doc_record_score (src_record_id, load_batch);
CREATE INDEX idx_stg_doc_score_time
    ON zing_ccr_db_prod.stg_doc_record_score (record_time);
CREATE INDEX idx_stg_doc_score_patient
    ON zing_ccr_db_prod.stg_doc_record_score (src_patient_id, record_time);
CREATE INDEX idx_stg_doc_score_code
    ON zing_ccr_db_prod.stg_doc_record_score (doc_code, record_time);

COMMENT ON TABLE zing_ccr_db_prod.stg_doc_record_score
    IS 'STG：文书评分（源 patient_doc_record_score + 上级 patient_doc_record）';
