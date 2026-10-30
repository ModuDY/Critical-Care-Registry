import java.sql.*;

/**
 * 只读：替代终点最终口径验证（两院，方言分写）
 * 修正要点：
 *  - observe 明细 item_name 全 NULL → JOIN config_observe_item 取名称
 *  - LIS 是全院级（45万住院号）→ 必须过滤到 ICU 的 in_hospital_no
 *  - 血管活性药用 patient_advice_execute（自带 patient_id + drug_now_speed）
 */
public class DmFinalEndpoint {

    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();
    static final String B = "ZING_ICU_DB_PROD.";

    public static void main(String[] x) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            System.out.println("########## B 院 DM8：替代终点最终口径 ##########");
            System.out.println();

            System.out.println("=== (1) LOS 可算率 ===");
            q(c, "los", "SELECT COUNT(*) AS STAYS, " +
                "SUM(CASE WHEN IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME>IN_DEPART_TIME THEN 1 ELSE 0 END) AS COMPUTABLE, " +
                "ROUND(100.0*SUM(CASE WHEN IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME>IN_DEPART_TIME THEN 1 ELSE 0 END)/COUNT(*),1) AS PCT " +
                "FROM " + B + "PATIENT_INFO");

            System.out.println("=== (2) 机械通气（JOIN 字典取名称）===");
            q(c, "vent-names", "SELECT CFG.ITEM_NAME, COUNT(*) AS CNT, COUNT(DISTINCT R.PATIENT_ID) AS PTS " +
                "FROM " + B + "PATIENT_OBSERVE_MODULE_ITEM_RECORD R " +
                "JOIN " + B + "CONFIG_OBSERVE_ITEM CFG ON R.ITEM_CODE = CFG.ITEM_CODE " +
                "WHERE R.ITEM_CODE IN ('oi_模式','oi_peep','oi_vt','oi_Ppeak','oi_ie','oi_PS','oi_PC','oi_FiO2(设定值)','oi_VTE') " +
                "GROUP BY CFG.ITEM_NAME ORDER BY PTS DESC");
            q(c, "vent-union", "SELECT COUNT(DISTINCT R.PATIENT_ID) AS VENT_STAYS " +
                "FROM " + B + "PATIENT_OBSERVE_MODULE_ITEM_RECORD R WHERE R.ITEM_CODE IN " +
                "('oi_模式','oi_peep','oi_vt','oi_Ppeak','oi_ie','oi_PS','oi_PC','oi_FiO2(设定值)')");

            System.out.println("=== (3) 血管活性药（execute 表）===");
            q(c, "vaso", "SELECT COUNT(DISTINCT P.ID) AS ICU_STAYS, COUNT(*) AS N_ROWS, " +
                "SUM(CASE WHEN E.DRUG_NOW_SPEED IS NOT NULL THEN 1 ELSE 0 END) AS HAS_SPEED, " +
                "ROUND(100.0*SUM(CASE WHEN E.DRUG_NOW_SPEED IS NOT NULL THEN 1 ELSE 0 END)/COUNT(*),1) AS SPEED_PCT " +
                "FROM " + B + "PATIENT_ADVICE_EXECUTE E JOIN " + B + "PATIENT_INFO P ON E.PATIENT_ID = P.ID " +
                "WHERE E.NAME LIKE '%去甲%' OR E.NAME LIKE '%多巴胺%' OR E.NAME LIKE '%肾上腺素%' OR E.NAME LIKE '%多巴酚丁胺%'");

            System.out.println("=== (4) 器官支持 ===");
            q(c, "crrt", "SELECT COUNT(DISTINCT P.ID) AS CRRT_STAYS FROM " + B + "PATIENT_CRRT_MODULE_ITEM_RECORD R " +
                "JOIN " + B + "PATIENT_INFO P ON R.PATIENT_ID = P.ID");
            q(c, "ecmo", "SELECT COUNT(DISTINCT P.ID) AS ECMO_STAYS FROM " + B + "PATIENT_ECMO_MODULE_ITEM_RECORD R " +
                "JOIN " + B + "PATIENT_INFO P ON R.PATIENT_ID = P.ID");

            System.out.println("=== (5) 乳酸（过滤到 ICU 住院号）===");
            q(c, "lactate", "SELECT COUNT(DISTINCT P.ID) AS ICU_STAYS, COUNT(*) AS N_LIS_ROWS " +
                "FROM " + B + "PATIENT_INFO_LIS_ITEM L " +
                "JOIN " + B + "PATIENT_INFO P ON L.IN_HOSPITAL_NO = P.IN_HOSPITAL_NO " +
                "WHERE L.LIS_ITEM_NAME LIKE '%乳酸%' AND L.CHECK_TIME >= P.IN_DEPART_TIME");
            q(c, "creatinine", "SELECT COUNT(DISTINCT P.ID) AS ICU_STAYS, COUNT(*) AS N_ROWS " +
                "FROM " + B + "PATIENT_INFO_LIS_ITEM L " +
                "JOIN " + B + "PATIENT_INFO P ON L.IN_HOSPITAL_NO = P.IN_HOSPITAL_NO " +
                "WHERE (L.LIS_ITEM_NAME LIKE '%肌酐%') AND L.CHECK_TIME >= P.IN_DEPART_TIME");

            System.out.println("=== (6) 复合终点：存活且未用器官支持 ===");
            q(c, "composite", "SELECT COUNT(*) AS STAYS, " +
                "SUM(CASE WHEN OUT_VEST_TYPE=3 THEN 1 ELSE 0 END) AS DEATH, " +
                "SUM(CASE WHEN IS_IN_DEPART=1 THEN 1 ELSE 0 END) AS STILL_IN " +
                "FROM " + B + "PATIENT_INFO");
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 30) {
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
