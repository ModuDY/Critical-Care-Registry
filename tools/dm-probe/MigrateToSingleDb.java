import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * 四库 → 单库的实例迁移：删掉 4 个空的旧 schema，建 1 个新库。
 *
 * <p><b>安全性设计（本类最重要的一点）：</b>DROP 不可逆，所以删之前必须逐库证明它是空的。
 * 只要有任何一个旧 schema 里存在对象，立即中止，一条 DROP 都不执行。
 * 这不是过度谨慎——本次迁移的前提就是「旧库都还没落数据」，
 * 若前提不成立，说明有别的流程往里面写过东西，必须人工确认后才能继续。
 *
 * <p>默认 DRY-RUN，加 {@code --execute} 才真正执行。
 *
 * <p>用法（在 tools/dm-probe 下）：
 * <pre>
 *   java -cp ".cls;dm.jar;mariadb.jar" MigrateToSingleDb
 *   java -cp ".cls;dm.jar;mariadb.jar" MigrateToSingleDb --execute
 * </pre>
 */
public class MigrateToSingleDb {

    private static final String[] OLD = {"icu_stg", "icu_core", "icu_derived", "icu_research"};
    private static final String NEW = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        boolean execute = false;
        for (String a : args) {
            if ("--execute".equals(a)) {
                execute = true;
            }
        }
        Class.forName("dm.jdbc.driver.DmDriver");
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("migrate-single-db.txt"), StandardCharsets.UTF_8)) {
            out.println("mode = " + (execute ? "EXECUTE" : "DRY-RUN（只打印，不执行）"));
            out.println("old  = " + String.join(", ", OLD));
            out.println("new  = " + NEW);
            out.println();

            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                out.println("  product = " + c.getMetaData().getDatabaseProductName()
                        + " " + c.getMetaData().getDatabaseProductVersion());

                // 先证明旧 schema 为空
                boolean allEmpty = true;
                for (String s : OLD) {
                    int tables = countDm(c, s);
                    if (tables < 0) {
                        out.println("  " + s + " -> 不存在，跳过");
                        continue;
                    }
                    out.println("  " + s + " -> " + tables + " 张表");
                    if (tables > 0) {
                        allEmpty = false;
                    }
                }
                if (!allEmpty) {
                    out.println("  【中止】存在非空的旧 schema，不做任何 DROP。请先人工确认其中数据的来源。");
                } else if (!execute) {
                    for (String s : OLD) {
                        out.println("  DDL  DROP SCHEMA " + s + " RESTRICT");
                    }
                    out.println("  DDL  CREATE SCHEMA " + NEW + " AUTHORIZATION " + DmEnv.dmUser());
                } else {
                    for (String s : OLD) {
                        if (countDm(c, s) < 0) {
                            continue;
                        }
                        try (Statement st = c.createStatement()) {
                            st.execute("DROP SCHEMA " + s + " RESTRICT");
                            out.println("  DROPPED " + s);
                        } catch (SQLException e) {
                            out.println("  DROP " + s + " 失败 -> " + e.getErrorCode() + " "
                                    + one(e.getMessage()));
                        }
                    }
                    if (countDm(c, NEW) < 0) {
                        try (Statement st = c.createStatement()) {
                            st.execute("CREATE SCHEMA " + NEW + " AUTHORIZATION " + DmEnv.dmUser());
                            out.println("  CREATED " + NEW);
                        } catch (SQLException e) {
                            out.println("  CREATE " + NEW + " 失败 -> " + e.getErrorCode() + " "
                                    + one(e.getMessage()));
                        }
                    } else {
                        out.println("  " + NEW + " 已存在，跳过");
                    }
                }

                out.println("  --- 结果 ---");
                for (String s : OLD) {
                    out.println("  " + String.format("%-16s", s) + (countDm(c, s) >= 0 ? "仍存在" : "已删除"));
                }
                out.println("  " + String.format("%-16s", NEW) + (countDm(c, NEW) >= 0 ? "存在" : "缺失"));
            }
            out.println();

            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                out.println("  product = " + c.getMetaData().getDatabaseProductName()
                        + " " + c.getMetaData().getDatabaseProductVersion());

                boolean allEmpty = true;
                for (String s : OLD) {
                    int tables = countMy(c, s);
                    if (tables < 0) {
                        out.println("  " + s + " -> 不存在，跳过");
                        continue;
                    }
                    out.println("  " + s + " -> " + tables + " 张表");
                    if (tables > 0) {
                        allEmpty = false;
                    }
                }
                if (!allEmpty) {
                    out.println("  【中止】存在非空的旧库，不做任何 DROP。请先人工确认其中数据的来源。");
                } else if (!execute) {
                    for (String s : OLD) {
                        out.println("  DDL  DROP DATABASE " + s);
                    }
                    out.println("  DDL  CREATE DATABASE " + NEW + " CHARACTER SET utf8mb4");
                } else {
                    for (String s : OLD) {
                        if (countMy(c, s) < 0) {
                            continue;
                        }
                        try (Statement st = c.createStatement()) {
                            st.execute("DROP DATABASE `" + s + "`");
                            out.println("  DROPPED " + s);
                        } catch (SQLException e) {
                            out.println("  DROP " + s + " 失败 -> " + e.getErrorCode() + " "
                                    + one(e.getMessage()));
                        }
                    }
                    if (countMy(c, NEW) < 0) {
                        try (Statement st = c.createStatement()) {
                            st.execute("CREATE DATABASE `" + NEW + "` CHARACTER SET utf8mb4");
                            out.println("  CREATED " + NEW);
                        } catch (SQLException e) {
                            out.println("  CREATE " + NEW + " 失败 -> " + e.getErrorCode() + " "
                                    + one(e.getMessage()));
                        }
                    } else {
                        out.println("  " + NEW + " 已存在，跳过");
                    }
                }

                out.println("  --- 结果 ---");
                for (String s : OLD) {
                    out.println("  " + String.format("%-16s", s) + (countMy(c, s) >= 0 ? "仍存在" : "已删除"));
                }
                // 复核字符集
                if (countMy(c, NEW) >= 0) {
                    try (Statement st = c.createStatement();
                         ResultSet rs = st.executeQuery(
                                 "SELECT DEFAULT_CHARACTER_SET_NAME FROM information_schema.SCHEMATA "
                               + "WHERE SCHEMA_NAME='" + NEW + "'")) {
                        if (rs.next()) {
                            out.println("  " + String.format("%-16s", NEW) + "存在，字符集="
                                    + rs.getString(1));
                        }
                    }
                } else {
                    out.println("  " + String.format("%-16s", NEW) + "缺失");
                }
            }
        }
        System.out.println("已写入 migrate-single-db.txt");
    }

    private static int countDm(Connection c, String schema) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM SYS.SYSOBJECTS WHERE TYPE$='SCH' AND NAME='" + schema + "'")) {
            if (!rs.next() || rs.getInt(1) == 0) {
                return -1;
            }
        }
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + schema + "'")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private static int countMy(Connection c, String schema) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.SCHEMATA "
                   + "WHERE SCHEMA_NAME='" + schema + "'")) {
            if (!rs.next() || rs.getInt(1) == 0) {
                return -1;
            }
        }
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + schema + "'")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}
