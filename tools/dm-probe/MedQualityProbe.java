import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code fact_medication} 入库后的质量画像。
 *
 * <p><b>为什么要专门查一遍：</b>对账「1847467 = 1563413 + 720 + 283334」平衡了，
 * 但平衡只说明数字凑得上，不说明凑得对。283,334 行被隔离（15.3%）远超预期，
 * 必须知道它们具体卡在哪个判据上：
 * 若集中在「上级 execute 不存在」，那这批行的 {@code execute_id} 很可能
 * 是 UUID 形态（而 {@code stg_advice_execute.src_record_id} 是雪花数字），
 * 属源侧结构断裂，需院方核查；若分散在别处，则是我们判据过严。
 *
 * <p>同时查四件事：
 * <ol>
 *   <li>{@code item_id} 填充率（字典已同步，重跑后应显著提高）；</li>
 *   <li>{@code speed_derivable='n'} 的占比（溶媒量缺失导致无法折算）；</li>
 *   <li>{@code execute_time} 越界（实测出现 2027-08-09，属源侧录入错误）；</li>
 *   <li>{@code drug_code} 命中字典的行级占比。</li>
 * </ol>
 *
 * <p>用法：{@code java MedQualityProbe <A|B>}
 */
public class MedQualityProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");

        try (Connection c = DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            System.out.println("========== " + side + " 院 fact_medication 质量 ==========");

            System.out.println("  总行数=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".fact_medication"));
            System.out.println("  涉及停留数=" + one(st, "SELECT COUNT(DISTINCT stay_id) FROM " + DB
                    + ".fact_medication"));
            System.out.println("  涉及患者数=" + one(st, "SELECT COUNT(DISTINCT patient_id) FROM "
                    + DB + ".fact_medication"));

            System.out.println("  item_id 非空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".fact_medication WHERE item_id IS NOT NULL"));
            System.out.println("  drug_code 非空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".fact_medication WHERE drug_code IS NOT NULL AND drug_code <> ''"));
            System.out.println("  drug_dose 非空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".fact_medication WHERE drug_dose IS NOT NULL"));
            System.out.println("  speed 非空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".fact_medication WHERE speed IS NOT NULL"));
            System.out.println("  speed_derivable 分布=" + rows(st,
                    "SELECT COALESCE(speed_derivable, '(null)') AS d, COUNT(*) AS n FROM " + DB
                            + ".fact_medication GROUP BY speed_derivable ORDER BY n DESC"));
            System.out.println("  speed_unit 分布=" + rows(st,
                    "SELECT COALESCE(speed_unit, '(null)') AS u, COUNT(*) AS n FROM " + DB
                            + ".fact_medication GROUP BY speed_unit ORDER BY n DESC"));
            System.out.println("  group_id 非空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".fact_medication WHERE group_id IS NOT NULL AND group_id <> ''"));

            System.out.println("  execute_time 越界（>2038）= " + one(st,
                    "SELECT COUNT(*) FROM " + DB + ".fact_medication"
                            + " WHERE execute_time > '2038-01-19 03:14:07'"));
            System.out.println("  execute_time 在 2027 之后 =" + one(st,
                    "SELECT COUNT(*) FROM " + DB + ".fact_medication"
                            + " WHERE execute_time > '2027-01-01 00:00:00'"));
            System.out.println("  execute_time 范围=" + rows(st,
                    "SELECT CAST(MIN(execute_time) AS CHAR(30)) AS mn,"
                            + " CAST(MAX(execute_time) AS CHAR(30)) AS mx FROM " + DB
                            + ".fact_medication"));

            System.out.println("  每条 execute 明细数分布（前 8 档）=" + rows(st,
                    "SELECT cnt, COUNT(*) AS execs FROM (SELECT execute_id, COUNT(*) AS cnt"
                            + " FROM " + DB + ".fact_medication GROUP BY execute_id) t"
                            + " ORDER BY cnt LIMIT 8"));

            System.out.println("  停留内时点是否落在窗内（抽查：有停留的时点越界数）=" + one(st,
                    "SELECT COUNT(*) FROM " + DB + ".fact_medication f"
                            + " JOIN " + DB + ".dim_stay s ON s.id = f.stay_id"
                            + " WHERE f.execute_time < s.in_depart_time"
                            + " OR (s.out_depart_time IS NOT NULL"
                            + " AND f.execute_time > s.out_depart_time)"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            m = m.replaceAll("\\s+", " ");
            return "ERR " + (m.length() > 90 ? m.substring(0, 90) : m);
        }
    }

    private static String rows(Statement st, String sql) {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            int shown = 0;
            while (rs.next() && shown++ < 20) {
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
            return "ERR " + (e.getMessage() == null ? "" : e.getMessage().replaceAll("\\s+", " ")
                    .substring(0, Math.min(80, e.getMessage().length())));
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }
}
