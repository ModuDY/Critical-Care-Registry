import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：对比 STG 与 FACT 的行数，判断装载是「跑了没跑完」还是「STG 本身就没抽全」。
 *
 * <p><b>为什么必须分开看这两层：</b>{@code fact_observation} 只有 167 万行，
 * 而文档里记的源是 1,812 万行。若 STG 也只有 167 万，那是<b>抽取</b>没跑完；
 * 若 STG 有 1,812 万而 FACT 只 167 万，那是<b>装载</b>中断。
 * 两者的补救动作不同——前者要重跑抽取，后者重跑装载即可，而装载器开头会
 * 按批号整批删除，所以「续跑」实际是「从头再跑一遍」。
 */
public class StgFactGapProbe {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[][] PAIRS = {
            {"stg_observe_module_item_record", "fact_observation"},
            {"stg_patient_info_lis_item", "fact_lab"},
            {"stg_bloodgas_record", "fact_bloodgas"},
            {"stg_score_record", "fact_score"},
            {"stg_io_record", "fact_io"},
            {"stg_output_record", "fact_output"},
            {"stg_input_record", "fact_input"}
    };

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
            for (String[] p : PAIRS) {
                long stg = count(st, p[0]);
                long fact = count(st, p[1]);
                System.out.printf("  %-34s STG %,12d   FACT %,12d   %s%n",
                        p[0], stg, fact, stg < 0 || fact < 0 ? "（缺表）"
                                : (fact == 0 ? "装载未开始"
                                : String.format("装载 %.1f%%", fact * 100.0 / Math.max(stg, 1))));
            }
            System.out.println("  -- stg_observe_module_item_record 的批号分布 --");
            batchDist(st, "stg_observe_module_item_record");
            System.out.println("  -- fact_observation 的批号分布 --");
            batchDist(st, "fact_observation");
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }

    private static long count(Statement st, String table) {
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static void batchDist(Statement st, String table) {
        try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) AS n FROM " + DB + "."
                + table + " GROUP BY load_batch ORDER BY COUNT(*) DESC")) {
            while (rs.next()) {
                System.out.printf("     %-34s %,12d%n", String.valueOf(rs.getString(1)),
                        rs.getLong(2));
            }
        } catch (Exception e) {
            System.out.println("     ERR " + e.getMessage());
        }
    }
}
