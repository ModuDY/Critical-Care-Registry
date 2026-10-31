import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：比对两院 patient_info 的列差异（重点是 STG 映射用到的列）。
 *
 * <p>原因：探针在 A 院执行 {@code transfer_in_time} 成功，在 B 院达梦报「无效的列名」。
 * 这说明两院同表结构不完全一致。方案的「一套程序装两家医院」前提是
 * <b>代码不写死任何一院的列</b>，所以必须精确知道哪些列只在某院存在。
 *
 * <p>DM 侧走 {@code ALL_TAB_COLUMNS}（information_schema 在达梦不可用，已实测）。
 */
public class CrossHospitalColumnDiff {

    private static final String SRC = "zing_icu_db_prod";

    /** STG 映射用到的 patient_info 列 */
    private static final String[] NEEDED = {
            "id", "in_hospital_no", "in_hospital_serial_no", "age", "age_unit", "birthday",
            "ward_code", "ward_name", "depart_code", "depart_name", "bed_code",
            "in_hospital_time", "in_depart_time", "out_depart_time", "transfer_in_time",
            "out_vest_type", "out_vest_remark", "die_time", "is_in_hospital", "del_flag", "del_time"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("cross-hospital-cols.txt"), StandardCharsets.UTF_8)) {

            java.util.Set<String> a = columns("MariaDB");
            java.util.Set<String> b = columns("达梦");

            out.println("A 院 patient_info 列数 = " + a.size());
            out.println("B 院 patient_info 列数 = " + b.size());
            out.println();

            out.println("=== STG 映射所需列在两院的可用性 ===");
            out.println(String.format("%-24s %-10s %-10s", "列名", "A 院", "B 院"));
            for (String c : NEEDED) {
                boolean inA = a.contains(c.toUpperCase(java.util.Locale.ROOT));
                boolean inB = b.contains(c.toUpperCase(java.util.Locale.ROOT));
                String flag = (inA && inB) ? "" : "   << 缺失";
                out.println(String.format("%-24s %-10s %-10s%s", c,
                        inA ? "有" : "无", inB ? "有" : "无", flag));
            }

            out.println();
            out.println("=== 仅 A 院有的列（B 院缺失）===");
            java.util.TreeSet<String> onlyA = new java.util.TreeSet<>(a);
            onlyA.removeAll(b);
            for (String c : onlyA) {
                out.println("  " + c);
            }

            out.println();
            out.println("=== 仅 B 院有的列（A 院缺失）===");
            java.util.TreeSet<String> onlyB = new java.util.TreeSet<>(b);
            onlyB.removeAll(a);
            for (String c : onlyB) {
                out.println("  " + c);
            }
        }
        System.out.println("已写入 cross-hospital-cols.txt");
    }

    private static java.util.Set<String> columns(String side) throws SQLException {
        java.util.Set<String> s = new java.util.HashSet<>();
        if ("MariaDB".equals(side)) {
            try (Connection c = DriverManager.getConnection(
                        DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                       + "WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='patient_info'")) {
                while (rs.next()) {
                    s.add(rs.getString(1).toUpperCase(java.util.Locale.ROOT));
                }
            }
        } else {
            try (Connection c = DriverManager.getConnection(
                        DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS "
                       + "WHERE OWNER='" + SRC.toUpperCase() + "' AND TABLE_NAME='patient_info'")) {
                while (rs.next()) {
                    s.add(rs.getString(1).toUpperCase(java.util.Locale.ROOT));
                }
            }
        }
        return s;
    }
}
