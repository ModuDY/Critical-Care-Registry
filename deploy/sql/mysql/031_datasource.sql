-- 031：数据源配置 —— 多数据库连接配置的登记表。
--
-- 【为什么表名是 job_ 而不是 cfg_】
-- 命名规范 §2.2 只认 stg_/map_/dim_/fact_/derived_/research_ 六个数据层前缀，
-- 外加 job_ 这一个非数据层，并明令「不得据此新增其他看起来像层的前缀」。
-- 这张表是平台自己的配置（跟科研数据无关），按库里既有惯例归入非数据层：
-- job_sys_user、job_notify_message、job_audit_log 都是平台表，用的都是 job_。
-- 另设 cfg_ 的代价不是多一个词，而是前缀集合不再封闭——一旦开了这个口，
-- DBA 就无法从表名判断哪些表是正经数据，而那正是前缀存在的唯一理由。
-- 与 job_* 同一条约束：不授予研究者（见规范 §2.2 关于授权的那段）。
--
-- 【旧库升级】这张表在 2026-11 之前叫 cfg_datasource。已经建过它的环境执行一次：
--   RENAME TABLE zing_ccr_db_prod.cfg_datasource TO zing_ccr_db_prod.job_datasource;
-- 这条迁移不写进本脚本，是因为本脚本只在「目标库内暂无业务表」时被执行
-- （见 install.sh 的判据），而需要改名的一定不是空库 —— 写进来永远不会被跑到。
-- 不迁移的后果不是报错，而是页面读新表读不到、旧表数据成了没人敢删的孤儿。
--
-- 【这张表存什么、不存什么】
-- 存：配置项本身（类型、主机、端口、库名、账号、驱动类、连接串、池参数、启停）。
-- 不存：口令明文。口令列只放掩码（如 AB****9f），真实口令由部署目录下的
--   config/application.yml 外挂文件提供 —— 库会被备份、会被导出、会被拷走，
--   把数据库口令明文写进业务库，等于把「一次备份泄露」放大成「全院数据泄露」。
--
-- 【为什么后端不拿这张表去建连接】
-- 本轮的验收口径是「页面可点通、配置可增删」。真正的多库接入（Oracle、
-- SQL Server、人大金仓、南大通用、华为高斯）需要各库的 JDBC 驱动与方言适配，
-- 属于另一轮工程。因此本表当前是「配置登记 + 连接串校验 + 界面留存」，
-- 页面上的「检测」只做连接串结构校验并明确标注「未实际建连」——
-- 假装连通比不连通更危险：现场会以为已经接上了。
--
-- 【为什么连接串要单独一列，而不是每次从主机/端口/库名拼】
-- 各库的 URL 结构差异很大：Oracle 用 service name 或 SID 两种写法、
-- SQL Server 有实例名、达梦与金仓的写法又各不相同。允许整串覆盖，
-- 现场遇到非标准部署（集群、代理、多实例）时不必等发版。
-- 但保存时仍会与所选类型做一致性校验，避免「选了 MySQL 却贴了 Oracle 串」。

CREATE TABLE zing_ccr_db_prod.job_datasource (
    id               BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    ds_code          VARCHAR(64)  NOT NULL COMMENT '数据源编码，如 ds-source-his；对外引用用它，不用自增 id',
    ds_name          VARCHAR(128) NOT NULL COMMENT '数据源名称，如「HIS 生产库（只读）」',
    -- 数据库类型：MYSQL/MARIADB/ORACLE/SQLSERVER/POSTGRESQL/DM8/KINGBASE/GBASE8A/GAUSSDB/OCEANBASE/SQLITE
    db_type          VARCHAR(32)  NOT NULL COMMENT '数据库类型：MYSQL/MARIADB/ORACLE/SQLSERVER/POSTGRESQL/DM8/KINGBASE/GBASE8A/GAUSSDB/OCEANBASE/SQLITE；决定驱动类与 URL 模板',
    -- 用途角色决定平台怎么用它：SOURCE 源库（只读取数）/ STAGING 落地层
    -- / RESEARCH 科研库（唯一可写入）/ ETL ETL 专用连接
    db_role          VARCHAR(32)  DEFAULT 'SOURCE' NOT NULL COMMENT '用途：SOURCE 源库只读 / STAGING 落地层 / RESEARCH 科研库（唯一可写入） / ETL 抽取专用',
    host             VARCHAR(255) COMMENT '主机名或 IP；SQLite 留空',
    port             INT          COMMENT '端口；填 0 或留空表示用该类型默认端口',
    db_name          VARCHAR(128) COMMENT '数据库名 / 服务名（Oracle 填 service name 或 SID，见连接串示例）',
    schema_name      VARCHAR(128) COMMENT '模式名：达梦/金仓/高斯用模式，MySQL 留空（库名即模式）',
    username         VARCHAR(128) COMMENT '登录账号；需要只读账号——源库权限必须是只读，写入只落科研库',
    password_mask    VARCHAR(64)  COMMENT '口令掩码（如 AB****9f）；真实口令走部署目录 config/ 外挂文件，不入库——库会备份与导出',
    driver_class     VARCHAR(200) COMMENT 'JDBC 驱动类全名，如 com.mysql.cj.jdbc.Driver；由数据库类型自动带出，可覆盖',
    jdbc_url         VARCHAR(1000) COMMENT '完整连接串；允许整串覆盖以适配集群/代理/多实例，保存时与所选类型做一致性校验',
    extra_params     VARCHAR(500) COMMENT '附加参数，如 useSSL=false&serverTimezone=Asia/Shanghai；已包含在连接串里的不要重复填',
    conn_timeout_ms  INT          DEFAULT 10000 NOT NULL COMMENT '连接超时毫秒；页面查询 10 秒为宜，ETL 连接另按任务放宽',
    pool_max         INT          DEFAULT 8 NOT NULL COMMENT '连接池最大连接数；页面查询 8 足够，ETL 连接单独配置',
    pool_min         INT          DEFAULT 1 NOT NULL COMMENT '连接池最小空闲连接数',
    enabled          CHAR(1)      DEFAULT '1' NOT NULL COMMENT '启用标志：1 启用 0 停用；停用后不参与任何查询',
    is_default       CHAR(1)      DEFAULT '0' NOT NULL COMMENT '是否该用途下的默认数据源：1 默认 0 否；同一 db_role 只应有一条默认',
    -- 检测结果只记「连接串结构校验」的结论，不记真实连通性 ——
    -- 本版不建连，写「连通」是假的
    last_check_time  TIMESTAMP    NULL COMMENT '最近一次连接串校验时间',
    last_check_result VARCHAR(500) COMMENT '最近一次校验结论：只记结构校验（如「URL 前缀与类型匹配」），本版不建连，不记「已连通」',
    remark           VARCHAR(1000) COMMENT '备注：库的用途、停机窗口、只读账号申请单号等',
    tenant_id        VARCHAR(32)  COMMENT '租户标识',
    del_flag         CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by           VARCHAR(32)  COMMENT '删除人',
    del_time         TIMESTAMP    NULL COMMENT '删除时间',
    create_by        VARCHAR(32)  COMMENT '创建人',
    create_time      TIMESTAMP    NULL COMMENT '创建时间',
    update_by        VARCHAR(32)  COMMENT '更新人',
    update_time      TIMESTAMP    NULL COMMENT '更新时间',
    sort_no          INT          COMMENT '排序号',
    status           VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_job_datasource_code UNIQUE (ds_code),
    KEY idx_job_datasource_role (db_role, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='多数据库连接配置（登记与校验；口令只存掩码，本版不实际建连）';

-- 一条现存记录：本实例正在用的科研库。
-- 它由 application.yml 提供、实际连接不走本表，这里只是让页面有据可查，
-- 备注里写清这一点，避免有人以为改了这行就能换库。
INSERT INTO zing_ccr_db_prod.job_datasource
    (ds_code, ds_name, db_type, db_role, host, port, db_name, schema_name,
     username, password_mask, driver_class, jdbc_url, extra_params,
     conn_timeout_ms, pool_max, pool_min, enabled, is_default, remark,
     create_by, create_time, sort_no)
VALUES
    ('ds-research-local', '科研库（本实例）', 'MARIADB', 'RESEARCH', '127.0.0.1', 3306,
     'zing_ccr_db_prod', NULL, 'ccr_app', 'cc****pp',
     'org.mariadb.jdbc.Driver',
     'jdbc:mariadb://127.0.0.1:3306/zing_ccr_db_prod?useUnicode=true&characterEncoding=utf8&useSSL=false',
     'useSSL=false&serverTimezone=Asia/Shanghai', 10000, 8, 1, '1', '1',
     '实际连接由部署目录 config/application.yml 提供，本行仅作界面留存；改这里不会改变运行中的连接',
     'system', CURRENT_TIMESTAMP, 10);
