import java.sql.*;

/** 只读：execute_id 到底指向哪张表（血管活性药剂量归属的关键） */
public class DmExec {
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();
    static final String S = "ZING_ICU_DB_PROD.";

    public static void main(String[] x) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            System.out.println("=== 1. 含 execute 的候选表 ===");
            q(c, "tables", "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='ZING_ICU_DB_PROD' " +
                "AND (TABLE_NAME LIKE '%EXECUTE%' OR TABLE_NAME LIKE '%ADVICE%') ORDER BY TABLE_NAME");

            System.out.println("=== 2. execute_id 能否匹配到各候选表的 id ===");
            for (String t : new String[]{"PATIENT_ADVICE", "PATIENT_ORIGINAL_ADVICE", "PATIENT_ADVICE_EXECUTE",
                    "PATIENT_ADVICE_PDA", "PATIENT_ADVICE_EXECUTE_LIQUID_RECORD"}) {
                q(c, "match-" + t, "SELECT COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE_EXECUTE_ITEM E " +
                    "JOIN " + S + t + " T ON E.EXECUTE_ID = T.ID");
            }

            System.out.println("=== 3. execute_hour 与 advice.start_time 的关系（用 patient_id + 时间窗）===");
            q(c, "pid-advice", "SELECT COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE_EXECUTE_ITEM E " +
                "JOIN " + S + "PATIENT_INFO P ON E.PATIENT_ID = P.ID");
            q(c, "sample-pid", "SELECT E.patient_id AS E_PID, E.execute_hour, E.amount FROM " + S +
                "PATIENT_ADVICE_EXECUTE_ITEM E WHERE ROWNUM<=5");

            System.out.println("=== 4. patient_advice.patient_id 是否存在 ===");
            q(c, "advice-has-pid", "SELECT COUNT(*) AS CNT FROM ALL_TAB_COLUMNS WHERE OWNER='ZING_ICU_DB_PROD' " +
                "AND TABLE_NAME='PATIENT_ADVICE' AND COLUMN_NAME LIKE '%PATIENT%'");

            System.out.println("=== 5. patient_advice 的 in_hospital_no 与 patient_info.id 能否匹配 ===");
            q(c, "advice-hisno-vs-infoid", "SELECT COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE A " +
                "JOIN " + S + "PATIENT_INFO P ON A.IN_HOSPITAL_NO = P.ID");
            q(c, "advice-hisno-vs-hisno", "SELECT COUNT(*) AS CNT FROM " + S + "PATIENT_ADVICE A " +
                "JOIN " + S + "PATIENT_INFO P ON A.IN_HOSPITAL_NO = P.IN_HOSPITAL_NO");

            System.out.println("=== 6. 去甲肾上腺素医嘱样本（看真实结构）===");
            q(c, "nor-sample", "SELECT id, in_hospital_no, in_hospital_serial_no, name, drug_name, drug_dose, " +
                "drug_dose_unit, freq_name, start_time, end_time, type_code FROM " + S + "PATIENT_ADVICE " +
                "WHERE drug_name LIKE '%去甲%' AND ROWNUM<=5");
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
