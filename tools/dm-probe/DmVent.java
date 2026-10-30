import java.sql.*;

/**
 * 只读：机械通气终局核查
 * B 院医嘱名称里完全没有"通气/插管"，只有药物名(drug)。
 * 那么通气信息只能来自：① observe 项 item_code ② measure 项 ③ CRRT/其他 ④ 护理措施
 */
public class DmVent {
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();
    static final String S = "ZING_ICU_DB_PROD.";

    public static void main(String[] x) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            // 1. observe 里到底有哪些 item_name（按频次 top）
            q(c, "observe-top-items", "SELECT item_name, item_code, COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS " +
                    "FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD GROUP BY item_name, item_code ORDER BY CNT DESC");

            // 2. config_observe_item 里所有项（这是字典，最可信）
            q(c, "cfg-observe-all", "SELECT item_code, item_name, item_unit FROM " + S + "CONFIG_OBSERVE_ITEM ORDER BY item_code");

            // 3. config_measure_item 全部
            q(c, "cfg-measure-all", "SELECT item_code, item_name FROM " + S + "CONFIG_MEASURE_ITEM ORDER BY item_code");

            // 4. 呼吸机参数关键词在 observe 明细里
            q(c, "resp-params", "SELECT item_name, COUNT(*) AS CNT FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD " +
                    "WHERE item_name LIKE '%潮气量%' OR item_name LIKE '%平台压%' OR item_name LIKE '%峰压%' " +
                    "OR item_name LIKE '%PEEP%' OR item_name LIKE '%FiO2%' OR item_name LIKE '%氧浓度%' " +
                    "OR item_name LIKE '%气道%' OR item_name LIKE '%吸氧%' GROUP BY item_name ORDER BY CNT DESC");

            // 5. is_auto 分布（判断哪些是设备自动采集=呼吸机数据）
            q(c, "observe-isauto", "SELECT is_auto, COUNT(*) AS CNT, COUNT(DISTINCT item_name) AS ITEMS FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD GROUP BY is_auto");
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 80) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 30) v = v.substring(0, 30) + "..";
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
