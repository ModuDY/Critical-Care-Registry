-- ================================================================
-- 016 数据集导出审计（DM8 / 达梦）
--
-- 【为什么导出必须留痕，而不是「生成文件就完事」】
-- 数据集一旦离开本系统，就不再受本系统的权限、日志、脱敏控制。
-- 医院数据外流的事故里，绝大多数不是「被黑客拖库」，而是
-- 「某个人导了一份表，谁都不知道导了哪批人、导给了谁」。
-- 出事时唯一的追溯手段就是这张表：谁、什么时候、导了哪个数据集、
-- 多少行、给了谁、用途是什么。
--
-- 【方言差异（与 mysql/016 的四处不同）】
--   ① 自增：BIGINT IDENTITY(1,1)，不是 AUTO_INCREMENT
--   ② 主键：命名约束 CONSTRAINT pk_xxx PRIMARY KEY
--   ③ 注释：COMMENT ON TABLE/COLUMN 独立语句
--   ④ 索引：CREATE INDEX 独立语句，不写在建表体内
-- ================================================================

CREATE TABLE zing_ccr_db_prod.research_export (
    id             BIGINT IDENTITY(1,1) NOT NULL,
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
    del_time       TIMESTAMP,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP,
    sort_no        INT,
    status         VARCHAR(16),
    CONSTRAINT pk_research_export PRIMARY KEY (id),
    CONSTRAINT uq_research_export_code UNIQUE (export_code)
);

COMMENT ON TABLE zing_ccr_db_prod.research_export IS '数据集导出审计（一行一次导出，用于事后追溯外发）';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.export_code IS '导出批次号';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.dataset_code IS '被导出的数据集编码';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.table_name IS '导出时的物理表名快照';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.row_count IS '导出时真实行数快照';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.column_count IS '导出时列数快照';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.file_format IS 'CSV / XLSX';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.file_size IS '导出文件字节数';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.recipient IS '数据接收方（审计必填）';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.purpose IS '用途说明（审计必填）';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.desensitize_note IS '脱敏处理说明快照；导出院外时须能回答「做过哪些处理」';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.export_by IS '导出人';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.export_ip IS '导出请求来源 IP';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_export.status IS '状态';

CREATE INDEX idx_research_export_dataset ON zing_ccr_db_prod.research_export (dataset_code, create_time);
CREATE INDEX idx_research_export_time ON zing_ccr_db_prod.research_export (create_time);
