import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：把 A 院现有的正式批次行数与源表应有行数并排，判定哪些是「半批数据」。
 *
 * <p><b>判据：</b>正式批次的行数应等于「源总 − 过滤」，即
 * {@code del_flag = 0} 的行数（带 JOIN 的表还要再减过滤类规则）。
 * 若明显小于该值，说明是早期试跑留下的部分批次，不能给下游用来当分母。
 *
 * <p>只发 SELECT。
 */
public class StgBatchHonesty {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000"), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            st.setQueryTimeout(600);
            check(st, "stg_observe_module_item_record", "20261101",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_observe_module_item_record"
                            + " WHERE del_flag = 0");
            check(st, "stg_measure_module_item_record", "20261101",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_measure_module_item_record"
                            + " WHERE del_flag = 0");
            check(st, "stg_crrt_module_item_record", "20261101",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_crrt_module_item_record"
                            + " WHERE del_flag = 0");
            check(st, "stg_advice_execute", "20261101",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_advice_execute"
                            + " WHERE del_flag = 0");
            check(st, "stg_tube_record", "20261101",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_tube_record"
                            + " WHERE del_flag = 0");
            check(st, "stg_doc_record_score", "prod-20261101",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_doc_record_score s"
                            + " JOIN " + SRC + ".patient_doc_record d"
                            + "   ON d.id = s.doc_record_id AND d.del_flag = 0"
                            + " WHERE s.del_flag = 0");
            check(st, "stg_patient_info", "20261031",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_info WHERE del_flag = 0");
        }
    }

    private static void check(Statement st, String table, String batch, String srcSql) {
        long have;
        long should;
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_ccr_db_prod."
                + table + " WHERE load_batch = '" + batch + "'")) {
            have = rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            System.out.println(pad(table) + "【查询失败】");
            return;
        }
        try (ResultSet rs = st.executeQuery(srcSql)) {
            should = rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            System.out.println(pad(table) + "已有 " + have + "，源侧【超时】");
            return;
        }
        double pct = should <= 0 ? 0 : have * 100.0 / should;
        System.out.println(pad(table) + "批=" + pad(batch) + " 已有 " + pad(String.valueOf(have))
                + " 源应有 " + pad(String.valueOf(should))
                + String.format("%.1f%%", pct)
                + (pct >= 99.9 ? "  ✅ 完整" : "  ❌ 不完整"));
    }

    private static String pad(String s) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < 32) {
            sb.append(' ');
        }
        return sb.toString();
    }
}
