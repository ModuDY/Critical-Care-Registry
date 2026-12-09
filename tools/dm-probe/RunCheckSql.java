import java.sql.*;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;

/**
 * 验证 050_stranded_check.sql 能真正在达梦上跑通。只读。
 *
 * 【为什么必须做这一步】
 * 交付一份"看起来对"的 SQL 是最容易犯的错 —— 列名写错、方言不兼容、
 * 聚合函数用法不对，都只会在运维执行时才暴露。而这个脚本的用途是
 * 验收与日常监控，它自己坏了就等于没有验收。
 *
 * 做法：逐条按分号切分、跳过注释、逐条执行，打印结果或错误。
 */
public class RunCheckSql {
    static String url, user, pwd;
    static Connection c;

    public static void main(String[] a) throws Exception {
        url = System.getenv("DM_URL"); user = System.getenv("DM_USER"); pwd = System.getenv("DM_PWD");
        if (url == null) {
            Properties p = new Properties();
            try (java.io.FileInputStream in = new java.io.FileInputStream(
                    "tools/dm-probe/dm-probe.local.properties")) {
                p.load(in);
            }
            url = p.getProperty("dm.url"); user = p.getProperty("dm.user"); pwd = p.getProperty("dm.pwd");
        }
        Class.forName("dm.jdbc.driver.DmDriver");
        c = DriverManager.getConnection(url, user, pwd);
        System.out.println("连接成功（只读验证）\n");

        String sqlFile = a.length > 0 ? a[0] : "deploy/sql/dm/050_stranded_check.sql";
        String raw = new String(Files.readAllBytes(Paths.get(sqlFile)), StandardCharsets.UTF_8);

        // 剥掉 -- 行注释，再按分号切
        StringBuilder clean = new StringBuilder();
        for (String line : raw.split("\n")) {
            int idx = line.indexOf("--");
            clean.append(idx >= 0 ? line.substring(0, idx) : line).append('\n');
        }
        String[] stmts = clean.toString().split(";");

        int ok = 0, failed = 0, n = 0;
        for (String s : stmts) {
            String sql = s.trim();
            if (sql.isEmpty()) continue;
            // 只执行 SELECT（本脚本应当全是 SELECT）
            if (!sql.toLowerCase(Locale.ROOT).startsWith("select")) {
                System.out.println("[跳过非 SELECT] " + sql.substring(0, Math.min(60, sql.length())));
                continue;
            }
            n++;
            System.out.println("--------- 语句 " + n + " ---------");
            System.out.println(sql.substring(0, Math.min(120, sql.length())).replaceAll("\\s+", " ") + " ...");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);
                try (ResultSet rs = st.executeQuery(sql)) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cols = md.getColumnCount();
                    StringBuilder head = new StringBuilder();
                    for (int i = 1; i <= cols; i++) head.append(String.format("%-26s", md.getColumnLabel(i)));
                    System.out.println("  " + head);
                    int rows = 0;
                    while (rs.next()) {
                        StringBuilder line = new StringBuilder();
                        for (int i = 1; i <= cols; i++) {
                            String v = rs.getString(i);
                            line.append(String.format("%-26s", v == null ? "(null)"
                                    : (v.length() > 24 ? v.substring(0, 24) : v)));
                        }
                        System.out.println("  " + line);
                        rows++;
                        if (rows >= 12) { System.out.println("  ...(截断)"); break; }
                    }
                    if (rows == 0) System.out.println("  (0 行)");
                    else System.out.println("  共 " + rows + " 行");
                }
                ok++;
                System.out.println("  >>> 执行成功\n");
            } catch (SQLException e) {
                failed++;
                System.out.println("  >>> 执行失败: " + e.getMessage() + "\n");
            }
        }
        System.out.println("========== 汇总：成功 " + ok + " 条，失败 " + failed + " 条 ==========");
        c.close();
        if (failed > 0) System.exit(1);
    }
}
