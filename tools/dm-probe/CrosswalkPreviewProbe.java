import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：用 {@link com.ccr.core.CrosswalkResolver} 的判据预演一遍，
 * 看会判出多少 MATCHED / UNMATCHED / AMBIGUOUS。
 *
 * <p><b>为什么必须先跑这个：</b>CrosswalkResolver 的规则三是
 * 「同一住院流水号出现在多个患者下 → 判 AMBIGUOUS，整条排除在事实层之外」。
 * 这条规则本身是对的（源数据冲突不能猜），但<b>代价是把涉事的全部停留一起排除</b>——
 * 一旦某个高频流水号被复用，排除量可能远超预期，而这件事在 dim_stay 里
 * 只会表现为「行数比源少」，看不出原因。
 *
 * <p>上一轮已实测 A 院 {@code in_hospital_no} 有 188 个被多患者共用；
 * 而 crosswalk 用的是 {@code in_hospital_serial_no}，两者不是同一列，
 * 必须单独核。若复用率高，就需要在实施前先和院方确认口径，
 * 而不是等 dim_stay 建完发现行数对不上才回头查。
 */
public class CrosswalkPreviewProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("crosswalk-preview.txt"), StandardCharsets.UTF_8)) {

            out.println("########## A 院 MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                probe(out, c);
            }
            out.println();
            out.println("########## B 院 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                probe(out, c);
            }
        }
        System.out.println("已写入 crosswalk-preview.txt");
    }

    private static void probe(PrintWriter out, Connection c) {
        String base = " FROM " + SRC + ".patient_info WHERE del_flag = 0";

        // 1. 三个判据各自的命中量
        out.println("--- 1. 三条判据的命中量（对应 CrosswalkResolver 规则 1-3）---");
        cnt(out, c, "规则1 his_no 为空（→ UNMATCHED）",
                "SELECT COUNT(*)" + base + " AND (in_hospital_his_no IS NULL"
                        + " OR TRIM(in_hospital_his_no) = '')");
        cnt(out, c, "规则2 serial_no 为空（→ UNMATCHED）",
                "SELECT COUNT(*)" + base + " AND (in_hospital_serial_no IS NULL"
                        + " OR TRIM(in_hospital_serial_no) = '')");

        // 规则3：同一 serial 出现在多个 his_no 下
        out.println("  规则3 serial_no 跨患者复用的停留数（→ AMBIGUOUS）:");
        String amb = "SELECT COUNT(*) FROM " + SRC + ".patient_info p WHERE p.del_flag = 0"
                + " AND TRIM(p.in_hospital_serial_no) <> ''"
                + " AND p.in_hospital_serial_no IN ("
                + "   SELECT s.in_hospital_serial_no FROM " + SRC + ".patient_info s"
                + "   WHERE s.del_flag = 0 AND TRIM(s.in_hospital_serial_no) <> ''"
                + "   GROUP BY s.in_hospital_serial_no"
                + "   HAVING COUNT(DISTINCT s.in_hospital_his_no) > 1)";
        cnt(out, c, "    受影响停留", amb);

        // 复用规模的样例
        out.println("  复用流水号样例（按患者数降序，最多 10 条）:");
        String sample = "SELECT in_hospital_serial_no, COUNT(DISTINCT in_hospital_his_no) AS pats,"
                + " COUNT(*) AS rows_" + base
                + " AND TRIM(in_hospital_serial_no) <> ''"
                + " GROUP BY in_hospital_serial_no"
                + " HAVING COUNT(DISTINCT in_hospital_his_no) > 1 ORDER BY pats DESC";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            st.setMaxRows(10);
            try (ResultSet rs = st.executeQuery(sample)) {
                boolean any = false;
                while (rs.next()) {
                    out.println("    serial=[" + rs.getString(1) + "] 患者数=" + rs.getLong(2)
                            + " 停留数=" + rs.getLong(3));
                    any = true;
                }
                if (!any) {
                    out.println("    （无跨患者复用）");
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }

        // 2. 三个键的空值形态：是 '' 还是 NULL，直接影响 trim 判定
        out.println("--- 2. 空值是 NULL 还是空串 ---");
        String shape = "SELECT SUM(CASE WHEN in_hospital_his_no IS NULL THEN 1 ELSE 0 END) AS a,"
                + " SUM(CASE WHEN in_hospital_his_no = '' THEN 1 ELSE 0 END) AS b,"
                + " SUM(CASE WHEN in_hospital_serial_no IS NULL THEN 1 ELSE 0 END) AS cc,"
                + " SUM(CASE WHEN in_hospital_serial_no = '' THEN 1 ELSE 0 END) AS d" + base;
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(shape)) {
                if (rs.next()) {
                    out.println("  his_no:     NULL=" + rs.getLong(1) + "，空串=" + rs.getLong(2));
                    out.println("  serial_no:  NULL=" + rs.getLong(3) + "，空串=" + rs.getLong(4));
                }
            }
        } catch (Exception e) {
            out.println("  失败: " + one(e.getMessage()));
        }

        // 3. dim_encounter 的键 (his_no, in_hospital_no) 是否唯一
        out.println("--- 3. (his_no, in_hospital_no) 唯一性（dim_encounter 唯一键）---");
        cnt(out, c, "重复组合数", "SELECT COUNT(*) FROM ("
                + " SELECT in_hospital_his_no, in_hospital_no" + base
                + " GROUP BY in_hospital_his_no, in_hospital_no HAVING COUNT(*) > 1) t");

        // 4. dim_stay 的 in_depart_time 缺失量（NOT NULL 列，缺了就写不进去）
        out.println("--- 4. dim_stay 必填列缺失量 ---");
        cnt(out, c, "in_depart_time 为空（dim_stay NOT NULL，必须隔离）",
                "SELECT COUNT(*)" + base + " AND in_depart_time IS NULL");
        cnt(out, c, "out_vest_type 为空（→ outcome=unknown）",
                "SELECT COUNT(*)" + base + " AND out_vest_type IS NULL");
    }

    private static void cnt(PrintWriter out, Connection c, String label, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(sql)) {
                out.println("  " + label + " = " + (rs.next() ? rs.getLong(1) : -1));
            }
        } catch (Exception e) {
            out.println("  " + label + " -> 失败: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
