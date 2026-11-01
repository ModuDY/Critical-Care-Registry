import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：一张表看清四层各自的行数与该往哪补。
 *
 * <p>用于判断「现在这套系统能做什么」：STG 有数据≠事实层有数据，
 * 事实层有≠派生层算得出。三层要分开报，否则容易把「STG 已抽完」
 * 误读成「功能已可用」。
 */
public class LayerSnapshot {

    private static final String DB = "zing_ccr_db_prod";

    /** 表名 → 说明 */
    private static final String[][] TABLES = {
            {"stg_patient_info", "STG 患者"},
            {"stg_observe_module_item_record", "STG 观测"},
            {"stg_io_module_item_record", "STG 出入量"},
            {"stg_patient_info_lis_item", "STG 检验(LIS)"},
            {"stg_patient_abs_record", "STG 血气"},
            {"stg_doc_record_score", "STG 评分"},
            {"stg_patient_advice", "STG 医嘱"},
            {"stg_patient_tube", "STG 管路"},
            {"dim_patient", "CORE 患者"},
            {"dim_encounter", "CORE 住院"},
            {"dim_stay", "CORE 停留"},
            {"dim_item", "CORE 项目字典"},
            {"fact_observation", "FACT 观测"},
            {"fact_lab", "FACT 检验"},
            {"fact_bloodgas", "FACT 血气"},
            {"fact_score", "FACT 评分"},
            {"fact_input", "FACT 入量"},
            {"fact_output", "FACT 出量"},
            {"derived_sofa", "DERIVED SOFA"},
            {"derived_apache2", "DERIVED APACHE II"},
            {"derived_kdigo", "DERIVED KDIGO"}
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        side("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        side("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
        System.out.println();
        System.out.println("时间: " + new java.util.Date());
    }

    private static void side(String s, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + s + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            for (String[] t : TABLES) {
                st.setQueryTimeout(300);
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t[0])) {
                    long n = rs.next() ? rs.getLong(1) : -1;
                    System.out.printf("  %-34s %-12s %,14d%n", t[0], t[1], n);
                } catch (Exception e) {
                    System.out.printf("  %-34s %-12s %14s%n", t[0], t[1], "缺失");
                }
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + e.getMessage());
        }
    }
}
