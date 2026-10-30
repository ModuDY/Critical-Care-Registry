import java.sql.*;

/**
 * 只读：替代终点可算性验证（修正版）
 * 关键修正：A 院表名必须小写（lower_case_table_names=0）；
 *          patient_advice 用 in_hospital_no；lis 用 lis_item_name；
 *          advice_execute 用 execute_id。
 */
public class DmEndpoint2 {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        // A 院用全小写；B 院大写（DM8 大小写不敏感，但保持一致）
        System.out.println("######################## A 院 MariaDB (小写) ########################");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            run(c, "zing_icu_db_prod.", true);
        }
        System.out.println();
        System.out.println("######################## B 院 DM8 ########################");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            run(c, "ZING_ICU_DB_PROD.", false);
        }
    }

    static void run(Connection c, String s, boolean mysql) {
        los(c, s, mysql);
        vent(c, s);
        vaso(c, s);
        organ(c, s);
        lis(c, s);
    }

    static void los(Connection c, String s, boolean mysql) {
        System.out.println("=== (1) ICU 停留时长 LOS ===");
        String diff = mysql
                ? "TIMESTAMPDIFF(MINUTE, in_depart_time, out_depart_time)"
                : "(OUT_DEPART_TIME - IN_DEPART_TIME)*1440";
        q(c, "cover", "SELECT COUNT(*) AS TOTAL, SUM(CASE WHEN IN_DEPART_TIME IS NULL THEN 1 ELSE 0 END) AS NO_IN, " +
                "SUM(CASE WHEN OUT_DEPART_TIME IS NULL THEN 1 ELSE 0 END) AS NO_OUT, " +
                "SUM(CASE WHEN IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL THEN 1 ELSE 0 END) AS BOTH_OK " +
                "FROM " + s + "patient_info");
        q(c, "stat", "SELECT ROUND(MIN(" + diff + ")/60.0,2) AS MIN_H, ROUND(AVG(" + diff + ")/60.0,2) AS AVG_H, " +
                "ROUND(MAX(" + diff + ")/60.0,1) AS MAX_H FROM " + s + "patient_info " +
                "WHERE IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME > IN_DEPART_TIME");
        q(c, "abnormal", "SELECT SUM(CASE WHEN OUT_DEPART_TIME < IN_DEPART_TIME THEN 1 ELSE 0 END) AS NEG, " +
                "SUM(CASE WHEN " + diff + " > 60*1440 THEN 1 ELSE 0 END) AS OVER60D, " +
                "SUM(CASE WHEN " + diff + " > 365*1440 THEN 1 ELSE 0 END) AS OVER365D " +
                "FROM " + s + "patient_info WHERE IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL");
        q(c, "bucket", "SELECT SUM(CASE WHEN d<1 THEN 1 ELSE 0 END) AS LT1D, " +
                "SUM(CASE WHEN d>=1 AND d<3 THEN 1 ELSE 0 END) AS D1_3, " +
                "SUM(CASE WHEN d>=3 AND d<7 THEN 1 ELSE 0 END) AS D3_7, " +
                "SUM(CASE WHEN d>=7 AND d<14 THEN 1 ELSE 0 END) AS D7_14, " +
                "SUM(CASE WHEN d>=14 AND d<30 THEN 1 ELSE 0 END) AS D14_30, " +
                "SUM(CASE WHEN d>=30 THEN 1 ELSE 0 END) AS GE30 FROM (SELECT " + diff + "/1440.0 AS d FROM " + s +
                "patient_info WHERE IN_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME IS NOT NULL AND OUT_DEPART_TIME >= IN_DEPART_TIME) T");
        System.out.println();
    }

    static void vent(Connection c, String s) {
        System.out.println("=== (2) 机械通气（observe 模块的通气相关项）===");
        q(c, "observe-items", "SELECT item_code, item_name, COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS " +
                "FROM " + s + "patient_observe_module_item_record " +
                "WHERE item_name LIKE '%通气%' OR item_name LIKE '%潮气量%' OR item_name LIKE '%插管%' " +
                "OR item_name LIKE '%气道%' OR item_name LIKE '%呼吸%' " +
                "GROUP BY item_code, item_name ORDER BY CNT DESC");
        q(c, "advice-vent", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT in_hospital_no) AS PTS FROM " + s + "patient_advice " +
                "WHERE name LIKE '%机械通气%' OR name LIKE '%气管插管%' OR name LIKE '%呼吸机%'");
        q(c, "advice-vent-detail", "SELECT name, COUNT(*) AS CNT FROM " + s + "patient_advice " +
                "WHERE name LIKE '%通气%' OR name LIKE '%插管%' OR name LIKE '%呼吸机%' OR name LIKE '%氧疗%' " +
                "GROUP BY name ORDER BY CNT DESC");
        System.out.println();
    }

    static void vaso(Connection c, String s) {
        System.out.println("=== (3) 血管活性药（医嘱药物维度）===");
        q(c, "drug-top", "SELECT drug_name, COUNT(*) AS CNT, COUNT(DISTINCT in_hospital_no) AS PTS FROM " + s + "patient_advice " +
                "WHERE drug_name LIKE '%肾上腺素%' OR drug_name LIKE '%多巴胺%' OR drug_name LIKE '%多巴酚丁胺%' OR drug_name LIKE '%去甲%' " +
                "GROUP BY drug_name ORDER BY CNT DESC");
        q(c, "exec-amount", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT E.patient_id) AS PTS, " +
                "ROUND(MIN(E.amount),3) AS MIN_AMT, ROUND(AVG(E.amount),3) AS AVG_AMT, ROUND(MAX(E.amount),3) AS MAX_AMT " +
                "FROM " + s + "patient_advice_execute_item E JOIN " + s + "patient_advice A ON E.execute_id = A.id " +
                "WHERE A.drug_name LIKE '%去甲%' OR A.drug_name LIKE '%多巴胺%' OR A.drug_name LIKE '%肾上腺素%'");
        System.out.println();
    }

    static void organ(Connection c, String s) {
        System.out.println("=== (4) CRRT / ECMO ===");
        q(c, "crrt", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS, MIN(item_time) AS MIN_T, MAX(item_time) AS MAX_T " +
                "FROM " + s + "patient_crrt_module_item_record");
        q(c, "ecmo", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT patient_id) AS PTS, MIN(item_time) AS MIN_T, MAX(item_time) AS MAX_T " +
                "FROM " + s + "patient_ecmo_module_item_record");
        System.out.println();
    }

    static void lis(Connection c, String s) {
        System.out.println("=== (5) 检验（转归改善判据：乳酸/肌酐/胆红素/血小板）===");
        q(c, "lis-cover", "SELECT COUNT(*) AS CNT, COUNT(DISTINCT in_hospital_no) AS PTS, MIN(check_time) AS MIN_T, MAX(check_time) AS MAX_T " +
                "FROM " + s + "patient_info_lis_item");
        q(c, "lis-key", "SELECT lis_item_name, COUNT(*) AS CNT, COUNT(DISTINCT in_hospital_no) AS PTS " +
                "FROM " + s + "patient_info_lis_item " +
                "WHERE lis_item_name LIKE '%乳酸%' OR lis_item_name LIKE '%肌酐%' OR lis_item_name LIKE '%胆红素%' " +
                "OR lis_item_name LIKE '%血小板%' OR lis_item_name LIKE '%氧合%' " +
                "GROUP BY lis_item_name ORDER BY CNT DESC");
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
