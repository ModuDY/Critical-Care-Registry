import java.sql.*;

/** 只读：血管活性药最终链路 —— execute 表自身带 patient_id + name + drug_now_speed */
public class DmVaso2 {
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();
    static final String S = "ZING_ICU_DB_PROD.";

    public static void main(String[] x) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            System.out.println("=== 1. execute 表本身峰不含药名与泵速 ===");
            q(c, "exec-sample", "SELECT id, patient_id, in_hospital_no, name, back_name, drug_start_speed, " +
                "drug_now_speed, drug_speed_unit, start_time, end_time FROM " + S + "PATIENT_ADVICE_EXECUTE WHERE ROWNUM<=6");

            System.out.println("=== 2. execute 表里有多少血管活性药 ===");
            q(c, "vaso-in-exec", "SELECT name, COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS " +
                "FROM " + S + "PATIENT_ADVICE_EXECUTE " +
                "WHERE name LIKE '%去甲%' OR name LIKE '%多巴胺%' OR name LIKE '%肾上腺素%' OR name LIKE '%多巴酚丁胺%' " +
                "GROUP BY name ORDER BY CNT DESC");

            System.out.println("=== 3. 泵速字段填充率（关键：能否算剂量）===");
            q(c, "speed-fill", "SELECT COUNT(*) AS TOTAL, " +
                "SUM(CASE WHEN drug_now_speed IS NOT NULL THEN 1 ELSE 0 END) AS HAS_NOW_SPEED, " +
                "SUM(CASE WHEN drug_start_speed IS NOT NULL THEN 1 ELSE 0 END) AS HAS_START_SPEED, " +
                "SUM(CASE WHEN drug_speed_unit IS NOT NULL AND drug_speed_unit<>'' THEN 1 ELSE 0 END) AS HAS_UNIT " +
                "FROM " + S + "PATIENT_ADVICE_EXECUTE " +
                "WHERE name LIKE '%去甲%' OR name LIKE '%多巴胺%' OR name LIKE '%肾上腺素%' OR name LIKE '%多巴酚丁胺%'");

            System.out.println("=== 4. 泵速单位与取值 ===");
            q(c, "speed-values", "SELECT drug_speed_unit, ROUND(MIN(drug_now_speed),3) AS MIN_S, ROUND(AVG(drug_now_speed),3) AS AVG_S, " +
                "ROUND(MAX(drug_now_speed),3) AS MAX_S, COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE_EXECUTE " +
                "WHERE (name LIKE '%去甲%' OR name LIKE '%多巴胺%') AND drug_now_speed IS NOT NULL " +
                "GROUP BY drug_speed_unit");

            System.out.println("=== 5. 升压药患者数（去重到 ICU 停留）===");
            q(c, "vaso-stays", "SELECT COUNT(DISTINCT P.ID) AS ICU_STAYS, COUNT(*) AS EXEC_ROWS " +
                "FROM " + S + "PATIENT_ADVICE_EXECUTE E JOIN " + S + "PATIENT_INFO P ON E.PATIENT_ID = P.ID " +
                "WHERE E.name LIKE '%去甲%' OR E.name LIKE '%多巴胺%' OR E.name LIKE '%肾上腺素%' OR E.name LIKE '%多巴酚丁胺%'");

            System.out.println("=== 6. execute_item.amount 与 execute 的对应（amount 单位）===");
            q(c, "amount-check", "SELECT EI.amount, COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE_EXECUTE_ITEM EI " +
                "JOIN " + S + "PATIENT_ADVICE_EXECUTE E ON EI.EXECUTE_ID = E.ID " +
                "WHERE E.name LIKE '%去甲%' GROUP BY EI.amount ORDER BY CNT DESC");

            System.out.println("=== 7. execute 表能否取到 ICU 停留时间窗内 ===");
            q(c, "time-window", "SELECT COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE_EXECUTE E " +
                "JOIN " + S + "PATIENT_INFO P ON E.PATIENT_ID = P.ID " +
                "WHERE E.start_time IS NOT NULL AND E.start_time >= P.IN_DEPART_TIME " +
                "AND (P.OUT_DEPART_TIME IS NULL OR E.start_time <= P.OUT_DEPART_TIME)");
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
