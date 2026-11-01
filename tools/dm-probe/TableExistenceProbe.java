import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对部署脚本里定义的表在两侧真库里是否都已存在。
 *
 * <p><b>为什么需要这一步：</b>DDL 脚本是否执行过，不能靠「装载报错」来发现——
 * 装载器对缺表的处理各不相同：有的直接抛错（`Table doesn't exist`），
 * 有的被 catch 成「源批次为空」而静默跳过。后者会让某个通道一直产 0 行，
 * 看起来像「源库没数据」，实际是表没建。
 *
 * <p>本探针把脚本里声明的表名逐个拿去做一次 {@code SELECT 1 ... WHERE 1=0}，
 * 存在的和不存在的分开列出，交付前一眼能看出遗漏。
 */
public class TableExistenceProbe {

    private static final String DB = "zing_ccr_db_prod";

    /** 脚本里声明的全部表（按 00x 编号顺序） */
    private static final String[] TABLES = {
            // 002_p1_identity
            "map_patient", "map_encounter", "map_stay",
            // 003_etl_queue
            "job_etl_task",
            // 004_p1_dims
            "dim_patient", "dim_encounter", "dim_stay", "dim_item",
            // 005_p2_facts
            "fact_observation", "fact_lab", "fact_bloodgas", "fact_score",
            "fact_input", "fact_output", "fact_medication",
            // 006_p3_derived
            "derived_sofa", "derived_kdigo", "derived_apache2",
            // 007_stg_events
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record",
            // 008_stg_pipeline_lab
            "stg_crrt_module_item_record", "stg_ecmo_module_item_record",
            "stg_abs_record_item", "stg_patient_info_lis_item",
            // 009_stg_advice_tube_patient
            "stg_patient_info", "stg_advice_execute", "stg_tube_record",
            "stg_advice_execute_drug",
            // 010_stg_score
            "stg_doc_record_score"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        check("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        check("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void check(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            java.util.List<String> missing = new java.util.ArrayList<>();
            for (String t : TABLES) {
                boolean exists;
                try (ResultSet rs = st.executeQuery(
                        "SELECT 1 FROM " + DB + "." + t + " WHERE 1=0")) {
                    exists = true;
                } catch (Exception e) {
                    exists = false;
                }
                if (!exists) {
                    missing.add(t);
                }
            }
            System.out.println("  声明 " + TABLES.length + " 张，存在 "
                    + (TABLES.length - missing.size()) + " 张");
            if (missing.isEmpty()) {
                System.out.println("  ✅ 无缺失");
            } else {
                System.out.println("  ❌ 缺失：" + String.join("、", missing));
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + e.getMessage());
        }
    }
}
