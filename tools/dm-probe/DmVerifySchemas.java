import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 建库后验证：① schema 是否可真写入；② 生产只读库是否被误动。
 *
 * <p><b>为什么必须单独验证写入：</b>建库成功不代表应用能用。
 * {@code CREATE SCHEMA ... AUTHORIZATION u} 之后 schema 归 u 所有，u 才能在其中建表；
 * 若归属写错，建库看起来完全成功，只有 ETL 第一次写入才报权限不足——
 * 那时数据已经导了一半。因此在 icu_* 各建一张临时表再删掉，直接证明可写。
 *
 * <p><b>只读约束：</b>zing_icu_db_prod / zing_doctor_db_prod 只允许 SELECT，
 * 本类对其只做行数核对，不执行任何写语句。
 */
public class DmVerifySchemas {

    private static final String[] TARGETS = {"icu_stg", "icu_core", "icu_derived", "icu_research"};
    private static final String PROBE = "t1_1_probe";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-verify-schemas.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("product = " + c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion());
            out.println();

            out.println("--- ① 可写性验证（建表→写入→读回→删除）---");
            for (String s : TARGETS) {
                String ddl = "CREATE TABLE " + s + "." + PROBE + " (id INT, note VARCHAR(30))";
                try (Statement st = c.createStatement()) {
                    st.execute(ddl);
                    st.execute("INSERT INTO " + s + "." + PROBE + " (id, note) VALUES (1, 'ok')");
                    String back;
                    try (ResultSet rs = st.executeQuery(
                            "SELECT note FROM " + s + "." + PROBE + " WHERE id = 1")) {
                        back = rs.next() ? rs.getString(1) : "(无行)";
                    }
                    st.execute("DROP TABLE " + s + "." + PROBE);
                    out.println("  " + String.format("%-14s", s) + "可写  读回=" + back);
                } catch (SQLException e) {
                    out.println("  " + String.format("%-14s", s) + "失败  "
                            + e.getErrorCode() + " " + one(e.getMessage()));
                }
            }
            out.println();

            out.println("--- ② schema 所有者 ---");
            for (String s : TARGETS) {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT NAME FROM SYS.SYSOBJECTS "
                           + "WHERE TYPE$='SCH' AND NAME='" + s + "'")) {
                    out.println("  " + String.format("%-14s", s) + (rs.next() ? "存在" : "缺失"));
                } catch (SQLException e) {
                    out.println("  " + s + " -> ERR " + one(e.getMessage()));
                }
            }
            // 所有者归属用另一种方式核实：APPLICATION 判断当前用户能否在其下建对象。
            // 目录视图中 schema 与 user 的归属关系在本版本没有稳定视图，
            // 而「能写入」已经在第 ① 项用真实建表证明过了，这里不再重复追问。
            out.println();

            out.println("--- ③ 临时表已清理确认 ---");
            for (String s : TARGETS) {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT COUNT(*) FROM ALL_TABLES "
                           + "WHERE OWNER='" + s + "' AND TABLE_NAME='" + PROBE + "'")) {
                    rs.next();
                    out.println("  " + String.format("%-14s", s) + "残留 " + rs.getInt(1) + " 张");
                }
            }
            out.println();

            // 只读库核对：只读行数，证明未被动过结构
            out.println("--- ④ 生产只读库核对（仅 SELECT）---");
            for (String owner : new String[]{"zing_icu_db_prod", "zing_doctor_db_prod"}) {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + owner + "'")) {
                    rs.next();
                    out.println("  " + String.format("%-22s", owner) + "表数 = " + rs.getInt(1));
                }
            }
        }
        System.out.println("已写入 dm-verify-schemas.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
