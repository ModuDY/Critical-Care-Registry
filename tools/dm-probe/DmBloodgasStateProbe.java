import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：B 院（DM8）血气链路真实现状核查。
 * <p>
 * 只回答四个问题，不改任何数据：
 * <ol>
 *   <li>B 院源侧血气明细/上级单各有多少行；</li>
 *   <li>DM8 的 STG 血气表当前是否为空；</li>
 *   <li>DM8 的 fact_bloodgas 当前是否为空；</li>
 *   <li>DM8 的 dim_item(abs) 与 dim_stay 是否已就绪（事实层两个前置）。</li>
 * </ol>
 * 这四个数决定「B 院血气能不能跑」，而不是靠 A 院的结论外推。
 */
public class DmBloodgasStateProbe {

    private static final String ICU = "ZING_ICU_DB_PROD";
    private static final String CCR = "ZING_CCR_DB_PROD";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("dm-bloodgas-state.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("########## 源侧（ICU）");
            scalar(c, out, "SELECT COUNT(*) FROM " + ICU + ".patient_abs_record_item",
                    "血气明细总行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + ICU + ".patient_abs_record_item"
                    + " WHERE del_flag = 0", "血气明细 del_flag=0");
            scalar(c, out, "SELECT COUNT(*) FROM " + ICU + ".patient_abs_record",
                    "上级血气单总行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + ICU + ".patient_abs_record"
                    + " WHERE del_flag = 0", "上级单 del_flag=0");
            scalar(c, out, "SELECT COUNT(DISTINCT patient_id) FROM " + ICU
                    + ".patient_abs_record WHERE del_flag = 0", "上级单去重患者数");

            out.println();
            out.println("########## 目标侧（CCR）");
            scalar(c, out, "SELECT COUNT(*) FROM " + CCR + ".stg_abs_record_item",
                    "stg_abs_record_item 行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + CCR + ".fact_bloodgas",
                    "fact_bloodgas 行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + CCR + ".dim_item"
                    + " WHERE source_module = 'abs'", "dim_item(abs) 行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + CCR + ".dim_stay"
                    + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL",
                    "dim_stay 可用停留数");

            out.println();
            out.println("########## 血气三项编码在 dim_item(abs) 的落位");
            panel(c, out);
        }
        System.out.println("已写入 dm-bloodgas-state.txt");
    }

    private static void panel(Connection c, PrintWriter out) throws SQLException {
        String[] codes = {"502842", "11010272", "505845"};
        for (String code : codes) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*), MAX(id) FROM " + CCR + ".dim_item"
                            + " WHERE source_module = 'abs' AND item_code = ?")) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    out.println("  " + code + " 命中 " + rs.getInt(1) + " 行，id="
                            + rs.getLong(2));
                }
            } catch (SQLException e) {
                out.println("  " + code + " 失败 -> " + one(e.getMessage()));
            }
        }
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("  " + label + " = " + rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            out.println("  " + label + " 失败 -> " + one(e.getMessage()));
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
