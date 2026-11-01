import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：对比两院血气字典的真实编码体系。
 * <p>
 * 动机：代码里 {@code SofaItemCodes} 把 PaO2=502842 / FiO2=11010272 / Lac=505845
 * 硬编码为常量。A 院实测确认过，但 B 院 {@code dim_item(abs)} 8 项里
 * 这三个编码命中 0 行——若 B 院用另一套编码体系，这组常量在 B 院永远匹配不上，
 * 且不会报错（只是血气整段为空）。必须先看两院真实编码再决定怎么修。
 */
public class DictCrossSiteProbe {

    private static final String ICU = "ZING_ICU_DB_PROD";
    private static final String CCR = "ZING_CCR_DB_PROD";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("dict-cross-site.txt"), StandardCharsets.UTF_8)) {
            out.println("########## B 院 config_abs_item 全部编码");
            try (Connection c = driver(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                dumpAbsConfig(c, out, ICU);
                out.println();
                out.println("########## B 院 dim_item(abs) 已同步的项目");
                dumpDimAbs(c, out, CCR);
                out.println();
                out.println("########## B 院是否存在其他血气编码线索");
                probeAltCodes(c, out);
            }
        }
        System.out.println("已写入 dict-cross-site.txt");
    }

    private static Connection driver(String url, String user, String pwd) throws SQLException {
        return DriverManager.getConnection(url, user, pwd);
    }

    private static void dumpAbsConfig(Connection c, PrintWriter out, String schema) {
        String sql = "SELECT item_code, item_name, item_unit FROM " + schema
                + ".config_abs_item ORDER BY item_code";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.println("  " + pad(rs.getString(1), 22) + " " + pad(rs.getString(2), 28)
                        + " " + rs.getString(3));
            }
        } catch (SQLException e) {
            out.println("  失败 -> " + one(e.getMessage()));
        }
    }

    private static void dumpDimAbs(Connection c, PrintWriter out, String schema) {
        String sql = "SELECT item_code, item_name, item_unit FROM " + schema
                + ".dim_item WHERE source_module = 'abs' ORDER BY item_code";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.println("  " + pad(rs.getString(1), 22) + " " + pad(rs.getString(2), 28)
                        + " " + rs.getString(3));
            }
        } catch (SQLException e) {
            out.println("  失败 -> " + one(e.getMessage()));
        }
    }

    private static void probeAltCodes(Connection c, PrintWriter out) {
        // 面板三项在 B 院是否以「名称」形式存在，而不是编码
        String sql = "SELECT COUNT(*) FROM " + ICU + ".config_abs_item"
                + " WHERE UPPER(item_name) LIKE '%PO2%'"
                + "    OR UPPER(item_name) LIKE '%FIO2%'"
                + "    OR UPPER(item_name) LIKE '%LA%'";
        scalar(c, out, sql, "按名称模糊匹配到的血气项目数");
        scalar(c, out, "SELECT COUNT(*) FROM " + ICU + ".config_abs_item"
                + " WHERE item_code IN ('502842','11010272','505845')",
                "按 A 院三项编码在 B 院命中的行数");
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                out.println("  " + label + " = " + rs.getLong(1));
            }
        } catch (SQLException e) {
            out.println("  " + label + " 失败 -> " + one(e.getMessage()));
        }
    }

    private static String pad(String s, int w) {
        if (s == null) {
            s = "";
        }
        return s.length() >= w ? s : s + " ".repeat(w - s.length());
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}
