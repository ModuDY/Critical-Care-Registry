import java.sql.*;

/** 只读：呼吸机参数项的真实含义与覆盖，据此构建"机械通气"可算口径 */
public class DmVent2 {
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();
    static final String S = "ZING_ICU_DB_PROD.";

    public static void main(String[] x) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            System.out.println("=== 1. 字典里所有呼吸机相关项 ===");
            q(c, "dict-resp", "SELECT item_code, item_name, item_unit FROM " + S + "CONFIG_OBSERVE_ITEM " +
                "WHERE item_name LIKE '%PEEP%' OR item_name LIKE '%FiO2%' OR item_name LIKE '%潮气%' " +
                "OR item_name LIKE '%模式%' OR item_name LIKE '%压%' OR item_name LIKE '%频率%' " +
                "OR item_name LIKE '%通气%' OR item_name LIKE '%氧%' OR item_name LIKE '%呼吸%' " +
                "ORDER BY item_code");

            System.out.println("=== 2. 这些项在明细里的覆盖（患者数）===");
            q(c, "resp-cover", "SELECT item_code, COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS " +
                "FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD " +
                "WHERE item_code LIKE 'oi_peep%' OR item_code LIKE 'oi_vt%' OR item_code LIKE 'oi_FiO2%' " +
                "OR item_code LIKE 'oi_fio2%' OR item_code LIKE 'oi_Ppeak%' OR item_code LIKE '%模式%' " +
                "OR item_code LIKE 'oi_ie%' OR item_code LIKE 'oi_PS%' OR item_code LIKE 'oi_PC%' " +
                "OR item_code LIKE 'oi_%频率%' OR item_code LIKE 'oi_hxfio2%' OR item_code LIKE 'oi_qdwsh%' " +
                "OR item_code LIKE 'oi_cql%' OR item_code LIKE 'oi_sdcql%' " +
                "GROUP BY item_code ORDER BY PTS DESC");

            System.out.println("=== 3. 用 PEEP/FiO2 推断机械通气患者数（去重）===");
            q(c, "vent-union", "SELECT COUNT(DISTINCT patient_id) AS VENT_PTS FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD " +
                "WHERE item_code IN ('oi_peep','oi_Ppeak','oi_vt','oi_ie','oi_PS','oi_PC','oi_FiO2(设定值)','oi_模式') " +
                "OR item_code LIKE 'oi_%模式' OR item_code LIKE 'oi_%频率(设定值%'");

            System.out.println("=== 4. PEEP 项的实际取值分布（判断是否真记录通气）===");
            q(c, "peep-values", "SELECT item_value, COUNT(*) AS CNT FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD " +
                "WHERE item_code='oi_peep' GROUP BY item_value ORDER BY CNT DESC");

            System.out.println("=== 5. 模式项取值（无创/有创区分）===");
            q(c, "mode-values", "SELECT item_code, item_value, COUNT(*) AS CNT FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD " +
                "WHERE item_code LIKE 'oi_%模式%' GROUP BY item_code, item_value ORDER BY CNT DESC");

            System.out.println("=== 6. A 院同样口径（对比）===");
        }

        // A 院
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.dmUrl(),
                "root", "zing@123")) {
            q(c, "a-resp", "SELECT item_code, COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS " +
                "FROM zing_icu_db_prod.patient_observe_module_item_record " +
                "WHERE item_code LIKE 'oi_peep%' OR item_code LIKE 'oi_vt%' OR item_code LIKE 'oi_FiO2%' " +
                "OR item_code LIKE 'oi_fio2%' OR item_code LIKE 'oi_Ppeak%' OR item_code LIKE '%模式%' " +
                "GROUP BY item_code ORDER BY PTS DESC");
            q(c, "a-vent-union", "SELECT COUNT(DISTINCT patient_id) AS VENT_PTS FROM zing_icu_db_prod.patient_observe_module_item_record " +
                "WHERE item_code IN ('oi_peep','oi_Ppeak','oi_vt','oi_ie','oi_PS','oi_PC') " +
                "OR item_code LIKE 'oi_%模式'");
            q(c, "a-itemname-null", "SELECT COUNT(*) AS TOTAL, SUM(CASE WHEN item_name IS NULL THEN 1 ELSE 0 END) AS NULL_NAME " +
                "FROM zing_icu_db_prod.patient_observe_module_item_record");
            q(c, "b-itemname-null", "SELECT 1 AS X");
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 50) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 28) v = v.substring(0, 28) + "..";
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("  (0 rows)");
        } catch (SQLException e) {
            System.out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
        }
        System.out.println();
    }

    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 110 ? s.substring(0, 110) + "..." : s;
    }
}
