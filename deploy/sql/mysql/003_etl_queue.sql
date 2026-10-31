-- MariaDB/MySQL：ETL 任务队列（任务 T1.4）。
-- 与 dm/003_etl_queue.sql 逐列一致，仅自增写法与表选项不同。
-- 命名遵循《表与字段命名规范》：全小写、主键 id、时间字段 _time 结尾、审计字段全套。

CREATE TABLE zing_ccr_db_prod.job_etl_task (
    id                 BIGINT AUTO_INCREMENT NOT NULL,
    task_code          VARCHAR(64)   NOT NULL,
    load_batch         VARCHAR(32)   NOT NULL,
    window_start_time  TIMESTAMP     NOT NULL,
    window_end_time    TIMESTAMP     NOT NULL,
    run_status         VARCHAR(16)   DEFAULT 'ready' NOT NULL,
    -- 租约：抢占者与到期时间。进程被 kill 或容器被重启时，
    -- 没有租约回收的话这条任务会永远停在 'running'，后续批次全部卡死。
    lease_owner        VARCHAR(128),
    lease_expire_time  TIMESTAMP NULL,
    attempt_count      INT           DEFAULT 0 NOT NULL,
    last_error         VARCHAR(2000),
    start_time         TIMESTAMP NULL,
    end_time           TIMESTAMP NULL,
    tenant_id          VARCHAR(32),
    del_flag           CHAR(1)       DEFAULT '0',
    del_by             VARCHAR(32),
    del_time           TIMESTAMP NULL,
    create_by          VARCHAR(32),
    create_time        TIMESTAMP NULL,
    update_by          VARCHAR(32),
    update_time        TIMESTAMP NULL,
    sort_no            INT,
    status             VARCHAR(16),
    PRIMARY KEY (id),
    -- 同一通道同一批次只能有一条任务：重跑是「重置这条任务」，不是再插一条
    CONSTRAINT uq_job_etl_task_key UNIQUE (task_code, load_batch),
    -- 领取任务的检索路径：按状态找 ready，或按租约到期找可回收的 running
    KEY idx_job_etl_task_status (run_status, lease_expire_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='ETL 任务队列（抢占式领取，防重入）';
