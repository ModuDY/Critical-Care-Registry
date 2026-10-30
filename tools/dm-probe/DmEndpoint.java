import java.sql.*;
import java.util.*;

/**
 * 只读：验证"替代终点"是否真实可算。
 * 目标终点：① ICU 停留时长 ② 机械通气时长 ③ 血管活性药使用
 *          ④ CRRT/ECMO 器官支持 ⑤ 转归改善
 * 两院同跑，方言各写。
 */
public class DmEndpoint {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    static final String A = "zing_icu_db_prod.";
    static final String B = "ZING_ICU_DB_PROD.";

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("######################## A 院 MariaDB ########################");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            los(c, A, true);
            vent(c, A, true);
            vaso(c, A, true);
            organ(c, A);
            labs(c, A, true);
        }

        System.out.println();
        System.out.println("######################## B 院 DM8 ########################");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            los(c, B, false);
            vent(c, B, false);
            vaso(c, B, false);
            organ(c, B);
            labs(c, B, false);
        }
    }

    // ---------------- ① ICU 停留时长 ----------------
    static void los(Connection c, String s, boolean mysql) {
        System.out.println("=== ① ICU 停留时长（LOS）可算性 ===");
        String diff = mysql
                ? "TIMESTAMPDIFF(MINUTE, IN_DEPART_TIME, OUT_DEPART_TIME)"
                : "(OUT_DEPART_TIME - IN_DEPART_TIME)*1440";
        q(c, "los-cover", "SELECT COUNT(*) AS TOTAL, " +
                "SUM(CASE WHEN IN_DEPART_TIME IS NULL THEN 1 ELSE 0 END) AS NO_IN, " +
                "SUM(CASE WHEN OUT_DEPART_TIME IS NULL THEN 1 ELSE 0 END) AS NO_OUT, " +
                "SUM(CASE WHEN IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL THEN 1 ELSE 0 END) AS BOTH_OK FROM " + s + "PATIENT_INFO");
        q(c, "los-stat", "SELECT ROUND(MIN(" + diff + ")/60.0,2) AS MIN_H, ROUND(AVG(" + diff + ")/60.0,2) AS AVG_H, " +
                "ROUND(MAX(" + diff + ")/60.0,2) AS MAX_H FROM " + s + "PATIENT_INFO " +
                "WHERE IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME > IN_DEPART_TIME");
        // 异常值：负 LOS / 超长 LOS
        q(c, "los-abnormal", "SELECT " +
                "SUM(CASE WHEN OUT_DEPART_TIME < IN_DEPART_TIME THEN 1 ELSE 0 END) AS NEGATIVE, " +
                "SUM(CASE WHEN " + diff + " > 60*24*60 THEN 1 ELSE 0 END) AS OVER60D, " +
                "SUM(CASE WHEN " + diff + " > 365*24*60 THEN 1 ELSE 0 END) AS OVER365D " +
                "FROM " + s + "PATIENT_INFO WHERE IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL");
        // 分桶分布
        q(c, "los-bucket", "SELECT " +
                "SUM(CASE WHEN d<1 THEN 1 ELSE 0 END) AS LT1D, " +
                "SUM(CASE WHEN d>=1 AND d<3 THEN 1 ELSE 0 END) AS D1_3, " +
                "SUM(CASE WHEN d>=3 AND d<7 THEN 1 ELSE 0 END) AS D3_7, " +
                "SUM(CASE WHEN d>=7 AND d<14 THEN 1 ELSE 0 END) AS D7_14, " +
                "SUM(CASE WHEN d>=14 AND d<30 THEN 1 ELSE 0 END) AS D14_30, " +
                "SUM(CASE WHEN d>=30 THEN 1 ELSE 0 END) AS GE30 FROM (" +
                "SELECT " + diff + "/1440.0 AS d FROM " + s + "PATIENT_INFO " +
                "WHERE IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME >= IN_DEPART_TIME) T");
        System.out.println();
    }

    // ---------------- ② 机械通气 ----------------
    static void vent(Connection c, String s, boolean mysql) {
        System.out.println("=== ② 机械通气：先找 item_code ===");
        q(c, "cfg-measure", "SELECT ITEM_CODE, ITEM_NAME FROM " + s + "CONFIG_MEASURE_ITEM WHERE ITEM_NAME LIKE '%通气%' OR ITEM_NAME LIKE '%插管%' OR ITEM_NAME LIKE '%呼吸机%'");
        q(c, "cfg-observe", "SELECT ITEM_CODE, ITEM_NAME FROM " + s + "CONFIG_OBSERVE_ITEM WHERE ITEM_NAME LIKE '%通气%' OR ITEM_NAME LIKE '%插管%' OR ITEM_NAME LIKE '%潮气量%' OR ITEM_NAME LIKE '%气道%'");
        q(c, "measure-cnt", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT PATIENT_ID) AS PTS, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T " +
                "FROM " + s + "PATIENT_MEASURE_MODULE_ITEM_RECORD WHERE ITEM_NAME LIKE '%通气%'");
        q(c, "advice-vent", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT IN_HOSPITAL_HIS_NO) AS PTS FROM " + s + "PATIENT_ADVICE " +
                "WHERE (NAME LIKE '%机械通气%' OR DRUG_NAME LIKE '%机械通气%' OR NAME LIKE '%气管插管%' OR NAME LIKE '%呼吸机%')");
        System.out.println();
    }

    // ---------------- ③ 血管活性药 ----------------
    static void vaso(Connection c, String s, boolean mysql) {
        System.out.println("=== ③ 血管活性药：从医嘱识别 ===");
        q(c, "drug-cfg", "SELECT DRUG_NAME, COUNT(*) AS CNT FROM " + s + "PATIENT_ADVICE " +
                "WHERE DRUG_NAME LIKE '%肾上腺素%' OR DRUG_NAME LIKE '%多巴胺%' OR DRUG_NAME LIKE '%多巴酚丁胺%' OR DRUG_NAME LIKE '%去甲%' " +
                "GROUP BY DRUG_NAME ORDER BY CNT DESC");
        q(c, "vaso-exec", "SELECT COUNT(*) AS CNT FROM " + s + "PATIENT_ADVICE_EXECUTE_ITEM E " +
                "JOIN " + s + "PATIENT_ADVICE A ON E.ADVICE_ID = A.ID " +
                "WHERE A.DRUG_NAME LIKE '%肾上腺素%' OR A.DRUG_NAME LIKE '%多巴胺%' OR A.DRUG_NAME LIKE '%多巴酚丁胺%'");
        System.out.println();
    }

    // ---------------- ④ 器官支持 ----------------
    static void organ(Connection c, String s) {
        System.out.println("=== ④ CRRT / ECMO 器官支持 ===");
        q(c, "crrt", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT PATIENT_ID) AS PTS, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T FROM " + s + "PATIENT_CRRT_MODULE_ITEM_RECORD");
        q(c, "ecmo", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT PATIENT_ID) AS PTS, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T FROM " + s + "PATIENT_ECMO_MODULE_ITEM_RECORD");
        System.out.println();
    }

    // ---------------- ⑤ 实验室数据（改善判据） ----------------
    static void labs(Connection c, String s, boolean mysql) {
        System.out.println("=== ⑤ 检验数据：转归改善的判据来源 ===");
        q(c, "lis-cover", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT PATIENT_ID) AS PTS, MIN(TEST_TIME) AS MIN_T, MAX(TEST_TIME) AS MAX_T FROM " + s + "PATIENT_INFO_LIS_ITEM");
        q(c, "lis-key", "SELECT ITEM_NAME, COUNT(*) AS CNT FROM " + s + "PATIENT_INFO_LIS_ITEM " +
                "WHERE ITEM_NAME LIKE '%乳酸%' OR ITEM_NAME LIKE '%肌酐%' OR ITEM_NAME LIKE '%氧合%' OR ITEM_NAME LIKE '%胆红素%' OR ITEM_NAME LIKE '%血小板%' " +
                "GROUP BY ITEM_NAME ORDER BY CNT DESC");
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
                    if (v != null && v.length() > 36) v = v.substring(0, 36) + "..";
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
