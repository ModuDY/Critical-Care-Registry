import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 只读：从真库元数据读回 dim_encounter / map_encounter 的唯一键列，
 * 确认脚本改动真的落到了实例上。
 *
 * <p><b>为什么不能只看脚本：</b>脚本改对不等于库里改对——
 * 这次是先建表再改的唯一键，若忘了重建，库里仍是旧结构，
 * 而「脚本正确、库错误」这种不一致只有在第一次 ETL 写入时才会暴露
 * （同一患者 12 次住院合并成 1 次，且不报错）。
 */
public class UniqueKeyVerify {

    private static final String DB = "zing_ccr_db_prod";
    private static final String[] TABLES = {"dim_encounter", "map_encounter"};

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("unique-key-verify.txt"), StandardCharsets.UTF_8)) {

            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                dump(out, c);
            }
            out.println();
            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                dump(out, c);
            }
        }
        System.out.println("已写入 unique-key-verify.txt");
    }

    private static void dump(PrintWriter out, Connection c) {
        for (String t : TABLES) {
            out.println("=== " + t + " ===");
            try {
                DatabaseMetaData md = c.getMetaData();
                // 先取索引清单，再逐索引取列（getIndexInfo 的列顺序由 ORDINAL_POSITION 保证）
                try (ResultSet rs = md.getIndexInfo(null, null, t, true, false)) {
                    List<String> names = new ArrayList<>();
                    while (rs.next()) {
                        String name = rs.getString("INDEX_NAME");
                        if (name != null && !names.contains(name)) {
                            names.add(name);
                        }
                    }
                    if (names.isEmpty()) {
                        out.println("  （未读到唯一索引，改查 ALL_CONSTRAINTS）");
                        fallback(out, c);
                        continue;
                    }
                    for (String n : names) {
                        List<String> cols = new ArrayList<>();
                        try (ResultSet r2 = md.getIndexInfo(null, null, t, true, false)) {
                            while (r2.next()) {
                                if (n.equals(r2.getString("INDEX_NAME"))) {
                                    String col = r2.getString("COLUMN_NAME");
                                    if (col != null) {
                                        cols.add(col);
                                    }
                                }
                            }
                        }
                        out.println("  唯一索引 " + n + " -> " + cols);
                    }
                }
            } catch (Exception e) {
                out.println("  失败: " + one(e.getMessage()));
            }
        }
    }

    private static void fallback(PrintWriter out, Connection c) {
        String sql = "SELECT CONSTRAINT_NAME, COLUMN_NAME, ORDINAL_POSITION"
                + " FROM ALL_CONS_COLUMNS WHERE OWNER='" + DB + "' AND TABLE_NAME IN"
                + " ('DIM_ENCOUNTER','MAP_ENCOUNTER') ORDER BY CONSTRAINT_NAME, ORDINAL_POSITION";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            String last = null;
            StringBuilder sb = new StringBuilder();
            while (rs.next()) {
                String name = rs.getString(1);
                if (!name.equals(last)) {
                    if (last != null) {
                        out.println("  " + last + " -> " + sb);
                    }
                    last = name;
                    sb = new StringBuilder();
                }
                sb.append(rs.getString(2)).append(' ');
            }
            if (last != null) {
                out.println("  " + last + " -> " + sb);
            }
        } catch (Exception e) {
            out.println("  fallback 失败: " + one(e.getMessage()));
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
