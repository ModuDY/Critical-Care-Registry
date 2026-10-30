import java.sql.*;

/** 只读：血管活性药完整链路 execute_item → execute → advice 的可用性验证 */
public class DmVaso {
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();
    static final String S = "ZING_ICU_DB_PROD.";

    public static void main(String[] x) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            System.out.println("=== 1. patient_advice_execute 结构 ===");
            q(c, "exec-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='ZING_ICU_DB_PROD' " +
                "AND TABLE_NAME='PATIENT_ADVICE_EXECUTE' ORDER BY COLUMN_ID");

            System.out.println("=== 2. 三段 JOIN 是否成立 ===");
            q(c, "triple-join", "SELECT COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE_EXECUTE_ITEM EI " +
                "JOIN " + S + "PATIENT_ADVICE_EXECUTE E ON EI.EXECUTE_ID = E.ID " +
                "JOIN " + S + "PATIENT_ADVICE A ON E.ADVICE_ID = A.ID");

            System.out.println("=== 3. 血管活性药的真实执行记录 ===");
            q(c, "vaso-exec", "SELECT A.DRUG_NAME, COUNT(*) AS CNT, COUNT(DISTINCT EI.PATIENT_ID) AS PTS, " +
                "ROUND(MIN(EI.AMOUNT),3) AS MIN_AMT, ROUND(AVG(EI.AMOUNT),3) AS AVG_AMT, ROUND(MAX(EI.AMOUNT),3) AS MAX_AMT " +
                "FROM " + S + "PATIENT_ADVICE_EXECUTE_ITEM EI " +
                "JOIN " + S + "PATIENT_ADVICE_EXECUTE E ON EI.EXECUTE_ID = E.ID " +
                "JOIN " + S + "PATIENT_ADVICE A ON E.ADVICE_ID = A.ID " +
                "WHERE A.DRUG_NAME LIKE '%去甲%' OR A.DRUG_NAME LIKE '%多巴胺%' OR A.DRUG_NAME LIKE '%肾上腺素%' " +
                "OR A.DRUG_NAME LIKE '%多巴酚丁胺%' GROUP BY A.DRUG_NAME ORDER BY CNT DESC");

            System.out.println("=== 4. 能算出升压药患者数（去重到 ICU 停留）===");
            q(c, "vaso-patients", "SELECT COUNT(DISTINCT P.ID) AS ICU_STAYS, COUNT(DISTINCT P.IN_HOSPITAL_NO) AS HISNOS " +
                "FROM " + S + "PATIENT_ADVICE_EXECUTE_ITEM EI " +
                "JOIN " + S + "PATIENT_ADVICE_EXECUTE E ON EI.EXECUTE_ID = E.ID " +
                "JOIN " + S + "PATIENT_ADVICE A ON E.ADVICE_ID = A.ID " +
                "JOIN " + S + "PATIENT_INFO P ON A.IN_HOSPITAL_NO = P.IN_HOSPITAL_NO " +
                "WHERE A.DRUG_NAME LIKE '%去甲%' OR A.DRUG_NAME LIKE '%多巴胺%' OR A.DRUG_NAME LIKE '%肾上腺素%' " +
                "OR A.DRUG_NAME LIKE '%多巴酚丁胺%'");

            System.out.println("=== 5. 剂量单位是否统一（速度型 vs 剂量型）===");
            q(c, "dose-unit", "SELECT A.DRUG_DOSE_UNIT, A.DRUG_NAME, COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE A " +
                "WHERE A.DRUG_NAME LIKE '%去甲%' OR A.DRUG_NAME LIKE '%多巴胺%' " +
                "GROUP BY A.DRUG_DOSE_UNIT, A.DRUG_NAME ORDER BY CNT DESC");

            System.out.println("=== 6. 是否记录了泵速（default_speed） ===");
            q(c, "speed", "SELECT COUNT(*) AS TOTAL, SUM(CASE WHEN DEFAULT_SPEED IS NOT NULL AND DEFAULT_SPEED<>0 THEN 1 ELSE 0 END) AS HAS_SPEED, " +
                "SUM(CASE WHEN DEFAULT_DOSE IS NOT NULL AND DEFAULT_DOSE<>0 THEN 1 ELSE 0 END) AS HAS_DOSE " +
                "FROM " + S + "PATIENT_ADVICE WHERE DRUG_NAME LIKE '%去甲%'");
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 40) {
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
