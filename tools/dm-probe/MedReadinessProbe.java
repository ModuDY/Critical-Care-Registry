import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看用药事实的源就绪情况。
 *
 * <p><b>为什么先探：</b>{@code fact_medication} 是唯一一张需要<b>两表拼接</b>的事实表——
 * {@code stg_advice_execute_drug}（药品明细）提供剂量与药品编码，
 * {@code stg_advice_execute}（医嘱执行）提供执行时点与患者归属。
 * 任一表为空、或两表的关联键对不上，装载都会产 0 行而<b>不报错</b>，
 * 从对账上看就是「源 0 = 入仓 0，通过」。
 */
public class MedReadinessProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void show(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            System.out.printf("  stg_advice_execute_drug = %,d%n", count(st,
                    "stg_advice_execute_drug"));
            System.out.printf("  stg_advice_execute      = %,d%n", count(st,
                    "stg_advice_execute"));
            System.out.printf("  fact_medication         = %,d%n", count(st,
                    "fact_medication"));

            System.out.println("  -- drug 表批号分布 --");
            dist(st, "stg_advice_execute_drug");
            System.out.println("  -- execute 表批号分布 --");
            dist(st, "stg_advice_execute");

            // 关联键能否对上：drug.src_execute_id → execute.src_record_id
            // （装载器实际用的就是这一对，见 FactMedicationLoader.readExecutes）
            System.out.print("  -- drug→execute 关联命中数 -- ");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM " + DB + ".stg_advice_execute_drug d"
                            + " JOIN " + DB + ".stg_advice_execute e"
                            + " ON e.src_record_id = d.src_execute_id")) {
                System.out.println(rs.next() ? String.format("%,d", rs.getLong(1)) : "?");
            } catch (Exception e) {
                System.out.println("失败: " + first(e.getMessage()));
            }
        } catch (Exception e) {
            System.out.println("  失败: " + first(e.getMessage()));
        }
    }

    private static long count(Statement st, String table) {
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static void dist(Statement st, String table) {
        try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) AS n FROM " + DB + "."
                + table + " GROUP BY load_batch ORDER BY COUNT(*) DESC")) {
            while (rs.next()) {
                System.out.printf("     %-30s %,10d%n", String.valueOf(rs.getString(1)),
                        rs.getLong(2));
            }
        } catch (Exception e) {
            System.out.println("     ERR " + first(e.getMessage()));
        }
    }

    private static String first(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}
