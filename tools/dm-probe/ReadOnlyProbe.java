import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 实测：{@code Connection.setReadOnly(true)} 在两个驱动上到底能不能拒绝写入。
 *
 * <p><b>为什么必须测：</b>项目要求「源库（ICU / 医生库）绝不可写」，
 * 而部署决定用超级账号（DM 的 SYSDBA、MySQL 的 root）。超级账号在数据库层面
 * 不受任何限制，唯一的保护就是 HikariCP 的 {@code setReadOnly(true)}。
 * 如果驱动只是把这个标志当作元数据、不真正拦截，那「只读」就是假的——
 * 一次误发的 UPDATE 就能改生产数据。
 *
 * <p><b>零数据变更保证：</b>所有写测试语句都带 {@code WHERE 1=0}，
 * 即便真的执行了也不会修改任何行；且全程 {@code autoCommit=false} 并显式 ROLLBACK。
 * 不执行任何 DDL。
 */
public class ReadOnlyProbe {

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(
                new File("readonly-probe.txt"), StandardCharsets.UTF_8)) {

            testDm(out);
            out.println();
            testMysql(out);
        }
        System.out.println("已写入 readonly-probe.txt");
    }

    private static void testDm(PrintWriter out) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        out.println("=== DM（只读连接 setReadOnly(true)）===");
        try (Connection c = DriverManager.getConnection(
                DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
            c.setReadOnly(true);
            out.println("  isReadOnly() = " + c.isReadOnly());

            // 对照：SELECT 必须可用
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_icu_db_prod.patient_info")) {
                rs.next();
                out.println("  SELECT zing_icu_db_prod.patient_info -> " + rs.getInt(1) + " 行（只读连接应允许）");
            } catch (SQLException e) {
                out.println("  SELECT 失败 -> " + e.getErrorCode() + " " + one(e.getMessage()));
            }

            // UPDATE ... WHERE 1=0：即使执行也不改任何行
            out.println("  尝试 UPDATE ... WHERE 1=0（零行变更）");
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate(
                        "UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("    -> 执行成功，影响 " + n + " 行  << 只读未生效，写语句可发往源库");
            } catch (SQLException e) {
                out.println("    -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage())
                        + "  << 只读生效");
            } finally {
                try {
                    c.rollback();
                } catch (SQLException ignore) {
                    // 回滚失败不影响结论
                }
                c.setAutoCommit(true);
            }

            // 事务级只读是否更可靠
            out.println("  尝试 SET TRANSACTION READ ONLY 后再写");
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET TRANSACTION READ ONLY");
                st.executeUpdate("UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("    -> 执行成功  << 事务级只读也未拦截");
            } catch (SQLException e) {
                out.println("    -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage()));
            } finally {
                try {
                    c.rollback();
                } catch (SQLException ignore) {
                    // 无实际操作
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            out.println("  连接失败 -> " + one(e.getMessage()));
        }
    }

    private static void testMysql(PrintWriter out) throws Exception {
        out.println("=== MariaDB（只读连接 setReadOnly(true)）===");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
            c.setReadOnly(true);
            out.println("  isReadOnly() = " + c.isReadOnly());

            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_icu_db_prod.patient_info")) {
                rs.next();
                out.println("  SELECT zing_icu_db_prod.patient_info -> " + rs.getInt(1) + " 行");
            } catch (SQLException e) {
                out.println("  SELECT 失败 -> " + e.getErrorCode() + " " + one(e.getMessage()));
            }

            out.println("  尝试 UPDATE ... WHERE 1=0（零行变更）");
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate(
                        "UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("    -> 执行成功，影响 " + n + " 行  << 只读未生效");
            } catch (SQLException e) {
                out.println("    -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage())
                        + "  << 只读生效");
            } finally {
                try {
                    c.rollback();
                } catch (SQLException ignore) {
                    // 无实际操作
                }
                c.setAutoCommit(true);
            }

            // 会话级只读（MySQL 5.6+/MariaDB 支持）
            out.println("  尝试 SET SESSION TRANSACTION READ ONLY 后再写");
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET SESSION TRANSACTION READ ONLY");
                st.executeUpdate("UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("    -> 执行成功  << 会话级只读也未拦截");
            } catch (SQLException e) {
                out.println("    -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage()));
            } finally {
                try {
                    c.rollback();
                } catch (SQLException ignore) {
                    // 无实际操作
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            out.println("  连接失败 -> " + one(e.getMessage()));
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
