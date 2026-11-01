import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对两侧 STG 表的「正式批次数据是否完整」。
 *
 * <p><b>为什么需要这一步：</b>库里的 STG 数据来自多轮探针与试跑，批次号混杂
 * （{@code 20261031} / {@code 20261101} / {@code prod-20261101}）。
 * 下游事实层按 {@code load_batch} 取数，若某张表只有部分批次，
 * 事实层会「对账平衡」但分母偏小——因为它根本不知道还有别的批次。
 *
 * <p>这里把「每张 STG 表的总行数」与「源表应有行数」并排，
 * 只发 SELECT。源侧行数需要 JOIN 的表用同样的 JOIN 条件算。
 */
public class StgCompletenessProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("side,table,stgRows,srcRows,gap");
        check("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        check("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void check(String side, String url, String user, String pwd, boolean mysql) {
        String src = "zing_icu_db_prod";
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {

            row(System.out, side, st, "stg_observe_module_item_record",
                    "SELECT COUNT(*) FROM " + src + ".patient_observe_module_item_record"
                            + " WHERE del_flag = 0");
            row(System.out, side, st, "stg_measure_module_item_record",
                    "SELECT COUNT(*) FROM " + src + ".patient_measure_module_item_record"
                            + " WHERE del_flag = 0");
            row(System.out, side, st, "stg_crrt_module_item_record",
                    "SELECT COUNT(*) FROM " + src + ".patient_crrt_module_item_record"
                            + " WHERE del_flag = 0");
            row(System.out, side, st, "stg_ecmo_module_item_record",
                    "SELECT COUNT(*) FROM " + src + ".patient_ecmo_module_item_record"
                            + " WHERE del_flag = 0");
            row(System.out, side, st, "stg_patient_info",
                    "SELECT COUNT(*) FROM " + src + ".patient_info WHERE del_flag = 0");
            row(System.out, side, st, "stg_tube_record",
                    "SELECT COUNT(*) FROM " + src + ".patient_tube_record WHERE del_flag = 0");
            row(System.out, side, st, "stg_advice_execute",
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute WHERE del_flag = 0");
            row(System.out, side, st, "stg_abs_record_item",
                    "SELECT COUNT(*) FROM " + src + ".patient_abs_record_item s"
                            + " JOIN (SELECT record_no FROM " + src + ".patient_abs_record"
                            + "       WHERE del_flag = 0 GROUP BY record_no) p"
                            + "   ON p.record_no = s.record_id WHERE s.del_flag = 0");
            row(System.out, side, st, "stg_doc_record_score",
                    "SELECT COUNT(*) FROM " + src + ".patient_doc_record_score s"
                            + " JOIN " + src + ".patient_doc_record d"
                            + "   ON d.id = s.doc_record_id AND d.del_flag = 0"
                            + " WHERE s.del_flag = 0");
        } catch (Exception e) {
            System.out.println(side + ",【连接失败】," + one(e));
        }
    }

    private static void row(java.io.PrintStream out, String side, Statement st,
                            String table, String srcSql) {
        long stg;
        long src;
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table)) {
            stg = rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            out.println(side + "," + table + ",ERR," + one(e));
            return;
        }
        try (ResultSet rs = st.executeQuery(srcSql)) {
            src = rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            out.println(side + "," + table + "," + stg + ",ERR," + one(e));
            return;
        }
        long gap = src - stg;
        out.println(side + "," + table + "," + stg + "," + src + ","
                + (gap == 0 ? "0" : (gap > 0 ? "缺 " + gap : "多 " + (-gap))));
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("[\\s,]+", " ").trim();
        return s.length() > 60 ? s.substring(0, 60) : s;
    }
}
