-- 044: 已发布的观测网关映射与运行记录。成功运行记录同时保存提交后的游标。
CREATE TABLE zing_ccr_db_prod.job_etl_gateway_mapping (
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '记录主键',
    channel_code   VARCHAR(40) NOT NULL COMMENT '抽取通道编码',
    revision_no    INT NOT NULL COMMENT '不可变的配置修订号',
    ds_code        VARCHAR(64) NOT NULL COMMENT '来源数据源编码',
    source_table   VARCHAR(64) NOT NULL COMMENT '来源表或已授权视图',
    record_col     VARCHAR(64) NOT NULL COMMENT '来源记录键列',
    patient_col    VARCHAR(64) NOT NULL COMMENT '已映射的 ICU 患者键列',
    code_col       VARCHAR(64) NOT NULL COMMENT '观测项目编码列',
    value_col      VARCHAR(64) NOT NULL COMMENT '观测原值列',
    unit_col       VARCHAR(64) NOT NULL COMMENT '观测单位列',
    time_col       VARCHAR(64) NOT NULL COMMENT '观测发生时间列',
    auto_col       VARCHAR(64) NOT NULL COMMENT '手工或设备标志列',
    cursor_col     VARCHAR(64) NOT NULL COMMENT '增量排序时间列',
    start_time     TIMESTAMP(6) NOT NULL COMMENT '抽取起点或运行开始时间',
    config_status  VARCHAR(16) NOT NULL COMMENT '草稿或发布状态',
    endpoint_hash  VARCHAR(64) COMMENT '发布时部署端点和模式的指纹',
    tenant_id      VARCHAR(32) COMMENT '租户标识',
    del_flag       CHAR(1) DEFAULT '0' NOT NULL COMMENT '删除标识',
    del_by         VARCHAR(32) COMMENT '删除人',
    del_time       TIMESTAMP NULL COMMENT '删除时刻',
    create_by      VARCHAR(32) COMMENT '创建人',
    create_time    TIMESTAMP NOT NULL COMMENT '创建时刻',
    update_by      VARCHAR(32) COMMENT '最后操作人',
    update_time    TIMESTAMP NULL COMMENT '最后更新时间',
    sort_no        INT COMMENT '排序号',
    status         VARCHAR(16) COMMENT '审计通用状态',
    CONSTRAINT pk_job_etl_gateway_mapping PRIMARY KEY (id),
    CONSTRAINT uq_job_etl_gateway_rev UNIQUE (channel_code, revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE zing_ccr_db_prod.job_etl_gateway_run (
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '记录主键',
    run_key        VARCHAR(48) NOT NULL COMMENT '成功批次或失败尝试的唯一键',
    channel_code   VARCHAR(40) NOT NULL COMMENT '抽取通道编码',
    revision_no    INT NOT NULL COMMENT '不可变的配置修订号',
    load_batch     VARCHAR(32) NOT NULL COMMENT 'ETL 批次号',
    run_status     VARCHAR(16) NOT NULL COMMENT '抽取结果',
    start_time     TIMESTAMP NOT NULL COMMENT '抽取起点或运行开始时间',
    end_time       TIMESTAMP NOT NULL COMMENT '本次运行结束时间',
    row_count      INT COMMENT '已核对的落地行数',
    has_more       CHAR(1) NOT NULL COMMENT '本轮读取范围之后仍有数据',
    cursor_time    TIMESTAMP(6) NULL COMMENT '成功发布的增量时间',
    cursor_key     VARCHAR(96) COMMENT '增量时间相同时用于续跑的记录键',
    last_error     VARCHAR(500) COMMENT '脱敏错误说明',
    tenant_id      VARCHAR(32) COMMENT '租户标识',
    del_flag       CHAR(1) DEFAULT '0' NOT NULL COMMENT '删除标识',
    del_by         VARCHAR(32) COMMENT '删除人',
    del_time       TIMESTAMP NULL COMMENT '删除时刻',
    create_by      VARCHAR(32) COMMENT '创建人',
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL COMMENT '创建时刻',
    update_by      VARCHAR(32) COMMENT '最后操作人',
    update_time    TIMESTAMP NULL COMMENT '最后更新时间',
    sort_no        INT COMMENT '排序号',
    status         VARCHAR(16) COMMENT '审计通用状态',
    CONSTRAINT pk_job_etl_gateway_run PRIMARY KEY (id),
    CONSTRAINT uq_job_etl_gateway_run_key UNIQUE (run_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX idx_job_etl_gateway_cursor
    ON zing_ccr_db_prod.job_etl_gateway_run (channel_code, run_status, id);

CREATE INDEX idx_job_etl_gateway_batch
    ON zing_ccr_db_prod.job_etl_gateway_run (load_batch, run_status);
