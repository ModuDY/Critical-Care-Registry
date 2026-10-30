import java.sql.*;

/** 只读：查真实列名，为替代终点探查做准备 */
public class DmCols {
    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    static final String[] T = {
        "patient_advice",
        "patient_advice_execute_item",
        "patient_info_lis_item",
        "patient_info_lis",
        "patient_measure_module_item_record",
        "patient_observe_module_item_record",
        "patient_crrt_module_item_record",
    };

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("############ A 院 (小写 schema/表) ############");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            for (String t : T) cols(c, "zing_icu_db_prod", t, true);
        }
        System.out.println();
        System.out.println("############ B 院 ############");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            for (String t : T) cols(c, "ZING_ICU_DB_PROD", t, false);
        }
    }

    static void cols(Connection c, String s, String t, boolean mysql) {
        System.out.println("[" + t + "]");
        String sql = mysql
            ? "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION"
            : "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS WHERE OWNER=? AND TABLE_NAME=? ORDER BY COLUMN_ID";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, mysql ? s : s.toUpperCase());
            ps.setString(2, mysql ? t : t.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                StringBuilder sb = new StringBuilder("  ");
                int n = 0;
                while (rs.next()) {
                    sb.append(rs.getString(1).toLowerCase()).append(n % 3 == 2 ? "\n  " : ", ");
                    n++;
                }
                System.out.println(n == 0 ? "  (表不存在)" : sb.toString());
            }
        } catch (SQLException e) {
            System.out.println("  ERR " + one(e.getMessage()));
        }
        System.out.println();
    }

    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 110 ? s.substring(0, 110) + "..." : s;
    }
}
