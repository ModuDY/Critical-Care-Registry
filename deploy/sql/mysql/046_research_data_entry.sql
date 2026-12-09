-- 046：受项目权限约束的研究侧录入。不修改 fact_*、患者关联或临床状态。
CREATE TABLE zing_ccr_db_prod.research_data_entry (
    id BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    project_code VARCHAR(64) NOT NULL COMMENT '课题编码',
    record_code VARCHAR(64) NOT NULL COMMENT '项目内记录编码',
    subject_code VARCHAR(64) NOT NULL COMMENT '去标识化研究对象编号，不存患者识别信息',
    values_json VARCHAR(4000) NOT NULL COMMENT '研究字段值，最多50项，每项128字符',
    revision_no INT DEFAULT 1 NOT NULL COMMENT '乐观锁版本号，修改必须匹配当前版本',
    tenant_id VARCHAR(32) COMMENT '租户标识',
    del_flag CHAR(1) DEFAULT '0' NOT NULL COMMENT '删除标志：0正常，1删除',
    del_by VARCHAR(32) COMMENT '删除人',
    del_time TIMESTAMP NULL COMMENT '删除时间',
    create_by VARCHAR(32) COMMENT '创建人',
    create_time TIMESTAMP NULL COMMENT '创建时间',
    update_by VARCHAR(32) COMMENT '修改人',
    update_time TIMESTAMP NULL COMMENT '修改时间',
    sort_no INT COMMENT '排序号',
    status VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_research_data_entry UNIQUE (project_code, record_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目研究录入，独立于临床事实层';
