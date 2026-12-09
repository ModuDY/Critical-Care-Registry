-- 046：与 MySQL 版本列及约束一致；不修改临床事实数据。
CREATE TABLE zing_ccr_db_prod.research_data_entry (
    id BIGINT IDENTITY(1,1) NOT NULL,
    project_code VARCHAR(64) NOT NULL,
    record_code VARCHAR(64) NOT NULL,
    subject_code VARCHAR(64) NOT NULL,
    values_json VARCHAR(4000) NOT NULL,
    revision_no INT DEFAULT 1 NOT NULL,
    tenant_id VARCHAR(32),
    del_flag CHAR(1) DEFAULT '0' NOT NULL,
    del_by VARCHAR(32),
    del_time TIMESTAMP NULL,
    create_by VARCHAR(32),
    create_time TIMESTAMP NULL,
    update_by VARCHAR(32),
    update_time TIMESTAMP NULL,
    sort_no INT,
    status VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_data_entry UNIQUE (project_code, record_code)
);
COMMENT ON TABLE zing_ccr_db_prod.research_data_entry IS '项目研究录入，独立于临床事实层';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.project_code IS '课题编码';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.record_code IS '项目内记录编码';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.subject_code IS '去标识化研究对象编号，不存患者识别信息';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.values_json IS '研究字段值，最多50项，每项128字符';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.revision_no IS '乐观锁版本号';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.del_flag IS '删除标志';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.update_by IS '修改人';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.update_time IS '修改时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_data_entry.status IS '状态';
