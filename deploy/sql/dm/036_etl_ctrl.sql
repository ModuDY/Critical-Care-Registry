-- DM8：ETL 运行控制（036） —— 与 mysql/036_etl_ctrl.sql 逐列同构
-- 差异：自增写法、无 ENGINE/CHARSET、注释独立成句、索引独立 CREATE、ALTER 一条一列。
-- 幂等说明见 MySQL 版文件头（DM8 不支持 CREATE TABLE IF NOT EXISTS）。
--
-- 【VARCHAR 长度 ×3】DM 侧 VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计，而中文
-- UTF-8 占 3 字节，故一律按 MySQL 侧字符数的 3 倍声明（依据
-- docs/事实层与DQ列契约.md §62，做法同 dm/004_p1_dims.sql 文件头）。
-- 两版列宽看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改。

CREATE TABLE zing_ccr_db_prod.job_etl_task_ctrl (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    task_code      VARCHAR(192)  NOT NULL,
    task_name      VARCHAR(384),
    enabled        CHAR(1)      DEFAULT '1' NOT NULL,
    paused         CHAR(1)      DEFAULT '0' NOT NULL,
    batch_strategy VARCHAR(96)  DEFAULT 'DAILY',
    pause_by       VARCHAR(192),
    pause_time     TIMESTAMP    NULL,
    remark         VARCHAR(1500),
    tenant_id      VARCHAR(96),
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL,
    del_by         VARCHAR(96),
    del_time       TIMESTAMP    NULL,
    create_by      VARCHAR(96),
    create_time    TIMESTAMP    NULL,
    update_by      VARCHAR(96),
    update_time    TIMESTAMP    NULL,
    sort_no        INT,
    status         VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_etl_task_ctrl_code UNIQUE (task_code)
);

CREATE INDEX idx_job_etl_task_ctrl_state ON zing_ccr_db_prod.job_etl_task_ctrl (enabled, paused);

COMMENT ON TABLE zing_ccr_db_prod.job_etl_task_ctrl
    IS 'ETL 任务级启停与暂停（一任务一行；DB 无行=默认启用未暂停，不种数据）';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.id             IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.task_code      IS '通道编码，如 FACT_LAB；与 EtlTaskHandler.code 一致，不建外键——任务清单来自代码';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.task_name      IS '通道中文名，仅供控制页展示；改名不改调度语义';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.enabled        IS '是否参与调度：1 启用 / 0 停用（停用=不再登记新批次，历史与统计全留）';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.paused         IS '是否暂停：1 暂停（当前批次不执行、不算失败）/ 0 正常；与 enabled 语义不同，见文件头';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.batch_strategy IS '批次策略：DAILY 按日 / FULL 全量 / INCREMENT 增量；仅展示，不改调度语义';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.pause_by       IS '暂停操作人登录名；与 pause_time 一起构成悬停提示「暂停于 11-20 14:03，操作人 admin」';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.pause_time     IS '暂停时刻，取服务端时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.remark         IS '备注：为什么停用/暂停，如「源库在做归档，本周停」';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.tenant_id      IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.del_flag       IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.del_by         IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.del_time       IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.create_by      IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.create_time    IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.update_by      IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.update_time    IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.sort_no        IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_task_ctrl.status         IS '状态';

-- 一条 ALTER 只加一列（DM 不支持逗号多列）
ALTER TABLE zing_ccr_db_prod.research_project_step ADD COLUMN plan_date DATE NULL;

COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.plan_date
    IS '计划完成日期；NULL=尚未排期（不等于逾期）。里程碑扫描只看非空且 done_time 为空的行';

CREATE INDEX idx_research_project_step_plan ON zing_ccr_db_prod.research_project_step (plan_date);
