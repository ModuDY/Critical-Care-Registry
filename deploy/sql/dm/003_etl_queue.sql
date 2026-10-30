-- DM8：ETL 任务队列（任务 T1.4）。
-- 命名遵循《表与字段命名规范》：全小写、主键 id、时间字段 _time 结尾、审计字段全套。
--
-- 为什么用数据库表而不是 MQ：单容器部署没有第二个中间件（方案 §638）。
-- 为什么放 ICU_STG 而不是 ICU_RESEARCH：研究者对 ICU_RESEARCH 有读权限，
--   调度状态属内部运行信息，不该出现在研究者可见的 schema 里。
--
-- 状态取值用小写（'ready'/'running'/...），与既有 map_patient.match_status
-- 的 'matched' 保持同一风格。
CREATE TABLE ICU_STG.job_etl_task (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    task_code          VARCHAR(64)   NOT NULL,
    load_batch         VARCHAR(32)   NOT NULL,
    window_start_time  TIMESTAMP     NOT NULL,
    window_end_time    TIMESTAMP     NOT NULL,
    run_status         VARCHAR(16)   DEFAULT 'ready' NOT NULL,
    -- 租约：抢占者与到期时间。进程被 kill 或容器被重启时，
    -- 没有租约回收的话这条任务会永远停在 'running'，后续批次全部卡死。
    lease_owner        VARCHAR(128),
    lease_expire_time  TIMESTAMP,
    attempt_count      INT           DEFAULT 0 NOT NULL,
    last_error         VARCHAR(2000),
    start_time         TIMESTAMP,
    end_time           TIMESTAMP,
    tenant_id          VARCHAR(32),
    del_flag           CHAR(1)       DEFAULT '0',
    del_by             VARCHAR(32),
    del_time           TIMESTAMP,
    create_by          VARCHAR(32),
    create_time        TIMESTAMP,
    update_by          VARCHAR(32),
    update_time        TIMESTAMP,
    sort_no            INT,
    status             VARCHAR(16),
    CONSTRAINT pk_job_etl_task PRIMARY KEY (id),
    -- 同一通道同一批次只能有一条任务：重跑是「重置这条任务」，不是再插一条
    CONSTRAINT uq_job_etl_task_key UNIQUE (task_code, load_batch)
);
COMMENT ON TABLE ICU_STG.job_etl_task IS 'ETL 任务队列（抢占式领取，防重入）';

-- 领取任务的检索路径：按状态找 ready，或按租约到期找可回收的 running
CREATE INDEX idx_job_etl_task_status ON ICU_STG.job_etl_task (run_status, lease_expire_time);
