-- DM8：统计快照（大表计数的预计算缓存）。
-- 与 mysql/012_table_stat.sql 逐列一致，仅自增写法与表选项不同。
-- 背景与取舍见 mysql 侧同名文件的文件头，这里不重复。
--
-- 授权提示：与 job_etl_task 同属运维层，研究者账号不应授予本表权限。
CREATE TABLE zing_ccr_db_prod.job_table_stat (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    table_name    VARCHAR(64)  NOT NULL,
    task_code     VARCHAR(64)  NOT NULL,
    load_batch    VARCHAR(32)  NOT NULL,
    row_count     BIGINT       DEFAULT 0 NOT NULL,
    refresh_time  TIMESTAMP,
    update_time   TIMESTAMP,
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP,
    update_by     VARCHAR(32),
    sort_no       INT,
    status        VARCHAR(16),
    CONSTRAINT pk_job_table_stat PRIMARY KEY (id),
    CONSTRAINT uq_job_table_stat_key UNIQUE (table_name, load_batch)
);
COMMENT ON TABLE zing_ccr_db_prod.job_table_stat
    IS '统计快照（大表计数预计算，避免页面查询扫千万级表）';
COMMENT ON COLUMN zing_ccr_db_prod.job_table_stat.refresh_time
    IS '计数代表的数据时点；与 update_time（数据库写入时刻）区分';
