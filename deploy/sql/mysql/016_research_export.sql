-- ================================================================
-- 016 数据集导出审计（MySQL / MariaDB）
--
-- 【为什么导出必须留痕，而不是「生成文件就完事」】
-- 数据集一旦离开本系统，就不再受本系统的权限、日志、脱敏控制。
-- 医院数据外流的事故里，绝大多数不是「被黑客拖库」，而是
-- 「某个人导了一份表，谁都不知道导了哪批人、导给了谁」。
-- 出事时唯一的追溯手段就是这张表：谁、什么时候、导了哪个数据集、
-- 多少行、给了谁、用途是什么。
--
-- 【为什么另建一张表，而不是往 research_dataset 里加一列 last_export_time】
-- 一个数据集会被导出很多次（自己分析、给合作者、投稿附材料）。
-- 只留「最后一次」等于把前面所有外发行为抹掉，
-- 而审计需要的恰恰是「第一次外发是什么时候」——
-- 那通常是数据泄漏的起点。所以这里是一行一次导出。
-- ================================================================

CREATE TABLE IF NOT EXISTS zing_ccr_db_prod.research_export (
    id             BIGINT AUTO_INCREMENT NOT NULL,
    -- 导出批次号：一次导出一个批次，便于把「同一次外发」的多行归到一组
    export_code    VARCHAR(64)   NOT NULL,
    dataset_code   VARCHAR(64)   NOT NULL,
    -- 快照：导出当时数据集的真实状态。不靠 JOIN 回 research_dataset 查，
    -- 因为那张表的行数会随后续重建而变化，审计记录必须自证
    table_name     VARCHAR(128),
    row_count      BIGINT        DEFAULT 0 NOT NULL,
    column_count   INT           DEFAULT 0 NOT NULL,
    -- 导出格式：csv / xlsx
    file_format    VARCHAR(16)   NOT NULL,
    file_size      BIGINT        DEFAULT 0,
    -- 接收方与用途。这两列是审计的全部意义所在，故 NOT NULL
    recipient      VARCHAR(255)  NOT NULL,
    purpose        VARCHAR(1000) NOT NULL,
    -- 脱敏说明快照。导出给院外时必须能回答「做了哪些处理」
    desensitize_note VARCHAR(1000),
    -- 导出时的用户与 IP，事后追责的定位依据
    export_by      VARCHAR(64),
    export_ip      VARCHAR(128),
    tenant_id      VARCHAR(32),
    del_flag       CHAR(1)       DEFAULT '0' NOT NULL,
    del_by         VARCHAR(32),
    del_time       TIMESTAMP     NULL,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP     NULL,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP     NULL,
    sort_no        INT,
    status         VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_export_code UNIQUE (export_code),
    KEY idx_research_export_dataset (dataset_code, create_time),
    KEY idx_research_export_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据集导出审计（一行一次导出，用于事后追溯外发）';
