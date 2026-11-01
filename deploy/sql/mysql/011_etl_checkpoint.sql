-- MariaDB/MySQL：大表装载检查点（断点续跑）。
-- 与 dm/011_etl_checkpoint.sql 逐列一致，仅自增写法与表选项不同。
-- 命名遵循《表与字段命名规范》：全小写、主键 id、时间字段 _time 结尾、审计字段全套。
--
-- 【为什么需要这张表】
-- fact_observation 的源是 STG 1,812 万行，按院方实例实测约 845 行/秒，
-- 单次全量要跑约 6 小时。实测两次中断：
--   第 1840 秒失败 —— Hikari maxLifetime 到点主动关连接（已修为 7 小时）
--   第 5687 秒失败 —— Socket error 断连
-- 两次都装到约 190 万行后归零，因为装载器开头「按批号整批删除」。
-- 在 6 小时的任务上，「失败即清零」等价于「永远装不完」，与实例快慢无关。
--
-- 本表记录「某通道某批次的游标推进到哪」，每批提交后同步更新。
-- 重跑时从断点继续，最多只损失最后一批（2 万行）。
--
-- 【为什么单独一张表而不是给每张事实表加一列】
-- 11 个装载通道都要这个能力（观测 / 检验 / 血气 / 评分 / 出入量 / 用药 …），
-- 给每张事实表加列要动主键相关 DDL，且只能解决那几张表。
-- 一张通用的 (task_code, load_batch) 表对所有通道一次到位。
--
-- 【为什么 watermark 是 VARCHAR 而不是 BIGINT】
-- 各通道的游标类型不同：观测/评分/in/output 用 STG 的 id（BIGINT），
-- LIS 用 check_time（TIMESTAMP）。统一存字符串，
-- 由各装载器在读写时按自己的类型解析——存数字会丢失时间精度，
-- 存字符串则两类都能无损表达。

CREATE TABLE zing_ccr_db_prod.job_etl_checkpoint (
    id                 BIGINT AUTO_INCREMENT NOT NULL,
    task_code          VARCHAR(64)   NOT NULL,
    load_batch         VARCHAR(32)   NOT NULL,
    -- 游标位置。语义由各通道自己定义（见上），读取方必须与写入方同一口径
    watermark          VARCHAR(64)   NOT NULL,
    -- 已提交的行数，仅用于日志与运维观察，不参与断点判断（断点只认 watermark）
    loaded_count       BIGINT        DEFAULT 0 NOT NULL,
    update_time        TIMESTAMP     NULL,
    tenant_id          VARCHAR(32),
    del_flag           CHAR(1)       DEFAULT '0' NOT NULL,
    del_by             VARCHAR(32),
    del_time           TIMESTAMP     NULL,
    create_by          VARCHAR(32),
    create_time        TIMESTAMP     NULL,
    update_by          VARCHAR(32),
    sort_no            INT,
    status             VARCHAR(16),
    PRIMARY KEY (id),
    -- 同一通道同一批次只有一条检查点：续跑是「更新这条」，不是再插一条
    CONSTRAINT uq_job_etl_checkpoint_key UNIQUE (task_code, load_batch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='大表装载检查点（断点续跑，按批次记录游标）';
