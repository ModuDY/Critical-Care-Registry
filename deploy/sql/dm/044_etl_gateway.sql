-- 044: 已发布的观测网关映射与运行记录。成功运行记录同时保存提交后的游标。
CREATE TABLE zing_ccr_db_prod.job_etl_gateway_mapping (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    channel_code   VARCHAR(40) NOT NULL,
    revision_no    INT NOT NULL,
    ds_code        VARCHAR(64) NOT NULL,
    source_table   VARCHAR(64) NOT NULL,
    record_col     VARCHAR(64) NOT NULL,
    patient_col    VARCHAR(64) NOT NULL,
    code_col       VARCHAR(64) NOT NULL,
    value_col      VARCHAR(64) NOT NULL,
    unit_col       VARCHAR(64) NOT NULL,
    time_col       VARCHAR(64) NOT NULL,
    auto_col       VARCHAR(64) NOT NULL,
    cursor_col     VARCHAR(64) NOT NULL,
    start_time     TIMESTAMP(6) NOT NULL,
    config_status  VARCHAR(16) NOT NULL,
    endpoint_hash  VARCHAR(64),
    tenant_id      VARCHAR(32),
    del_flag       CHAR(1) DEFAULT '0' NOT NULL,
    del_by         VARCHAR(32),
    del_time       TIMESTAMP NULL,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP NOT NULL,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP NULL,
    sort_no        INT,
    status         VARCHAR(16),
    CONSTRAINT pk_job_etl_gateway_mapping PRIMARY KEY (id),
    CONSTRAINT uq_job_etl_gateway_rev UNIQUE (channel_code, revision_no)
);

CREATE TABLE zing_ccr_db_prod.job_etl_gateway_run (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    run_key        VARCHAR(48) NOT NULL,
    channel_code   VARCHAR(40) NOT NULL,
    revision_no    INT NOT NULL,
    load_batch     VARCHAR(32) NOT NULL,
    run_status     VARCHAR(16) NOT NULL,
    start_time     TIMESTAMP NOT NULL,
    end_time       TIMESTAMP NOT NULL,
    row_count      INT,
    has_more       CHAR(1) NOT NULL,
    cursor_time    TIMESTAMP(6) NULL,
    cursor_key     VARCHAR(96),
    last_error     VARCHAR(500),
    tenant_id      VARCHAR(32),
    del_flag       CHAR(1) DEFAULT '0' NOT NULL,
    del_by         VARCHAR(32),
    del_time       TIMESTAMP NULL,
    create_by      VARCHAR(32),
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_by      VARCHAR(32),
    update_time    TIMESTAMP NULL,
    sort_no        INT,
    status         VARCHAR(16),
    CONSTRAINT pk_job_etl_gateway_run PRIMARY KEY (id),
    CONSTRAINT uq_job_etl_gateway_run_key UNIQUE (run_key)
);

CREATE INDEX idx_job_etl_gateway_cursor
    ON zing_ccr_db_prod.job_etl_gateway_run (channel_code, run_status, id);

CREATE INDEX idx_job_etl_gateway_batch
    ON zing_ccr_db_prod.job_etl_gateway_run (load_batch, run_status);

COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.id IS '记录主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.channel_code IS '抽取通道编码';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.revision_no IS '不可变的配置修订号';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.ds_code IS '来源数据源编码';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.source_table IS '来源表或已授权视图';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.record_col IS '来源记录键列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.patient_col IS '已映射的 ICU 患者键列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.code_col IS '观测项目编码列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.value_col IS '观测原值列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.unit_col IS '观测单位列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.time_col IS '观测发生时间列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.auto_col IS '手工或设备标志列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.cursor_col IS '增量排序时间列';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.start_time IS '抽取起点或运行开始时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.config_status IS '草稿或发布状态';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.endpoint_hash IS '发布时部署端点和模式的指纹';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.del_flag IS '删除标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.del_time IS '删除时刻';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.create_time IS '创建时刻';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.update_by IS '最后操作人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.update_time IS '最后更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_mapping.status IS '审计通用状态';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.id IS '记录主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.run_key IS '成功批次或失败尝试的唯一键';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.channel_code IS '抽取通道编码';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.revision_no IS '不可变的配置修订号';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.load_batch IS 'ETL 批次号';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.run_status IS '抽取结果';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.start_time IS '抽取起点或运行开始时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.end_time IS '本次运行结束时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.row_count IS '已核对的落地行数';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.has_more IS '本轮读取范围之后仍有数据';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.cursor_time IS '成功发布的增量时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.cursor_key IS '增量时间相同时用于续跑的记录键';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.last_error IS '脱敏错误说明';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.del_flag IS '删除标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.del_time IS '删除时刻';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.create_time IS '创建时刻';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.update_by IS '最后操作人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.update_time IS '最后更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_gateway_run.status IS '审计通用状态';
