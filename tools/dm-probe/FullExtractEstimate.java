import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：两侧十张 STG 通道的「源表规模 + STG 现有行数」，用于估算全量抽取耗时。
 *
 * <p>大表（observe 1,810 万 / measure 980 万 / lis 1 亿）按实测 3,300 行/秒估算，
 * 单表可能超过一小时。所以先量清楚规模，再决定哪些表本轮跑、哪些留给夜间调度。
 */
public class FullExtractEstimate {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";

    /** 表名 → 源表计数 SQL（不带库名前缀，运行时补） */
    private static final String[][] TABLES = {
            {"stg_observe_module_item_record", "SELECT COUNT(*) FROM %s.patient_observe_module_item_record"},
            {"stg_io_module_item_record", "SELECT COUNT(*) FROM %s.patient_io_module_item_record"},
            {"stg_measure_module_item_record", "SELECT COUNT(*) FROM %s.patient_measure_module_item_record"},
            {"stg_crrt_module_item_record", "SELECT COUNT(*) FROM %s.patient_crrt_module_item_record"},
            {"stg_ecmo_module_item_record", "SELECT COUNT(*) FROM %s.patient_ecmo_module_item_record"},
            {"stg_patient_info_lis_item", "SELECT COUNT(*) FROM %s.patient_info_lis_item"},
            {"stg_patient_info", "SELECT COUNT(*) FROM %s.patient_info"},
            {"stg_advice_execute", "SELECT COUNT(*) FROM %s.patient_advice_execute"},
            {"stg_tube_record", "SELECT COUNT(*) FROM %s.patient_tube_record"},
            {"stg_doc_record_score", "SELECT COUNT(*) FROM %s.patient_doc_record_score"},
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("side,table,stgNow,srcTotal,estHours@3300rps");
        estimate("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        estimate("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void estimate(String side, String url, String user, String pwd) {
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            for (String[] t : TABLES) {
                long stg = -1;
                long src = -1;
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM " + DB + "." + t[0])) {
                    stg = rs.next() ? rs.getLong(1) : -1;
                } catch (Exception ignored) {
                    // 表不存在
                }
                try {
                    st.setQueryTimeout(120);
                    try (ResultSet rs = st.executeQuery(String.format(t[1], SRC))) {
                        src = rs.next() ? rs.getLong(1) : -1;
                    }
                } catch (Exception e) {
                    System.out.println(side + "," + t[0] + "," + stg + ",QUERY_TIMEOUT");
                    continue;
                }
                double hours = src < 0 ? -1 : src / 3300.0 / 3600.0;
                System.out.println(side + "," + t[0] + "," + stg + "," + src + ","
                        + String.format("%.2f", hours));
            }
        } catch (Exception e) {
            System.out.println(side + ",【连接失败】," + e.getMessage());
        }
    }
}
