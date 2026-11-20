-- MariaDB/MySQL：ETL 运行控制（036） —— 任务级启停表 + 研究步骤计划日期
--
-- 【为什么"暂停"要有两张表各自的落点】
--   任务级「停用」= 配置：不再登记新批次，历史与统计全留  → job_etl_task_ctrl.enabled
--   批次级「暂停」= 运行时：本批不执行、也不算失败        → job_etl_task.run_status='paused'
-- 合成一个字段会立刻遇到语义冲突："停用了但正在跑的那一批算什么"、
-- "恢复时要不要把停用期间漏掉的批次补跑"。两个问题答案不同，就不能共用一个字段。
--
-- 【为什么不用内存标志做真相源】
-- 每次 tick 查库（pausedCodes()/disabledCodes()）。内存标志在双实例或重启后
-- 会与库不一致，而「暂停了却还在跑」是运维最不能接受的错 ——
-- 它比"没暂停成功"更糟：人会据此以为数据已经停住，然后去做别的操作。
--
-- 【为什么这张表没有种子】
-- 任务清单来自 EtlScheduler.handlers（代码里的处理器注册表），不是数据库。
-- 库里无行 = 默认启用、未暂停。给每个任务先插一行反而制造第二份清单：
-- 代码加了新通道而库里没插，就会出现"这个任务在控制页看不到"的怪现象。
--
-- 【plan_date 为什么加列而不建副表】
-- 029 刻意没有 sort_no/weight（不把研究流程做成可排序的评分），
-- 加一个日期列不违反那条纪律；而新建"步骤计划表"会立刻产生双写一致性负担
-- （确认步骤时写一张、改计划日期时写另一张），而收益只是一个可空日期。
--
-- 【幂等说明】
-- 本脚本不含 IF NOT EXISTS：MySQL 5.7 不支持 ADD COLUMN IF NOT EXISTS，
-- DM8 不支持 CREATE TABLE IF NOT EXISTS，写了就两端分叉。
-- 幂等由 DbInit 保证（它逐对象先查存在性再执行，见 023 文件头与 DbInitIdempotentTest）。
-- 用 DbRun 手工重跑本脚本会报"对象已存在"，这是预期行为，不是缺陷；
-- 迁移类语句（本文件没有）另用 NOT EXISTS 保证可重复执行。

-- ---------- 任务级启停 / 暂停 ----------
CREATE TABLE zing_ccr_db_prod.job_etl_task_ctrl (
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    task_code      VARCHAR(64)  NOT NULL COMMENT '通道编码，如 FACT_LAB；与 EtlTaskHandler.code 一致，不建外键——任务清单来自代码',
    task_name      VARCHAR(128) COMMENT '通道中文名，仅供控制页展示；改名不改调度语义',
    enabled        CHAR(1)      DEFAULT '1' NOT NULL COMMENT '是否参与调度：1 启用 / 0 停用（停用=不再登记新批次，历史与统计全留）',
    paused         CHAR(1)      DEFAULT '0' NOT NULL COMMENT '是否暂停：1 暂停（当前批次不执行、不算失败）/ 0 正常；与 enabled 语义不同，见文件头',
    batch_strategy VARCHAR(32)  DEFAULT 'DAILY' COMMENT '批次策略：DAILY 按日 / FULL 全量 / INCREMENT 增量；仅展示，不改调度语义',
    pause_by       VARCHAR(64)  COMMENT '暂停操作人登录名；与 pause_time 一起构成悬停提示「暂停于 11-20 14:03，操作人 admin」',
    pause_time     TIMESTAMP    NULL COMMENT '暂停时刻，取服务端时间',
    remark         VARCHAR(500) COMMENT '备注：为什么停用/暂停，如「源库在做归档，本周停」',
    tenant_id      VARCHAR(32)  COMMENT '租户标识',
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by         VARCHAR(32)  COMMENT '删除人',
    del_time       TIMESTAMP    NULL COMMENT '删除时间',
    create_by      VARCHAR(32)  COMMENT '创建人',
    create_time    TIMESTAMP    NULL COMMENT '创建时间',
    update_by      VARCHAR(32)  COMMENT '更新人',
    update_time    TIMESTAMP    NULL COMMENT '更新时间',
    sort_no        INT          COMMENT '排序号',
    status         VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_etl_task_ctrl_code UNIQUE (task_code),
    -- 每 tick 按 (enabled, paused) 取集合，故索引带上两列
    KEY idx_job_etl_task_ctrl_state (enabled, paused)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='ETL 任务级启停与暂停（一任务一行；DB 无行=默认启用未暂停，不种数据）';

-- ---------- 研究步骤的计划日期 ----------
-- 可空：029 的步骤本来就没有"计划"概念，补日期不该让历史行变成缺字段的坏数据。
-- NULL 的含义是"还没排期"，不是"已逾期" —— 里程碑扫描必须显式排除 NULL。
ALTER TABLE zing_ccr_db_prod.research_project_step
    ADD COLUMN plan_date DATE NULL
    COMMENT '计划完成日期；NULL=尚未排期（不等于逾期）。里程碑扫描只看非空且 done_time 为空的行';

-- 里程碑扫描的判据是 (del_flag, done_time, plan_date) 三元，索引按 plan_date 起头：
-- 扫的是"日期落在某区间内未完成的行"，而这类行在整表里是极少数
CREATE INDEX idx_research_project_step_plan ON zing_ccr_db_prod.research_project_step (plan_date);
