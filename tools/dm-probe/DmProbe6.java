import java.sql.*;

/** 第六轮：只读。核实时间跨度真相 + 规模 + 死亡口径 —— 这几项直接决定队列可行性 */
public class DmProbe6 {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();
    static final String O = "zing_icu_db_prod";

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            c.setAutoCommit(true);
            spans(c);
            size(c);
            death(c);
            freshness(c);
        }
    }

    static void spans(Connection c) {
        System.out.println("=== 真实时间跨度（最关键的队列约束）===");
        q(c, "observe-record", "SELECT COUNT(*) AS CNT, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T " +
                "FROM " + O + ".patient_observe_module_item_record WHERE ITEM_TIME IS NOT NULL");
        q(c, "observe-history", "SELECT COUNT(*) AS CNT, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T " +
                "FROM " + O + ".patient_observe_module_item_history WHERE ITEM_TIME IS NOT NULL");
        q(c, "io-record", "SELECT COUNT(*) AS CNT, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T " +
                "FROM " + O + ".patient_io_module_item_record WHERE ITEM_TIME IS NOT NULL");
        q(c, "io-history", "SELECT COUNT(*) AS CNT, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T " +
                "FROM " + O + ".patient_io_module_item_history WHERE ITEM_TIME IS NOT NULL");
        q(c, "measure-record", "SELECT COUNT(*) AS CNT, MIN(ITEM_TIME) AS MIN_T, MAX(ITEM_TIME) AS MAX_T " +
                "FROM " + O + ".patient_measure_module_item_record WHERE ITEM_TIME IS NOT NULL");
        q(c, "advice-exec", "SELECT COUNT(*) AS CNT, MIN(EXEC_TIME) AS MIN_T, MAX(EXEC_TIME) AS MAX_T " +
                "FROM " + O + ".patient_advice_execute_item");
        System.out.println();
        System.out.println("=== 按月分布：观察明细近 12 个月 ===");
        q(c, "by-month", "SELECT TO_CHAR(ITEM_TIME,'YYYY-MM') AS YM, COUNT(*) AS CNT " +
                "FROM " + O + ".patient_observe_module_item_record GROUP BY TO_CHAR(ITEM_TIME,'YYYY-MM') ORDER BY YM");
        System.out.println();
        System.out.println("=== 出入量按月（判断是否只有近几年）===");
        q(c, "io-by-month", "SELECT TO_CHAR(ITEM_TIME,'YYYY-MM') AS YM, COUNT(*) AS CNT " +
                "FROM " + O + ".patient_io_module_item_record GROUP BY TO_CHAR(ITEM_TIME,'YYYY-MM') ORDER BY YM");
        System.out.println();
    }

    static void size(Connection c) {
        System.out.println("=== 数据库物理规模 ===");
        q(c, "total-size", "SELECT TOTAL_SIZE AS PAGES, TOTAL_SIZE*32768/1024/1024/1024 AS EST_GB FROM V$DATABASE");
        q(c, "tablespace", "SELECT NAME, TOTAL_SIZE, FILE_SIZE FROM V$TABLESPACE");
        q(c, "df", "SELECT COUNT(*) AS FILES, SUM(TOTAL_SIZE) AS SUM_PAGES FROM V$DATAFILE");
        System.out.println();
        System.out.println("=== 库内真实行数抽样（COUNT 实测）===");
        q(c, "real", "SELECT 'patient_observe_module_item_record' AS T, COUNT(*) AS CNT FROM " + O + ".patient_observe_module_item_record " +
                "UNION ALL SELECT 'patient_observe_module_item_history', COUNT(*) FROM " + O + ".patient_observe_module_item_history " +
                "UNION ALL SELECT 'patient_measure_module_item_record', COUNT(*) FROM " + O + ".patient_measure_module_item_record " +
                "UNION ALL SELECT 'patient_info_lis_item', COUNT(*) FROM " + O + ".patient_info_lis_item");
        System.out.println();
    }

    static void death(Connection c) {
        System.out.println("=== 死亡/结局口径核对（文档称 out_vest_type=3 有 168 例、die_time 46 例）===");
        q(c, "vest", "SELECT OUT_VEST_TYPE AS V, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY OUT_VEST_TYPE ORDER BY V");
        q(c, "die-time-notnull", "SELECT COUNT(*) AS CNT FROM " + O + ".patient_info WHERE DIE_TIME IS NOT NULL");
        q(c, "cure-grade", "SELECT CURE_GRADE AS V, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY CURE_GRADE ORDER BY CNT DESC");
        q(c, "out-depart-vs-hosp", "SELECT COUNT(*) AS CNT_OUT_DEPART FROM " + O + ".patient_info WHERE OUT_DEPART_TIME IS NOT NULL");
        System.out.println();
        System.out.println("=== 真实在院 ICU 停留数 ===");
        q(c, "in-icu", "SELECT IS_IN_DEPART AS V, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY IS_IN_DEPART");
        System.out.println();
    }

    static void freshness(Connection c) {
        System.out.println("=== 数据新鲜度（判断 DM 是否在实时同步）===");
        q(c, "max-create", "SELECT MAX(CREATE_TIME) AS MAX_CREATE, SYSDATE AS NOW_T FROM " + O + ".patient_observe_module_item_record");
        q(c, "patient-max", "SELECT MAX(CREATE_TIME) AS MAX_CREATE FROM " + O + ".patient_info");
        q(c, "patient-years", "SELECT TO_CHAR(IN_HOSPITAL_TIME,'YYYY') AS Y, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY TO_CHAR(IN_HOSPITAL_TIME,'YYYY') ORDER BY Y");
        q(c, "doctor-sofa", "SELECT COUNT(*) AS CNT FROM zing_doctor_db_prod.patient_doc_sofa_score_record");
        System.out.println();
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 60) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 40) v = v.substring(0, 40) + "..";
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("  (0 rows)");
        } catch (SQLException e) {
            System.out.println("  ERR " + e.getErrorCode() + " :: " + trim(e.getMessage()));
        }
    }

    static String trim(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 130 ? s.substring(0, 130) + "..." : s;
    }
}
