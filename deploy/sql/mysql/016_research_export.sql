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
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    -- 导出批次号：一次导出一个批次，便于把「同一次外发」的多行归到一组
    export_code    VARCHAR(64)   NOT NULL COMMENT '导出批次号：同一次外发的多行归到一组',
    dataset_code   VARCHAR(64)   NOT NULL COMMENT '数据集编码，对应 research_dataset.dataset_code',
    -- 快照：导出当时数据集的真实状态。不靠 JOIN 回 research_dataset 查，
    -- 因为那张表的行数会随后续重建而变化，审计记录必须自证
    table_name     VARCHAR(128)  COMMENT '导出当时的物理宽表名快照；不反查 research_dataset，审计须自证',
    row_count      BIGINT        DEFAULT 0 NOT NULL COMMENT '导出时的行数快照',
    column_count   INT           DEFAULT 0 NOT NULL COMMENT '导出时的列数快照',
    -- 导出格式：csv / xlsx
    file_format    VARCHAR(16)   NOT NULL COMMENT '导出格式：csv / xlsx',
    file_size      BIGINT        DEFAULT 0 COMMENT '导出文件字节数',
    -- 接收方与用途。这两列是审计的全部意义所在，故 NOT NULL
    recipient      VARCHAR(255)  NOT NULL COMMENT '数据接收方（必填，审计依据）',
    purpose        VARCHAR(1000) NOT NULL COMMENT '数据用途（必填，审计依据）',
    -- 脱敏说明快照。导出给院外时必须能回答「做了哪些处理」
    desensitize_note VARCHAR(1000) COMMENT '脱敏处理说明快照；导出院外时须能回答「做过哪些处理」',
    -- 导出时的用户与 IP，事后追责的定位依据
    export_by      VARCHAR(64)   COMMENT '导出操作人账号，事后追责的定位依据',
    export_ip      VARCHAR(128)  COMMENT '导出操作来源 IP，事后追责的定位依据',
    tenant_id      VARCHAR(32)   COMMENT '租户标识',
    del_flag       CHAR(1)       DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by         VARCHAR(32)   COMMENT '删除人',
    del_time       TIMESTAMP     NULL COMMENT '删除时间',
    create_by      VARCHAR(32)   COMMENT '创建人',
    create_time    TIMESTAMP     NULL COMMENT '创建时间',
    update_by      VARCHAR(32)   COMMENT '更新人',
    update_time    TIMESTAMP     NULL COMMENT '更新时间',
    sort_no        INT           COMMENT '排序号',
    status         VARCHAR(16)   COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_research_export_code UNIQUE (export_code),
    KEY idx_research_export_dataset (dataset_code, create_time),
    KEY idx_research_export_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据集导出审计（一行一次导出，用于事后追溯外发）';
