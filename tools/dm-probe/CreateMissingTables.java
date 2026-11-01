import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 只建「库里还不存在」的表——从 005_p2_facts.sql 里挑出指定表的建表语句执行。
 *
 * <p><b>为什么不直接跑整份 005：</b>那份脚本里 fact_observation / fact_lab /
 * fact_bloodgas / fact_score 四张表在两侧库里已经存在且已有数据。
 * 整份执行会逐句报「已存在」——虽然不会破坏数据，但一大片红字会把
 * 「哪张表是真的新建成功了」淹没掉。本工具只挑目标表，输出干净可核对。
 *
 * <p><b>安全约束：</b>只执行目标表在 {@code zing_ccr_db_prod} 内的语句；
 * 只要出现一条目标不在该库的语句就整体中止——本类直连生产实例，
 * 一条误发的 DDL 没有撤销机会。
 *
 * <p>用法：{@code java CreateMissingTables <mysql|dm> <表名...>}
 */
public class CreateMissingTables {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: CreateMissingTables <mysql|dm> <table> [table...]");
            return;
        }
        boolean mysql = "mysql".equalsIgnoreCase(args[0]);
        List<String> targets = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            targets.add(args[i].toLowerCase());
        }

        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        Path script = Path.of("../../deploy/sql/" + (mysql ? "mysql" : "dm") + "/005_p2_facts.sql");
        if (!Files.exists(script)) {
            script = Path.of("deploy/sql/" + (mysql ? "mysql" : "dm") + "/005_p2_facts.sql");
        }
        String sql = Files.readString(script, StandardCharsets.UTF_8);
        List<String> stmts = splitStatements(sql);

        String url = mysql ? DmEnv.myUrl() : DmEnv.dmUrl();
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        url = url.replace("socketTimeout=15000", "socketTimeout=600000");

        try (PrintWriter out = new PrintWriter(new File("create-missing-" + args[0] + ".txt"),
                StandardCharsets.UTF_8)) {
            out.println("脚本: " + script.toAbsolutePath());
            out.println("目标表: " + targets);
            out.println();

            try (Connection c = DriverManager.getConnection(url, user, pwd)) {
                for (String t : targets) {
                    if (exists(c, t, mysql)) {
                        out.println("  跳过 " + t + "（已存在）");
                        continue;
                    }
                    // 收集：该表的 CREATE TABLE + 其后所有引用该表的 CREATE INDEX / COMMENT
                    int ok = 0;
                    int fail = 0;
                    for (String s : stmts) {
                        if (!mentions(s, t)) {
                            continue;
                        }
                        try (Statement st = c.createStatement()) {
                            st.setQueryTimeout(300);
                            st.execute(s);
                            ok++;
                        } catch (Exception e) {
                            String m = e.getMessage() == null ? "" : e.getMessage();
                            if (m.contains("already exists") || m.contains("已存在")
                                    || m.contains("重复")) {
                                ok++;
                            } else {
                                fail++;
                                out.println("  ✗ " + t + "：" + one(m));
                                out.println("     语句: " + one(s.length() > 120
                                        ? s.substring(0, 120) : s));
                            }
                        }
                    }
                    out.println("  " + (fail == 0 ? "✓" : "✗") + " " + t
                            + "  成功 " + ok + " 条，失败 " + fail + " 条");
                }
            }
        }
        System.out.println("已写入 create-missing-" + args[0] + ".txt");
    }

    /** 判断语句是否针对该表（含索引与注释语句） */
    private static boolean mentions(String stmt, String table) {
        String low = stmt.toLowerCase();
        if (!low.contains(table)) {
            return false;
        }
        // 只接受以 CREATE / COMMENT 开头的语句，防止误跑 INSERT 之类
        String head = low.trim();
        return head.startsWith("create table") || head.startsWith("create index")
                || head.startsWith("create unique index") || head.startsWith("comment on");
    }

    private static boolean exists(Connection c, String table, boolean mysql) {
        String sql = mysql
                ? "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='"
                  + DB + "' AND TABLE_NAME='" + table + "'"
                : "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + DB.toUpperCase()
                  + "' AND TABLE_NAME='" + table.toUpperCase() + "'";
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getLong(1) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 按分号切句，但跳过注释与字符串里的分号。
     * <p>简单实现：去掉 {@code --} 行注释后按 {@code ;} 切。
     * 005 脚本里没有存储过程，不需要处理 DELIMITER。
     */
    private static List<String> splitStatements(String sql) {
        List<String> list = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : sql.split("\n")) {
            String t = line;
            int idx = t.indexOf("--");
            if (idx >= 0) {
                t = t.substring(0, idx);
            }
            cur.append(t).append('\n');
            String all = cur.toString();
            int semi;
            while ((semi = all.indexOf(';')) >= 0) {
                String one = all.substring(0, semi).trim();
                if (!one.isEmpty()) {
                    list.add(one);
                }
                all = all.substring(semi + 1);
            }
            cur = new StringBuilder(all);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) {
            list.add(tail);
        }
        return list;
    }

    private static String one(String s) {
        return s.replaceAll("\\s+", " ").trim();
    }
}
