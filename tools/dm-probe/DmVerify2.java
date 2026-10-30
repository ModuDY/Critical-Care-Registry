import java.sql.*;

/**
 * 只读核查三个疑点：
 * 1. B 院机械通气数据到底在哪（医嘱为 0，只能从 measure/observe/advice_execute 找）
 * 2. patient_advice_execute_item.execute_id 到底是什么（关联失败）
 * 3. patient_info_lis_item.in_hospital_no 为何有 45 万个（远超患者数）
 */
public class DmVerify2 {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("################ B 院 DM8 ################");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            bVent(c);
            bExec(c);
            bLis(c);
        }
    }

    // ---------- 1. B 院机械通气在哪 ----------
    static void bVent(Connection c) {
        System.out.println("=== 1. B 院机械通气：搜索所有可能位置 ===");
        q(c, "observe-name-like", "SELECT item_name, COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS " +
                "FROM ZING_ICU_DB_PROD.PATIENT_OBSERVE_MODULE_ITEM_RECORD " +
                "WHERE item_name LIKE '%通气%' OR item_name LIKE '%插管%' OR item_name LIKE '%呼吸机%' " +
                "OR item_name LIKE '%氧疗%' OR item_name LIKE '%气道%' GROUP BY item_name ORDER BY CNT DESC");
        q(c, "measure-name-like", "SELECT item_name, COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS " +
                "FROM ZING_ICU_DB_PROD.PATIENT_MEASURE_MODULE_ITEM_RECORD " +
                "WHERE item_name LIKE '%通气%' OR item_name LIKE '%插管%' OR item_name LIKE '%呼吸机%' " +
                "OR item_name LIKE '%氧疗%' OR item_name LIKE '%气道%' GROUP BY item_name ORDER BY CNT DESC");
        q(c, "advice-name-like", "SELECT name, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_ADVICE " +
                "WHERE name LIKE '%通气%' OR name LIKE '%插管%' OR name LIKE '%呼吸机%' OR name LIKE '%氧%' " +
                "GROUP BY name ORDER BY CNT DESC");
        q(c, "advice-type-dist", "SELECT type_code, advice_type, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_ADVICE GROUP BY type_code, advice_type ORDER BY CNT DESC");
        q(c, "advice-cols-null", "SELECT COUNT(*) AS TOTAL, SUM(CASE WHEN NAME IS NULL THEN 1 ELSE 0 END) AS NAME_NULL, " +
                "SUM(CASE WHEN DRUG_NAME IS NULL THEN 1 ELSE 0 END) AS DRUG_NULL FROM ZING_ICU_DB_PROD.PATIENT_ADVICE");
        System.out.println();
    }

    // ---------- 2. execute_id 是什么 ----------
    static void bExec(Connection c) {
        System.out.println("=== 2. execute_id 关联探查 ===");
        q(c, "exec-sample", "SELECT id, patient_id, execute_id, execute_hour, amount, is_auto FROM ZING_ICU_DB_PROD.PATIENT_ADVICE_EXECUTE_ITEM WHERE ROWNUM<=8");
        q(c, "advice-sample", "SELECT id, name, drug_name, start_time FROM ZING_ICU_DB_PROD.PATIENT_ADVICE WHERE ROWNUM<=8");
        q(c, "exec-match-patient", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_ADVICE_EXECUTE_ITEM E " +
                "JOIN ZING_ICU_DB_PROD.PATIENT_ADVICE A ON E.PATIENT_ID = A.IN_HOSPITAL_NO");
        q(c, "exec-match-id", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_ADVICE_EXECUTE_ITEM E " +
                "JOIN ZING_ICU_DB_PROD.PATIENT_ADVICE A ON E.ID = A.ID");
        q(c, "exec-eid-len", "SELECT LENGTH(execute_id) AS L, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_ADVICE_EXECUTE_ITEM GROUP BY LENGTH(execute_id)");
        System.out.println();
    }

    // ---------- 3. LIS in_hospital_no ----------
    static void bLis(Connection c) {
        System.out.println("=== 3. LIS 的 in_hospital_no 维度 ===");
        q(c, "lis-hisno", "SELECT COUNT(DISTINCT in_hospital_no) AS DIST_HISNO, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO_LIS_ITEM");
        q(c, "info-hisno", "SELECT COUNT(DISTINCT in_hospital_no) AS DIST_HISNO FROM ZING_ICU_DB_PROD.PATIENT_INFO");
        q(c, "lis-in-icu", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT L.in_hospital_no) AS PTS FROM ZING_ICU_DB_PROD.PATIENT_INFO_LIS_ITEM L " +
                "WHERE L.in_hospital_no IN (SELECT in_hospital_no FROM ZING_ICU_DB_PROD.PATIENT_INFO)");
        q(c, "lis-checktime", "SELECT MIN(check_time) AS MIN_T, MAX(check_time) AS MAX_T, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO_LIS_ITEM WHERE check_time >= '2026-01-01'");
        q(c, "lis-lac-in-icu", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT L.in_hospital_no) AS PTS FROM ZING_ICU_DB_PROD.PATIENT_INFO_LIS_ITEM L " +
                "WHERE L.lis_item_name LIKE '%乳酸%' AND L.in_hospital_no IN (SELECT in_hospital_no FROM ZING_ICU_DB_PROD.PATIENT_INFO)");
        System.out.println();
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("  [" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 30) {
                StringBuilder sb = new StringBuilder("    |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 34) v = v.substring(0, 34) + "..";
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("    (0 rows)");
        } catch (SQLException e) {
            System.out.println("    ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }
}
