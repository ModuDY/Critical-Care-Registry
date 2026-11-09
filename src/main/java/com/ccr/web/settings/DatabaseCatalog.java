package com.ccr.web.settings;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 数据库类型目录：驱动类、URL 模板、默认端口、依赖坐标、现场注意事项。
 *
 * <p><b>为什么单独一个类，而不是写在页面的下拉框里</b>：
 * 这十一种库的 URL 写法差异极大（Oracle 的 SID 与 service name 是两种串、
 * SQL Server 用分号分隔参数、达梦与金仓带 schema 参数），而配置页右侧要
 * 「边上放一个示例」。示例如果只存在于某个 HTML 里，后端就没法在保存时
 * 做一致性校验 —— 会出现「选了 MySQL 却贴了 Oracle 串」也能存进去，
 * 等到真正接入那天才发现配错了。目录放在后端，前端下拉与后端校验同源。
 *
 * <p><b>关于「本版不实际建连」</b>：目录里的驱动类与依赖坐标是真实值，
 * 但平台当前只引入 MariaDB 与达梦两种驱动。Oracle / SQL Server / 金仓 /
 * 南大通用 / 高斯要真正接入，需在 pom 里补依赖并做方言适配 ——
 * 那属于另一轮工程。本版的作用是：让现场把连接信息一次填对、存下来、
 * 导得走，等驱动到位时不必重新问一遍 DBA。
 */
public final class DatabaseCatalog {

    private DatabaseCatalog() {
    }

    /**
     * 一种数据库的接入契约。
     *
     * @param type         类型码（存入 cfg_datasource.db_type）
     * @param label        中文名
     * @param vendor       厂商
     * @param defaultPort  默认端口；0 表示无端口概念（SQLite）
     * @param driverClass  JDBC 驱动类全名
     * @param urlPrefix    URL 前缀，用于保存时的一致性校验
     * @param urlTemplate  URL 模板（{host}/{port}/{db}/{schema} 为占位）
     * @param urlExample   一份完整可读的示例串，配置页右侧直接展示
     * @param dependency   Maven 依赖坐标
     * @param notes        现场注意事项，逐条短句
     */
    public record DbType(String type, String label, String vendor, int defaultPort,
                         String driverClass, String urlPrefix, String urlTemplate,
                         String urlExample, String dependency, List<String> notes) {
    }

    public static final List<DbType> ALL = List.of(
            new DbType("MYSQL", "MySQL", "Oracle", 3306,
                    "com.mysql.cj.jdbc.Driver", "jdbc:mysql:",
                    "jdbc:mysql://{host}:{port}/{db}?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai",
                    "jdbc:mysql://192.0.2.11:3306/his?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai",
                    "com.mysql:mysql-connector-j",
                    List.of("8.x 必须写 serverTimezone，否则时间列会整体偏移 8 小时",
                            "源库账号要是只读账号：SELECT 权限即可，不要给 INSERT/UPDATE",
                            "大表抽取前确认 wait_timeout 与 net_write_timeout，默认值偏低会中途断连")),

            new DbType("MARIADB", "MariaDB", "MariaDB Foundation", 3306,
                    "org.mariadb.jdbc.Driver", "jdbc:mariadb:",
                    "jdbc:mariadb://{host}:{port}/{db}?useUnicode=true&characterEncoding=utf8&useSSL=false",
                    "jdbc:mariadb://192.0.2.11:3306/zing_ccr_db_prod?useUnicode=true&characterEncoding=utf8&useSSL=false",
                    "org.mariadb.jdbc:mariadb-java-client",
                    List.of("平台当前默认驱动，jar 已内置，无需额外部署",
                            "ETL 长语句会另开一个 socketTimeout=600000 的连接池，与页面查询分开")),

            new DbType("ORACLE", "Oracle", "Oracle", 1521,
                    "oracle.jdbc.OracleDriver", "jdbc:oracle:thin:",
                    "jdbc:oracle:thin:@//{host}:{port}/{db}",
                    "jdbc:oracle:thin:@//192.0.2.21:1521/ORCLPDB1",
                    "com.oracle.database.jdbc:ojdbc11",
                    List.of("service name 写法是 @//host:port/service；SID 写法是 @host:port:SID，两者不能混",
                            "表名与字段名默认大写，平台已统一用大写模式读取",
                            "字段类型 DATE 含时分秒，别按纯日期处理")),

            new DbType("SQLSERVER", "SQL Server", "Microsoft", 1433,
                    "com.microsoft.sqlserver.jdbc.SQLServerDriver", "jdbc:sqlserver:",
                    "jdbc:sqlserver://{host}:{port};databaseName={db};encrypt=false",
                    "jdbc:sqlserver://192.0.2.31:1433;databaseName=HIS;encrypt=false",
                    "com.microsoft.sqlserver:mssql-jdbc",
                    List.of("参数用分号分隔，不是 & 号；写成 URL 参数风格会连不上",
                            "命名实例要写成 host\\instanceName，反斜杠在配置里需转义",
                            "加密默认开启会让自签名证书的院内实例连不上，故示例带 encrypt=false")),

            new DbType("POSTGRESQL", "PostgreSQL", "PostgreSQL Global Development Group", 5432,
                    "org.postgresql.Driver", "jdbc:postgresql:",
                    "jdbc:postgresql://{host}:{port}/{db}?currentSchema={schema}",
                    "jdbc:postgresql://192.0.2.41:5432/emr?currentSchema=public",
                    "org.postgresql:postgresql",
                    List.of("模式（schema）不是库：一个库里可以有多套同名表，务必写 currentSchema",
                            "大小写敏感，未加引号的标识符会被转成小写")),

            new DbType("DM8", "达梦 DM8", "武汉达梦", 5236,
                    "dm.jdbc.driver.DmDriver", "jdbc:dm:",
                    "jdbc:dm://{host}:{port}?schema={schema}",
                    "jdbc:dm://192.0.2.51:5236?schema=ZING_CCR_DB_PROD",
                    "com.dameng:DmJdbcDriver18",
                    List.of("连接串里是 schema 而不是 database，库名在实例内固定",
                            "大小写敏感默认开启，表名要按建表时的大写写法引用",
                            "jar 已内置；DmJdbcDriver18 对应 JDK 8+，不要用 DmJdbcDriver16")),

            new DbType("KINGBASE", "人大金仓 KingbaseES", "北京人大金仓", 54321,
                    "com.kingbase8.Driver", "jdbc:kingbase8:",
                    "jdbc:kingbase8://{host}:{port}/{db}?currentSchema={schema}",
                    "jdbc:kingbase8://192.0.2.61:54321/his?currentSchema=public",
                    "cn.com.kingbase:kingbase8",
                    List.of("默认端口 54321，与 PostgreSQL 的 5432 不同，别填错",
                            "驱动 jar 不在中央仓库，需向厂商或院方要，放部署目录 lib/ 下",
                            "V8 与 V7 的驱动类名不同，配置前先确认版本")),

            new DbType("GBASE8A", "南大通用 GBase 8a", "天津南大通用", 5258,
                    "com.gbase.jdbc.Driver", "jdbc:gbase:",
                    "jdbc:gbase://{host}:{port}/{db}?useUnicode=true&characterEncoding=utf8",
                    "jdbc:gbase://192.0.2.71:5258/his?useUnicode=true&characterEncoding=utf8",
                    "（厂商提供，中央仓库无）",
                    List.of("默认端口 5258，集群版前面通常还有一层调度节点",
                            "驱动需向厂商获取，版本要与集群版本对应",
                            "部分函数（窗口函数、CTE）支持不完整，抽取 SQL 需按方言改写")),

            new DbType("GAUSSDB", "华为 GaussDB / openGauss", "华为", 8000,
                    "org.opengauss.Driver", "jdbc:opengauss:",
                    "jdbc:opengauss://{host}:{port}/{db}?currentSchema={schema}",
                    "jdbc:opengauss://192.0.2.81:8000/his?currentSchema=public",
                    "org.opengauss:opengauss-jdbc",
                    List.of("GaussDB(DWS) 默认端口 8000，openGauss 单机常为 5432，按现场实际填",
                            "DWS 也可以用 PostgreSQL 驱动（协议兼容），但 openGauss 建议用官方驱动",
                            "需在 pg_hba.conf 放通来源 IP，否则报「no pg_hba.conf entry」")),

            new DbType("OCEANBASE", "OceanBase", "蚂蚁集团", 2881,
                    "com.oceanbase.jdbc.Driver", "jdbc:oceanbase:",
                    "jdbc:oceanbase://{host}:{port}/{db}?useUnicode=true&characterEncoding=utf8",
                    "jdbc:oceanbase://192.0.2.91:2881/his?useUnicode=true&characterEncoding=utf8",
                    "com.oceanbase:oceanbase-client",
                    List.of("MySQL 模式端口 2881，Oracle 模式端口 2883，按租户模式选择",
                            "用户名要带租户后缀，如 app@tenant1#cluster",
                            "分页与自增行为随模式不同，抽取 SQL 需实测")),

            new DbType("SQLITE", "SQLite", "SQLite Consortium", 0,
                    "org.sqlite.JDBC", "jdbc:sqlite:",
                    "jdbc:sqlite:{db}",
                    "jdbc:sqlite:/data/ccr/source.db",
                    "org.xerial:sqlite-jdbc",
                    List.of("单文件库，db 处填文件绝对路径，没有主机与端口",
                            "只适合做离线包与演示，不能作为院内生产源库",
                            "并发写入会锁库，抽取期间不要让其他进程写同一文件"))
    );

    /** 按类型码取；未知返回 null（保存时据此报「不支持的数据库类型」） */
    public static DbType byType(String type) {
        if (type == null) {
            return null;
        }
        String t = type.trim().toUpperCase(Locale.ROOT);
        for (DbType d : ALL) {
            if (d.type().equals(t)) {
                return d;
            }
        }
        return null;
    }

    /** 前端下拉用的精简列表 */
    public static List<Map<String, Object>> asOptions() {
        return ALL.stream().map(d -> {
            Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
            m.put("type", d.type());
            m.put("label", d.label());
            m.put("vendor", d.vendor());
            m.put("defaultPort", d.defaultPort());
            return m;
        }).toList();
    }
}
