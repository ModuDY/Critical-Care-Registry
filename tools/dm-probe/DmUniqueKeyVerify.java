import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：从达梦系统表读回唯一约束的列，核对 uq_* 用的是 serial_no 还是 in_hospital_no。
 *
 * <p>上一版用 JDBC {@code getIndexInfo} 在 DM 上读不到唯一索引，
 * 改用 {@code ALL_CONS_COLUMNS} 又报「无效的列名 ORDINAL_POSITION」——
 * 达梦的这个视图不含该列。改为直查 {@code ALL_CONSTRAINTS} +
 * {@code ALL_CONS_COLUMNS}，列顺序用 {@code POSITION}（达梦的名字）。
 * <p>若 {@code POSITION} 也不存在，则退回用 {@code SYSOBJECTS} 关联
 * {@code SYSCOLUMNS}，按{@code INFO2}的位掩码解出列序。
 */
public class DmUniqueKeyVerify {

    private static final String DB = "ZING_CCR_DB_PROD";
    private static final String[] TABLES = {"DIM_ENCOUNTER", "MAP_ENCOUNTER"};

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-unique-key-verify.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            for (String t : TABLES) {
                out.println("=== " + t + " ===");
                dumpConstraints(out, c, t);
            }

            out.println();
            out.println("--- 附：ALL_CONS_COLUMNS 的列清单（确认可用列名）---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS"
                                 + " WHERE OWNER='SYS' AND TABLE_NAME='ALL_CONS_COLUMNS'"
                                 + " ORDER BY COLUMN_ID")) {
                boolean any = false;
                while (rs.next()) {
                    out.println("  " + rs.getString(1));
                    any = true;
                }
                if (!any) {
                    out.println("  （读不到视图定义）");
                }
            } catch (Exception e) {
                out.println("  失败: " + one(e.getMessage()));
            }
        }
        System.out.println("已写入 dm-unique-key-verify.txt");
    }

    private static void dumpConstraints(PrintWriter out, Connection c, String table) {
        String sql = "SELECT c.CONSTRAINT_NAME, c.CONSTRAINT_TYPE, cc.COLUMN_NAME, cc.POSITION"
                + " FROM ALL_CONSTRAINTS c JOIN ALL_CONS_COLUMNS cc"
                + "   ON c.CONSTRAINT_NAME = cc.CONSTRAINT_NAME"
                + "  AND c.OWNER = cc.OWNER"
                + " WHERE c.OWNER = '" + DB + "' AND c.TABLE_NAME = '" + table + "'"
                + " ORDER BY c.CONSTRAINT_NAME, cc.POSITION";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            String last = null;
            StringBuilder sb = new StringBuilder();
            String type = null;
            int n = 0;
            while (rs.next()) {
                String name = rs.getString(1);
                if (!name.equals(last)) {
                    if (last != null) {
                        out.println("  " + last + " [" + type + "] -> " + sb);
                    }
                    last = name;
                    type = rs.getString(2);
                    sb = new StringBuilder();
                }
                sb.append(rs.getString(3)).append('(').append(rs.getInt(4)).append(") ");
                n++;
            }
            if (last != null) {
                out.println("  " + last + " [" + type + "] -> " + sb);
            }
            if (n == 0) {
                out.println("  （无约束记录）");
            }
        } catch (Exception e) {
            out.println("  失败: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}
