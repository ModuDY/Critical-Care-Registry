-- DM8：数据源配置 —— 多数据库连接配置的登记表。
--
-- 表名为什么是 job_ 而不是 cfg_，见 mysql/031 头部那一段（与方言无关）。
--
-- 业务理由与字段口径与 mysql/031 完全一致，这里只写方言差异：
--   ① 自增：BIGINT IDENTITY(1,1)
--   ② 索引：独立 CREATE INDEX
--   ③ 注释：COMMENT ON
--   ④ 表选项：无 ENGINE/CHARSET

CREATE TABLE zing_ccr_db_prod.job_datasource (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    ds_code           VARCHAR(64)  NOT NULL,
    ds_name           VARCHAR(128) NOT NULL,
    db_type           VARCHAR(32)  NOT NULL,
    db_role           VARCHAR(32)  DEFAULT 'SOURCE' NOT NULL,
    host              VARCHAR(255),
    port              INT,
    db_name           VARCHAR(128),
    schema_name       VARCHAR(128),
    username          VARCHAR(128),
    password_mask     VARCHAR(64),
    driver_class      VARCHAR(200),
    jdbc_url          VARCHAR(1000),
    extra_params      VARCHAR(500),
    conn_timeout_ms   INT          DEFAULT 10000 NOT NULL,
    pool_max          INT          DEFAULT 8 NOT NULL,
    pool_min          INT          DEFAULT 1 NOT NULL,
    enabled           CHAR(1)      DEFAULT '1' NOT NULL,
    is_default        CHAR(1)      DEFAULT '0' NOT NULL,
    last_check_time   TIMESTAMP,
    last_check_result VARCHAR(500),
    remark            VARCHAR(1000),
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)      DEFAULT '0' NOT NULL,
    del_by            VARCHAR(32),
    del_time          TIMESTAMP,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP,
    sort_no           INT,
    status            VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_job_datasource_code UNIQUE (ds_code)
);

CREATE INDEX idx_job_datasource_role
    ON zing_ccr_db_prod.job_datasource (db_role, enabled);

COMMENT ON TABLE zing_ccr_db_prod.job_datasource
    IS '多数据库连接配置（登记与校验；口令只存掩码，本版不实际建连）';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.ds_code           IS '数据源编码，如 ds-source-his；对外引用用它，不用自增 id';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.ds_name           IS '数据源名称，如「HIS 生产库（只读）」';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.db_type           IS '数据库类型：MYSQL/MARIADB/ORACLE/SQLSERVER/POSTGRESQL/DM8/KINGBASE/GBASE8A/GAUSSDB/OCEANBASE/SQLITE；决定驱动类与 URL 模板';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.db_role           IS '用途：SOURCE 源库只读 / STAGING 落地层 / RESEARCH 科研库（唯一可写入） / ETL 抽取专用';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.host              IS '主机名或 IP；SQLite 留空';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.port              IS '端口；填 0 或留空表示用该类型默认端口';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.db_name           IS '数据库名 / 服务名（Oracle 填 service name 或 SID，见连接串示例）';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.schema_name       IS '模式名：达梦/金仓/高斯用模式，MySQL 留空（库名即模式）';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.username          IS '登录账号；需要只读账号——源库权限必须是只读，写入只落科研库';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.password_mask     IS '口令掩码（如 AB****9f）；真实口令走部署目录 config/ 外挂文件，不入库——库会备份与导出';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.driver_class       IS 'JDBC 驱动类全名，如 com.mysql.cj.jdbc.Driver；由数据库类型自动带出，可覆盖';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.jdbc_url           IS '完整连接串；允许整串覆盖以适配集群/代理/多实例，保存时与所选类型做一致性校验';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.extra_params       IS '附加参数，如 useSSL=false&serverTimezone=Asia/Shanghai；已包含在连接串里的不要重复填';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.conn_timeout_ms    IS '连接超时毫秒；页面查询 10 秒为宜，ETL 连接另按任务放宽';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.pool_max           IS '连接池最大连接数；页面查询 8 足够，ETL 连接单独配置';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.pool_min           IS '连接池最小空闲连接数';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.enabled            IS '启用标志：1 启用 0 停用；停用后不参与任何查询';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.is_default         IS '是否该用途下的默认数据源：1 默认 0 否；同一 db_role 只应有一条默认';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.last_check_time    IS '最近一次连接串校验时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.last_check_result  IS '最近一次校验结论：只记结构校验（如「URL 前缀与类型匹配」），本版不建连，不记「已连通」';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.remark             IS '备注：库的用途、停机窗口、只读账号申请单号等';

-- 字段注释（本批补齐）：DM8 里 -- 行注释不进 information_schema，
-- 现场查字段含义只认 COMMENT ON COLUMN。文案与 mysql 版逐字一致。
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.tenant_id IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.del_flag IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.sort_no IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_datasource.status IS '状态';

-- 一条现存记录：本实例正在用的科研库（实际连接由 config/application.yml 提供，本行仅作界面留存）
INSERT INTO zing_ccr_db_prod.job_datasource
    (ds_code, ds_name, db_type, db_role, host, port, db_name, schema_name,
     username, password_mask, driver_class, jdbc_url, extra_params,
     conn_timeout_ms, pool_max, pool_min, enabled, is_default, remark,
     create_by, create_time, sort_no)
VALUES ('ds-research-local', '科研库（本实例）', 'DM8', 'RESEARCH', '127.0.0.1', 5236,
        'zing_ccr_db_prod', 'ZING_CCR_DB_PROD', 'ccr_app', 'cc****pp',
        'dm.jdbc.driver.DmDriver',
        'jdbc:dm://127.0.0.1:5236?schema=ZING_CCR_DB_PROD',
        'useUnicode=true&characterEncoding=utf8', 10000, 8, 1, '1', '1',
        '实际连接由部署目录 config/application.yml 提供，本行仅作界面留存；改这里不会改变运行中的连接',
        'system', CURRENT_TIMESTAMP, 10);
