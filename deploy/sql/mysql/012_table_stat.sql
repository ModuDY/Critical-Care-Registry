-- MariaDB/MySQL：统计快照（大表计数的预计算缓存）。
-- 与 dm/012_table_stat.sql 逐列一致，仅自增写法与表选项不同。
--
-- 【为什么需要这张表】
-- 首页 KPI 要显示 fact_observation 的行数。该表装满后约 1,700 万行、8 GB，
-- 而院方 MariaDB 实例的 innodb_buffer_pool_size 只有 128 MB。
-- 对它做一次 COUNT(*) 就是一次全表扫描：buffer pool 无法容纳索引页，
-- 每页都要从磁盘读。实测装载速度掉到 300–850 行/秒就是这个原因。
--
-- 这不是假设，是一条规则被自己违反了：
-- tools/dm-probe/ProdGuard 立的第 3 条硬规则写的是
--   「禁止 COUNT(*) 扫千万级表，用 SELECT 1 ... LIMIT 1 判断有没有」
-- 而 ResearchQueryService 在 kpis() 与 dataNote() 里对它做了两次 COUNT(*)——
-- 每打开一次首页就扫一遍 8 GB。护栏只拦住了装载工具，没拦住查询。
--
-- 【范围：只处理真正超限的那一张】
-- 其余事实表最大约 67 万行、几十 MB，直接 COUNT 约 1 秒，改它们没有收益。
-- 因此本表当前只承载 fact_observation 的计数；若将来别的表也长到千万级，
-- 在装载器里加一行 write 即可，不必改表结构。
--
-- 【做法】
-- 装载器每批提交后把累计行数写进本表（累加，不需要重新 COUNT），
-- 页面读这张只有几行的表。计数从「每次查询 O(表大小)」变成「每次查询 O(1)」。
--
-- 【为什么按 (task_code, load_batch) 而不是只按表名】
-- 事实表的主键含 load_batch，同一张表可以同时存在多个批次的数据。
-- 页面显示的是「本批装了多少」，而不同批次的行数不同，
-- 只按表名存会让「换批号重跑后数字没变」这种问题查不出来。
-- 与 job_etl_checkpoint 同一个键结构，便于对照。
--
-- 【与直接 COUNT 的关系：不是替代，是（大部分情况下）替代】
-- 装载器在结束时做一次准确的对账 COUNT，把结果写进来；页面只读快照。
-- 若快照与事实表实际行数不一致（例如有人手工删了数据），
-- 那是数据事故，应当由 _refresh_time 过旧或与对账行数不符来暴露，
-- 而不是靠每次查询都重算掩盖过去。
--
-- 授权提示：与 job_etl_task 同属运维层，研究者账号无需本表权限
-- （页面读它由应用自己完成，研究者不直接查）。
CREATE TABLE zing_ccr_db_prod.job_table_stat (
    id            BIGINT AUTO_INCREMENT NOT NULL,
    -- 目标表名（本库内，如 fact_observation）
    table_name    VARCHAR(64)  NOT NULL,
    -- 产生该计数的通道，与 job_etl_task.task_code 同一命名（如 etl_fact_observation）
    task_code     VARCHAR(64)  NOT NULL,
    load_batch    VARCHAR(32)  NOT NULL,
    -- 该表该批次的行数。装载器按批累加，不重新 COUNT
    row_count     BIGINT       DEFAULT 0 NOT NULL,
    -- 本行由哪次运行写定。与 update_time 的区别：
    -- update_time 是数据库写入时刻，refresh_time 是「计数代表的那个数据时点」
    refresh_time  TIMESTAMP    NULL,
    update_time   TIMESTAMP    NULL,
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP    NULL,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP    NULL,
    update_by     VARCHAR(32),
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id),
    -- 同一张表同一批次只有一条统计：刷新是「更新这条」，不是再插一条
    CONSTRAINT uq_job_table_stat_key UNIQUE (table_name, load_batch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='统计快照（大表计数预计算，避免页面查询扫千万级表）';
