-- 自定义宽表与基线表一一对应。仅存汇总结果，历史版本随数据集权限和状态读取。
CREATE TABLE zing_ccr_db_prod.research_baseline_snapshot (
    id BIGINT IDENTITY(1,1) NOT NULL,
    dataset_code VARCHAR(64) NOT NULL,
    result_json CLOB NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(32),
    del_flag CHAR(1) DEFAULT '0' NOT NULL,
    del_by VARCHAR(64),
    del_time TIMESTAMP NULL,
    create_by VARCHAR(64),
    create_time TIMESTAMP NULL,
    update_by VARCHAR(64),
    update_time TIMESTAMP NULL,
    sort_no INT,
    status VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_baseline_snapshot UNIQUE (dataset_code)
);
COMMENT ON TABLE zing_ccr_db_prod.research_baseline_snapshot IS '自定义科研宽表的冻结基线表';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.dataset_code IS '关联的唯一宽表版本编码';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.result_json IS '冻结时的基线表汇总结果';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.snapshot_hash IS '版本、宽表清单和汇总结果的 SHA-256';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.del_flag IS '删除标志';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.update_by IS '修改人';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.update_time IS '修改时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_baseline_snapshot.status IS '状态';
