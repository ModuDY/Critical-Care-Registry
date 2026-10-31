import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：核对 stg_patient_info 建 dim_patient/dim_encounter/dim_stay 所缺的键。
 *
 * <p><b>为什么要这个探针：</b>{@code stg_patient_info} 是 CORE 三个维表唯一的输入，
 * 但它第一版只映射了 {@code in_hospital_no} 与 {@code in_hospital_serial_no}。
 * 而 {@link com.ccr.core.CrosswalkResolver} 判患者级用的是
 * {@code in_hospital_his_no}（患者注册号），{@code dim_patient.gender} 也需要
 * 源表 {@code gender}——这两列都没进 STG。
 *
 * <p>缺列的后果不是报错，是「CORE 层永远建不出 dim_patient」：
 * 要么整表 0 行，要么退而用 in_hospital_no 当患者键，
 * 把一个住院号当成一个患者——重复入院会被算成不同的人，直接把样本量算错。
 *
 * <p>同时核对两件事：
 * <ol>
 *   <li>这三列在源侧的非空率（键为空的行本来就该被判 UNMATCHED，不能猜）；</li>
 *   <li>STG 十张表当前行数（重建 stg_patient_info 前必须确认它是空的）。</li>
 * </ol>
 */
public class PatientKeyCoverageProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String DB = "zing_ccr_db_prod";

    private static final String[] STG_TABLES = {
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record", "stg_crrt_module_item_record",
            "stg_ecmo_module_item_record", "stg_abs_record_item",
            "stg_patient_info_lis_item", "stg_patient_info",
            "stg_advice_execute", "stg_tube_record"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("patient-key-coverage.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("========== 源侧 patient_info 三个键的填充率 ==========");
            String sql = "SELECT COUNT(*) AS total,"
                    + " COUNT(in_hospital_his_no) AS his_no,"
                    + " COUNT(in_hospital_no) AS hosp_no,"
                    + " COUNT(in_hospital_serial_no) AS serial_no,"
                    + " COUNT(gender) AS gender,"
                    + " COUNT(birthday) AS birth,"
                    + " COUNT(in_depart_time) AS in_depart,"
                    + " COUNT(out_depart_time) AS out_depart,"
                    + " COUNT(out_vest_type) AS vest"
                    + " FROM " + SRC + ".patient_info WHERE del_flag = 0";
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);
                try (ResultSet rs = st.executeQuery(sql)) {
                    if (rs.next()) {
                        long total = rs.getLong("total");
                        out.println("有效行数(del_flag=0) = " + total);
                        pct(out, "in_hospital_his_no", total, rs.getLong("his_no"));
                        pct(out, "in_hospital_no", total, rs.getLong("hosp_no"));
                        pct(out, "in_hospital_serial_no", total, rs.getLong("serial_no"));
                        pct(out, "gender", total, rs.getLong("gender"));
                        pct(out, "birthday", total, rs.getLong("birth"));
                        pct(out, "in_depart_time", total, rs.getLong("in_depart"));
                        pct(out, "out_depart_time", total, rs.getLong("out_depart"));
                        pct(out, "out_vest_type", total, rs.getLong("vest"));
                    }
                }
            }

            out.println();
            out.println("========== 患者级去重后的规模（决定 dim_patient 行数） ==========");
            String uniq = "SELECT COUNT(DISTINCT in_hospital_his_no) AS patients,"
                    + " COUNT(DISTINCT in_hospital_serial_no) AS encounters"
                    + " FROM " + SRC + ".patient_info WHERE del_flag = 0";
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(180);
                try (ResultSet rs = st.executeQuery(uniq)) {
                    if (rs.next()) {
                        out.println("distinct in_hospital_his_no = " + rs.getLong(1));
                        out.println("distinct in_hospital_serial_no = " + rs.getLong(2));
                    }
                }
            }

            out.println();
            out.println("========== gender 取值域（dim_patient.gender 需按此定格） ==========");
            String g = "SELECT gender, COUNT(*) AS n FROM " + SRC + ".patient_info"
                    + " WHERE del_flag = 0 GROUP BY gender ORDER BY n DESC";
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);
                try (ResultSet rs = st.executeQuery(g)) {
                    while (rs.next()) {
                        out.println("  [" + rs.getString(1) + "] -> " + rs.getLong(2));
                    }
                }
            }

            out.println();
            out.println("========== STG 十张表当前行数（重建前必须为空） ==========");
            for (String t : STG_TABLES) {
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(60);
                    try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                        out.println("  " + t + " = " + (rs.next() ? rs.getLong(1) : -1));
                    }
                } catch (Exception e) {
                    out.println("  " + t + " -> 查询失败: " + one(e.getMessage()));
                }
            }
        }
        System.out.println("已写入 patient-key-coverage.txt");
    }

    private static void pct(PrintWriter out, String name, long total, long nonNull) {
        double p = total == 0 ? 0 : 100.0 * nonNull / total;
        out.println(String.format("  %-24s 非空 %-8d / %-8d  %.1f%%  空 %d",
                name, nonNull, total, p, total - nonNull));
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
