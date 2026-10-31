import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 单库迁移后的验证：新库可写、旧库已清、生产库未动。
 *
 * <p>与 DmVerifySchemas 同一思路，但针对单库方案：只验一个库，
 * 并额外确认四个旧 schema 确已消失（避免「建了新的、旧的还在」这种半成品状态）。
 *
 * <p>写操作仅限在 zing_ccr_db_prod 内建/删一张临时表；
 * 生产库 zing_icu_db_prod / zing_doctor_db_prod 只做 SELECT 计数。
 */
public class VerifySingleDb {

    private static final String NEW = "zing_ccr_db_prod";
    private static final String[] OLD = {"icu_stg", "icu_core", "icu_derived", "icu_research"};
    private static final String PROBE = "t_probe";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("verify-single-db.txt"), StandardCharsets.UTF_8)) {

            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                out.println("  ① 可写性（建表→写入→读回→删除）");
                try (Statement st = c.createStatement()) {
                    st.execute("CREATE TABLE " + NEW + "." + PROBE
                            + " (id INT, note VARCHAR(30))");
                    st.execute("INSERT INTO " + NEW + "." + PROBE
                            + " (id, note) VALUES (1, 'ok')");
                    String back;
                    try (ResultSet rs = st.executeQuery(
                            "SELECT note FROM " + NEW + "." + PROBE + " WHERE id=1")) {
                        back = rs.next() ? rs.getString(1) : "(无行)";
                    }
                    st.execute("DROP TABLE " + NEW + "." + PROBE);
                    out.println("    " + NEW + " 可写，读回=" + back);
                } catch (SQLException e) {
                    out.println("    失败 -> " + e.getErrorCode() + " " + one(e.getMessage()));
                }

                out.println("  ② 旧 schema 已清除");
                for (String s : OLD) {
                    out.println("    " + String.format("%-14s", s)
                            + (existsDm(c, s) ? "仍存在  << 需处理" : "已删除"));
                }

                out.println("  ③ 临时表已清理");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + NEW + "'")) {
                    rs.next();
                    out.println("    " + NEW + " 表数 = " + rs.getInt(1));
                }

                out.println("  ④ 生产库未受影响（仅 SELECT）");
                for (String owner : new String[]{"zing_icu_db_prod", "zing_doctor_db_prod"}) {
                    try (Statement st = c.createStatement();
                         ResultSet rs = st.executeQuery(
                                 "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + owner + "'")) {
                        rs.next();
                        out.println("    " + String.format("%-22s", owner) + "表数 = " + rs.getInt(1));
                    }
                }
            }
            out.println();

            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                out.println("  ① 可写性（建表→写入→读回→删除）");
                try (Statement st = c.createStatement()) {
                    st.execute("CREATE TABLE " + NEW + "." + PROBE
                            + " (id INT, note VARCHAR(30))");
                    st.execute("INSERT INTO " + NEW + "." + PROBE
                            + " (id, note) VALUES (1, 'ok')");
                    String back;
                    try (ResultSet rs = st.executeQuery(
                            "SELECT note FROM " + NEW + "." + PROBE + " WHERE id=1")) {
                        back = rs.next() ? rs.getString(1) : "(无行)";
                    }
                    st.execute("DROP TABLE " + NEW + "." + PROBE);
                    out.println("    " + NEW + " 可写，读回=" + back);
                } catch (SQLException e) {
                    out.println("    失败 -> " + e.getErrorCode() + " " + one(e.getMessage()));
                }

                out.println("  ② 旧库已清除");
                for (String s : OLD) {
                    out.println("    " + String.format("%-14s", s)
                            + (existsMy(c, s) ? "仍存在  << 需处理" : "已删除"));
                }

                out.println("  ③ 临时表已清理 + 字符集");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT COUNT(*) FROM information_schema.TABLES "
                           + "WHERE TABLE_SCHEMA='" + NEW + "'")) {
                    rs.next();
                    out.println("    " + NEW + " 表数 = " + rs.getInt(1));
                }
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT DEFAULT_CHARACTER_SET_NAME FROM information_schema.SCHEMATA "
                           + "WHERE SCHEMA_NAME='" + NEW + "'")) {
                    if (rs.next()) {
                        out.println("    字符集 = " + rs.getString(1));
                    }
                }

                out.println("  ④ 生产库未受影响（仅 SELECT）");
                for (String s : new String[]{"zing_icu_db_prod", "zing_doctor_db_prod"}) {
                    try (Statement st = c.createStatement();
                         ResultSet rs = st.executeQuery(
                                 "SELECT COUNT(*) FROM information_schema.TABLES "
                               + "WHERE TABLE_SCHEMA='" + s + "'")) {
                        rs.next();
                        out.println("    " + String.format("%-22s", s) + "表数 = " + rs.getInt(1));
                    }
                }
            }
        }
        System.out.println("已写入 verify-single-db.txt");
    }

    private static boolean existsDm(Connection c, String schema) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM SYS.SYSOBJECTS WHERE TYPE$='SCH' AND NAME='" + schema + "'")) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    private static boolean existsMy(Connection c, String schema) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.SCHEMATA "
                   + "WHERE SCHEMA_NAME='" + schema + "'")) {
            return rs.next() && rs.getInt(1) > 0;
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
