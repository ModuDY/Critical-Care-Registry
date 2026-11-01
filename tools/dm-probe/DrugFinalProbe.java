import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：落 {@code fact_medication} 前最后一批数据质量事实。
 *
 * <p>要回答四个问题，每一个都直接决定映射器的分支：
 * <ol>
 *   <li>drug × execute 有效关联后的行数（事实表的「源」）；</li>
 *   <li>其中 {@code start_time} 为空的占比——医嘱没有开始时间就无法给出
 *       临床时点，必须隔离而不是拿 {@code create_time} 顶替
 *       （{@code create_time} 是入库时间，用它会让「给药时点」整体偏移）；</li>
 *   <li>{@code drug_now_speed} 是否可解析为数值，以及单位分布
 *       （单位混杂会把 ml/h 与 μg/kg/min 混为一谈）；</li>
 *   <li>{@code patient_id} 的形态分布：数字与 UUID 混存时，UUID 那批
 *       无法归属停留，必须单独计数。</li>
 * </ol>
 *
 * <p>用法：{@code java DrugFinalProbe <A|B>}
 */
public class DrugFinalProbe {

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
            System.out.println("========== " + side + " 院 fact_medication 落库前置 ==========");

            // 前提：drug 明细必须先搬进 STG；这里直接查源侧（源侧本批尚无数据时用全量）
            String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";
            String join = " FROM " + src + ".patient_advice_execute_drug d"
                    + " JOIN " + src + ".patient_advice_execute e"
                    + " ON e.id = d.execute_id AND e.del_flag = 0"
                    + " WHERE d.del_flag = 0";

            System.out.println("  [1] drug×execute 有效关联行数=" + one(st, "SELECT COUNT(*)" + join));

            System.out.println("  [2] 其中 start_time 为空=" + one(st,
                    "SELECT COUNT(*)" + join + " AND e.start_time IS NULL"));

            System.out.println("  [3] drug_now_speed 为空=" + one(st,
                    "SELECT COUNT(*)" + join + " AND e.drug_now_speed IS NULL"));

            System.out.println("  [3b] speed 非数值样本=" + rows(st,
                    "SELECT e.drug_now_speed, COUNT(*) AS n" + join
                            + " AND e.drug_now_speed IS NOT NULL"
                            + (mysql ? " AND e.drug_now_speed NOT REGEXP '^[0-9]+(\\\\.)?[0-9]*$'"
                                     : " AND e.drug_now_speed LIKE '%-%'")
                            + " GROUP BY e.drug_now_speed ORDER BY n DESC"));

            System.out.println("  [3c] speed 单位分布=" + rows(st,
                    "SELECT COALESCE(e.drug_speed_unit,'(null)') AS u, COUNT(*) AS n" + join
                            + " GROUP BY e.drug_speed_unit ORDER BY n DESC"));

            System.out.println("  [4] patient_id 数字形态=" + one(st,
                    "SELECT COUNT(*)" + join + " AND d.patient_id REGEXP '^[0-9]+$'"));

            System.out.println("  [4b] patient_id 非数字形态样本=" + rows(st,
                    "SELECT d.patient_id, COUNT(*) AS n" + join
                            + " AND d.patient_id NOT REGEXP '^[0-9]+$'"
                            + " GROUP BY d.patient_id ORDER BY n DESC LIMIT 3"));

            System.out.println("  [5] patient_id 与 execute 的 patient_id 是否一致=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute_drug d"
                            + " JOIN " + src + ".patient_advice_execute e"
                            + " ON e.id = d.execute_id AND e.del_flag = 0"
                            + " WHERE d.del_flag = 0 AND d.patient_id <> e.patient_id"));

            System.out.println("  [6] STG 侧本批 drug 行数（尚未建表时为空）=");
            for (String t : new String[]{"stg_advice_execute_drug", "stg_advice_execute"}) {
                System.out.println("      " + t + "=" + one(st, "SELECT COUNT(*) FROM " + DB
                        + "." + t + " WHERE load_batch='" + batch + "'"));
            }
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
            while (rs.next() && shown++ < 25) {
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
            return "ERR " + (e.getMessage() == null ? "" : e.getMessage().substring(0,
                    Math.min(60, e.getMessage().length())));
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }
}
