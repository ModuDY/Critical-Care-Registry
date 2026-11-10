package com.ccr.web.settings;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多数据库连接配置：登记、校验、增删改。
 *
 * <p><b>本类的边界</b>：它<b>不建立任何数据库连接</b>。这是刻意的，不是未完成。
 * 平台当前的运行连接由 {@code config/application.yml} 经 {@link DataSourceRegistry}
 * 提供，改这张表不会改变运行中的连接 —— 页面备注里也写明了这一点。
 * 之所以还要做「保存 + 校验」，是因为现场最贵的一步不是「点一下连通」，
 * 而是<b>把 DBA 给的十几种连接信息一次填对并留档</b>：Oracle 的 SID 与
 * service name、SQL Server 的分号参数、达梦的 schema 而非 database，
 * 这些一旦填错，等到接入那天要重新问一遍，而那时往往联系不上原 DBA。
 *
 * <p><b>「检测」按钮实际做什么</b>：做连接串的结构校验（前缀与所选类型是否
 * 匹配、端口范围、是否把口令写进了 URL、驱动类是否与类型一致），
 * 结论明确写「未建立网络连接」。把它做成「假装连通」是最坏的选择：
 * 现场会据此认为已经接上了，从而跳过真正的联调。
 */
@Service
public class DataSourceConfigService {

    private static final Logger log = LoggerFactory.getLogger(DataSourceConfigService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 用途角色：决定这条配置将来怎么被使用，也决定「默认」的唯一性范围 */
    private static final Map<String, String> ROLES = new LinkedHashMap<>();

    static {
        ROLES.put("SOURCE", "源库（只读取数）");
        ROLES.put("STAGING", "落地层（stg_ 前缀）");
        ROLES.put("RESEARCH", "科研库（唯一可写入）");
        ROLES.put("ETL", "ETL 抽取专用连接");
    }

    private final DataSourceRegistry registry;
    private final String db;

    public DataSourceConfigService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 查询
    // ================================================================

    public Map<String, Object> list() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc().queryForList(
                    "SELECT ds_code, ds_name, db_type, db_role, host, port, db_name, schema_name,"
                            + " username, password_mask, driver_class, jdbc_url, extra_params,"
                            + " conn_timeout_ms, pool_max, pool_min, enabled, is_default,"
                            + " last_check_time, last_check_result, remark, create_time"
                            + " FROM " + db + ".job_datasource WHERE del_flag = '0'"
                            + " ORDER BY sort_no, ds_code")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("dsCode", r.get("ds_code"));
                m.put("dsName", r.get("ds_name"));
                m.put("dbType", r.get("db_type"));
                m.put("dbLabel", labelOf(str(r.get("db_type"))));
                m.put("dbRole", r.get("db_role"));
                m.put("roleLabel", ROLES.getOrDefault(str(r.get("db_role")), str(r.get("db_role"))));
                m.put("host", r.get("host"));
                m.put("port", r.get("port"));
                m.put("dbName", r.get("db_name"));
                m.put("schemaName", r.get("schema_name"));
                m.put("username", r.get("username"));
                m.put("passwordMask", r.get("password_mask"));
                m.put("driverClass", r.get("driver_class"));
                m.put("jdbcUrl", r.get("jdbc_url"));
                m.put("extraParams", r.get("extra_params"));
                m.put("connTimeoutMs", r.get("conn_timeout_ms"));
                m.put("poolMax", r.get("pool_max"));
                m.put("poolMin", r.get("pool_min"));
                m.put("enabled", r.get("enabled"));
                m.put("isDefault", r.get("is_default"));
                m.put("lastCheckTime", ts(r.get("last_check_time")));
                m.put("lastCheckResult", r.get("last_check_result"));
                m.put("remark", r.get("remark"));
                m.put("createTime", ts(r.get("create_time")));
                rows.add(m);
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("数据源配置读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", "数据源配置表不可读：" + e.getMessage() + "（请确认 030_datasource.sql 已执行）");
        }
        out.put("rows", rows);
        out.put("roles", ROLES);
        out.put("types", DatabaseCatalog.asOptions());
        // 完整目录（含驱动类、URL 示例、依赖、注意事项），供右侧示例面板使用
        out.put("catalog", DatabaseCatalog.ALL);
        return out;
    }

    // ================================================================
    // 保存
    // ================================================================

    public Map<String, Object> save(Map<String, Object> body, String actor) {
        String dsName = trim(str(body, "dsName"));
        String type = trim(str(body, "dbType"));
        String url = trim(str(body, "jdbcUrl"));

        Map<String, Object> check = validate(body);
        if ("FAIL".equals(check.get("level"))) {
            Map<String, Object> r = fail("保存失败：" + check.get("summary"));
            r.put("checks", check.get("checks"));
            return r;
        }

        DatabaseCatalog.DbType d = DatabaseCatalog.byType(type);
        String code = trim(str(body, "dsCode"));
        String role = coalesce(trim(str(body, "dbRole")), "SOURCE");
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        JdbcTemplate j = jdbc();
        boolean isDefault = bool(body.get("isDefault"), false);
        if (isDefault) {
            // 同一用途下的「默认」只能有一条：两条默认会让「取默认源库」变成
            // 一个取决于查询顺序的随机结果
            j.update("UPDATE " + db + ".job_datasource SET is_default = '0' WHERE db_role = ?"
                    + " AND del_flag = '0'", role);
        }

        Object portObj = body.get("port");
        Integer port = (portObj == null || String.valueOf(portObj).isBlank())
                ? (d == null ? null : d.defaultPort()) : intOrNull(portObj);

        if (code == null || code.isEmpty()) {
            code = nextCode(j, type);
            j.update("INSERT INTO " + db + ".job_datasource"
                            + " (ds_code, ds_name, db_type, db_role, host, port, db_name, schema_name,"
                            + " username, password_mask, driver_class, jdbc_url, extra_params,"
                            + " conn_timeout_ms, pool_max, pool_min, enabled, is_default,"
                            + " last_check_time, last_check_result, remark, create_by, create_time, sort_no)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    code, dsName, type, role, trim(str(body, "host")), port,
                    trim(str(body, "dbName")), trim(str(body, "schemaName")),
                    trim(str(body, "username")), trim(str(body, "passwordMask")),
                    coalesce(trim(str(body, "driverClass")), d == null ? null : d.driverClass()),
                    url, trim(str(body, "extraParams")),
                    intOr(body.get("connTimeoutMs"), 10000), intOr(body.get("poolMax"), 8),
                    intOr(body.get("poolMin"), 1),
                    bool(body.get("enabled"), true) ? "1" : "0", isDefault ? "1" : "0",
                    now, String.valueOf(check.get("summary")),
                    trim(str(body, "remark")), actor, now, intOr(body.get("sortNo"), 100));
        } else {
            int n = j.update("UPDATE " + db + ".job_datasource SET ds_name = ?, db_type = ?,"
                            + " db_role = ?, host = ?, port = ?, db_name = ?, schema_name = ?,"
                            + " username = ?, password_mask = ?, driver_class = ?, jdbc_url = ?,"
                            + " extra_params = ?, conn_timeout_ms = ?, pool_max = ?, pool_min = ?,"
                            + " enabled = ?, is_default = ?, last_check_time = ?, last_check_result = ?,"
                            + " remark = ?, update_by = ?, update_time = ? WHERE ds_code = ? AND del_flag = '0'",
                    dsName, type, role, trim(str(body, "host")), port,
                    trim(str(body, "dbName")), trim(str(body, "schemaName")),
                    trim(str(body, "username")), trim(str(body, "passwordMask")),
                    coalesce(trim(str(body, "driverClass")), d == null ? null : d.driverClass()),
                    url, trim(str(body, "extraParams")),
                    intOr(body.get("connTimeoutMs"), 10000), intOr(body.get("poolMax"), 8),
                    intOr(body.get("poolMin"), 1),
                    bool(body.get("enabled"), true) ? "1" : "0", isDefault ? "1" : "0",
                    now, String.valueOf(check.get("summary")),
                    trim(str(body, "remark")), actor, now, code);
            if (n == 0) {
                return fail("配置不存在：" + code);
            }
        }
        Map<String, Object> r = ok("已保存：" + code + "（" + check.get("summary") + "）");
        r.put("dsCode", code);
        r.put("checks", check.get("checks"));
        return r;
    }

    public Map<String, Object> delete(String dsCode) {
        int n = jdbc().update("UPDATE " + db + ".job_datasource SET del_flag = '1', del_time = ?"
                + " WHERE ds_code = ?", Timestamp.valueOf(LocalDateTime.now()), dsCode);
        return n > 0 ? ok("已删除：" + dsCode) : fail("配置不存在：" + dsCode);
    }

    // ================================================================
    // 连接串结构校验
    // ================================================================

    /**
     * 结构校验（不建连）。
     *
     * <p>校验项的选择标准：只查<b>填错后一定会白跑一趟</b>的那些。
     * 例如「选了 Oracle 却贴了 MySQL 串」「端口写成 33606」「把口令写进 URL」——
     * 这三类在现场配置单里出现频率最高，且都要等到真正接入才暴露。
     * 至于「主机能不能 ping 通」不做：那需要建连，而本版不建连。
     */
    public Map<String, Object> validate(Map<String, Object> body) {
        List<Map<String, Object>> checks = new ArrayList<>();
        int failCount = 0;
        int warnCount = 0;

        String type = trim(str(body, "dbType"));
        String url = trim(str(body, "jdbcUrl"));
        String name = trim(str(body, "dsName"));
        String pwd = trim(str(body, "passwordMask"));
        String driver = trim(str(body, "driverClass"));

        // 1 名称
        if (name == null || name.isEmpty()) {
            checks.add(check("配置名称", "FAIL", "未填。名称会出现在下拉与导出单里，不能为空"));
            failCount++;
        } else {
            checks.add(check("配置名称", "PASS", name));
        }

        // 2 类型
        DatabaseCatalog.DbType d = DatabaseCatalog.byType(type);
        if (d == null) {
            checks.add(check("数据库类型", "FAIL", "未选择或不支持：" + type));
            failCount++;
        } else {
            checks.add(check("数据库类型", "PASS", d.label() + "（" + d.vendor() + "）"));
        }

        // 3 URL 前缀与类型是否匹配
        if (url == null || url.isEmpty()) {
            checks.add(check("连接串", "FAIL", "未填"));
            failCount++;
        } else if (d != null) {
            if (!url.toLowerCase().startsWith(d.urlPrefix())) {
                checks.add(check("连接串前缀", "FAIL",
                        "所选类型要求以 " + d.urlPrefix() + " 开头，当前是 " + head(url, 24)));
                failCount++;
            } else {
                checks.add(check("连接串前缀", "PASS", "与 " + d.label() + " 匹配"));
            }
            if (url.indexOf(' ') >= 0) {
                checks.add(check("连接串空格", "WARN", "连接串里含空格，多数驱动会直接报错"));
                warnCount++;
            }
            if (url.toLowerCase().contains("password=")) {
                checks.add(check("连接串口令", "FAIL",
                        "连接串里带了 password=，口令会随导出与备份外泄；口令请走外挂配置"));
                failCount++;
            }
        }

        // 4 端口
        Object portObj = body.get("port");
        if (portObj != null && !String.valueOf(portObj).isBlank()) {
            int port = intOr(portObj, -1);
            if (port < 1 || port > 65535) {
                checks.add(check("端口", "FAIL", "端口 " + port + " 超出 1–65535"));
                failCount++;
            } else if (d != null && d.defaultPort() != 0 && port != d.defaultPort()) {
                checks.add(check("端口", "WARN",
                        "与 " + d.label() + " 默认端口 " + d.defaultPort() + " 不同，确认不是笔误"));
                warnCount++;
            } else {
                checks.add(check("端口", "PASS", String.valueOf(port)));
            }
        } else if (d != null && d.defaultPort() != 0) {
            checks.add(check("端口", "WARN", "未填，将按默认端口 " + d.defaultPort() + " 处理"));
            warnCount++;
        } else {
            checks.add(check("端口", "PASS", "该类型无端口概念"));
        }

        // 5 驱动类
        if (d != null) {
            if (driver == null || driver.isEmpty()) {
                checks.add(check("驱动类", "PASS", "留空将自动使用 " + d.driverClass()));
            } else if (!driver.equals(d.driverClass())) {
                checks.add(check("驱动类", "WARN",
                        "与目录值不同（目录：" + d.driverClass() + "）。自定义驱动请确认 jar 已部署"));
                warnCount++;
            } else {
                checks.add(check("驱动类", "PASS", driver));
            }
        }

        // 6 口令只存掩码
        if (pwd != null && !pwd.isEmpty() && pwd.indexOf('*') < 0 && pwd.length() > 8) {
            checks.add(check("口令存储", "FAIL",
                    "口令看起来是明文（无掩码）。库里只存掩码，真实口令放部署目录 config/"));
            failCount++;
        } else if (pwd == null || pwd.isEmpty()) {
            checks.add(check("口令存储", "WARN", "未填掩码；不影响保存，但清单上看不出口令是否已申请"));
            warnCount++;
        } else {
            checks.add(check("口令存储", "PASS", "已按掩码记录：" + pwd));
        }

        String summary = failCount > 0
                ? failCount + " 项未通过"
                : (warnCount > 0 ? "结构校验通过（" + warnCount + " 项提示）；未建立网络连接"
                                 : "结构校验通过；未建立网络连接");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("level", failCount > 0 ? "FAIL" : (warnCount > 0 ? "WARN" : "PASS"));
        out.put("summary", summary);
        out.put("checks", checks);
        out.put("connected", false);
        out.put("note", "本版不建立网络连接，检测只校验连接串结构与类型一致性");
        return out;
    }

    /** 只校验不保存：页面上「检测」按钮用 */
    public Map<String, Object> checkDraft(Map<String, Object> body) {
        return validate(body);
    }

    // ================================================================
    // 工具
    // ================================================================

    private static Map<String, Object> check(String item, String status, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("item", item);
        m.put("status", status);
        m.put("detail", detail);
        return m;
    }

    private String nextCode(JdbcTemplate j, String type) {
        String prefix = "ds-" + (type == null ? "db" : type.toLowerCase()) + "-";
        Integer base = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_datasource"
                + " WHERE ds_code LIKE ?", Integer.class, prefix + "%");
        int seq = (base == null ? 0 : base) + 1;
        for (int i = 0; i < 50; i++) {
            String candidate = prefix + String.format("%02d", seq);
            Integer taken = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_datasource"
                    + " WHERE ds_code = ?", Integer.class, candidate);
            if (taken == null || taken == 0) {
                return candidate;
            }
            seq++;
        }
        return prefix + (System.currentTimeMillis() % 10000);
    }

    private static String labelOf(String type) {
        DatabaseCatalog.DbType d = DatabaseCatalog.byType(type);
        return d == null ? type : d.label();
    }

    private static String head(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static String str(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private static String coalesce(String a, String b) {
        return a == null || a.isEmpty() ? b : a;
    }

    private static boolean bool(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "on".equalsIgnoreCase(s);
    }

    private static int intOr(Object v, int def) {
        Integer i = intOrNull(v);
        return i == null ? def : i;
    }

    private static Integer intOrNull(Object v) {
        if (v == null || String.valueOf(v).isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String ts(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp t) {
            return t.toLocalDateTime().format(TS);
        }
        return String.valueOf(v);
    }

    private static Map<String, Object> ok(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("message", msg);
        return m;
    }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("message", msg);
        return m;
    }
}
