import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：把 {@code fact_medication} 那 28.3 万行隔离的成因逐类掐出来。
 *
 * <p><b>为什么必须归因而不是接受这个数字：</b>对账已经平衡，
 * 15.3% 的隔离率也能解释成「源数据缺陷」。但「能解释」与「解释对了」是两件事：
 * <ul>
 *   <li>若集中在「{@code execute_id} 在 STG 中不存在」，说明源侧
 *       {@code patient_advice_execute_drug.execute_id} 与
 *       {@code patient_advice_execute.id} 根本不在同一域（例如前者存 UUID），
 *       这是<b>结构性问题</b>，需要院方核查，不是我们该静默丢掉的量；</li>
 *   <li>若集中在「{@code start_time} 为空」，那是医嘱没填开始时间，
 *       属于可接受的业务缺失，但数量应该有界；</li>
 *   <li>若集中在「患者不在停留窗内」，可能是我把停留窗口口径写错了，
 *       那会把真实用药误判为无效——这是最危险的一种「看起来正常」。</li>
 * </ul>
 *
 * <p>分别按「STG 侧是否还有这条 execute」直接数，避免依赖日志里可能被
 * 原因种类上限截断的统计。
 *
 * <p>用法：{@code java MedQuarantineProbe <A|B>}
 */
public class MedQuarantineProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");

        try (Connection c = DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            System.out.println("========== " + side + " 院 隔离归因 ==========");

            String drug = DB + ".stg_advice_execute_drug";
            String exec = DB + ".stg_advice_execute";

            System.out.println("  明细总数=" + one(st, "SELECT COUNT(*) FROM " + drug
                    + " WHERE load_batch='" + batch + "'"));

            System.out.println("  [1] execute_id 为空=" + one(st, "SELECT COUNT(*) FROM " + drug
                    + " WHERE load_batch='" + batch + "'"
                    + " AND (src_execute_id IS NULL OR src_execute_id='')"));

            System.out.println("  [2] execute_id 在 stg_advice_execute 不存在=" + one(st,
                    "SELECT COUNT(*) FROM " + drug + " d WHERE d.load_batch='" + batch + "'"
                            + " AND d.src_execute_id IS NOT NULL AND d.src_execute_id<>''"
                            + " AND NOT EXISTS (SELECT 1 FROM " + exec + " e"
                            + " WHERE e.load_batch='" + batch + "'"
                            + " AND e.src_record_id = d.src_execute_id)"));

            System.out.println("  [3] 上级存在但 start_time 为空=" + one(st,
                    "SELECT COUNT(*) FROM " + drug + " d JOIN " + exec + " e"
                            + " ON e.load_batch='" + batch + "'"
                            + " AND e.src_record_id = d.src_execute_id"
                            + " WHERE d.load_batch='" + batch + "' AND e.start_time IS NULL"));

            System.out.println("  [4] patient_id 为 UUID 形态=" + one(st,
                    "SELECT COUNT(*) FROM " + drug + " WHERE load_batch='" + batch + "'"
                            + " AND src_patient_id NOT REGEXP '^[0-9]+$'"));

            System.out.println("  [5] 患者不在 dim_stay（无 ICU 停留）=" + one(st,
                    "SELECT COUNT(*) FROM " + drug + " d WHERE d.load_batch='" + batch + "'"
                            + " AND d.src_patient_id REGEXP '^[0-9]+$'"
                            + " AND NOT EXISTS (SELECT 1 FROM " + DB + ".dim_stay s"
                            + " WHERE s.src_stay_id = d.src_patient_id)"));

            System.out.println("  [6] execute_id 形态分布（数字 vs 非数字）=" + rows(st,
                    "SELECT CASE WHEN src_execute_id REGEXP '^[0-9]+$' THEN 'numeric'"
                            + " ELSE 'other' END AS form, COUNT(*) AS n FROM " + drug
                            + " WHERE load_batch='" + batch + "'"
                            + " GROUP BY form ORDER BY n DESC"));

            System.out.println("  [7] 未命中 execute 的那部分 execute_id 长度分布=" + rows(st,
                    "SELECT LENGTH(src_execute_id) AS len, COUNT(*) AS n FROM " + drug + " d"
                            + " WHERE d.load_batch='" + batch + "'"
                            + " AND NOT EXISTS (SELECT 1 FROM " + exec + " e"
                            + " WHERE e.load_batch='" + batch + "'"
                            + " AND e.src_record_id = d.src_execute_id)"
                            + " GROUP BY len ORDER BY n DESC"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            m = m.replaceAll("\\s+", " ");
            return "ERR " + (m.length() > 80 ? m.substring(0, 80) : m);
        }
    }

    private static String rows(Statement st, String sql) {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            int shown = 0;
            while (rs.next() && shown++ < 15) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append("=");
                    }
                    sb.append(rs.getString(i));
                }
            }
        } catch (Exception e) {
            return "ERR";
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }
}
