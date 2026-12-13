-- 自定义宽表与基线表一一对应。仅存汇总结果，历史版本随数据集权限和状态读取。
CREATE TABLE IF NOT EXISTS zing_ccr_db_prod.research_baseline_snapshot (
    id BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    dataset_code VARCHAR(64) NOT NULL COMMENT '关联的唯一宽表版本编码',
    result_json LONGTEXT NOT NULL COMMENT '冻结时的基线表汇总结果',
    snapshot_hash VARCHAR(64) NOT NULL COMMENT '版本、宽表清单和汇总结果的 SHA-256',
    tenant_id VARCHAR(32) COMMENT '租户标识',
    del_flag CHAR(1) DEFAULT '0' NOT NULL COMMENT '删除标志',
    del_by VARCHAR(64) COMMENT '删除人',
    del_time TIMESTAMP NULL COMMENT '删除时间',
    create_by VARCHAR(64) COMMENT '创建人',
    create_time TIMESTAMP NULL COMMENT '创建时间',
    update_by VARCHAR(64) COMMENT '修改人',
    update_time TIMESTAMP NULL COMMENT '修改时间',
    sort_no INT COMMENT '排序号',
    status VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_baseline_snapshot UNIQUE (dataset_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='自定义科研宽表的冻结基线表';
