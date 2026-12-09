import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.ResearchQueryService;
import com.ccr.web.cohort.CohortFilter;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/**
 * 只读探针：「表里数据很多，队列检索却只有 8 个患者」的归因。
 *
 * <p><b>为什么不能靠读代码回答：</b>队列的分子分母分别来自
 * {@code dim_stay}、{@code dim_patient} 与派生表，四者由不同 ETL 任务装载。
 * 任何一个任务被跳过，页面就只少一个数，且两边都跑得通。
 * 只有把各层的实际行数并排打出来，才能看出是「筛掉了」还是「压根没装」。
 *
 * <p>全部只读，无 DDL/DML。
 */
public class CohortEightProbe {

    /** A 院 MariaDB 还是 B 院 DM8：命令行第一个参数，默认 B（A 院 VPN 当前不通） */
    private static boolean dm = true;

    public static void main(String[] args) throws Exception {
        dm = args.length == 0 || !"A".equalsIgnoreCase(args[0]);

        DataSourceProperties props = new DataSourceProperties();
        if (dm) {
            String u = DmEnv.dmUrl();
            // 科研库要写权限（readonly:false），但本探针只读，不改任何行
            u = u.contains("schema=")
                    ? u.replaceAll("schema=[^&]*", "schema=zing_ccr_db_prod")
                    : u + (u.contains("?") ? "&" : "?") + "schema=zing_ccr_db_prod";
            props.getResearch().setUrl(u);
            props.getResearch().setUsername(DmEnv.dmUser());
            props.getResearch().setPassword(DmEnv.dmPwd());
        } else {
            props.getResearch().setUrl(DmEnv.myUrl());
            props.getResearch().setUsername(DmEnv.myUser());
            props.getResearch().setPassword(DmEnv.myPwd());
        }
        DataSourceRegistry reg = new DataSourceRegistry(props);
        String db = props.getResearch().getSchemas().getResearch();

        System.out.println("site = " + (dm ? "B/DM8" : "A/MariaDB")
                + "   research schema = " + db + "\n");

        try (Connection c = reg.getResearch().getConnection()) {
            System.out.println("========== 一、各层实际行数 ==========");
            row(c, "dim_stay (全部)", "SELECT COUNT(*) a, COUNT(DISTINCT patient_id) b,"
                    + " COUNT(DISTINCT load_batch) c FROM " + db + ".dim_stay");
            row(c, "dim_stay (del_flag=0)", "SELECT COUNT(*) a, COUNT(DISTINCT patient_id) b,"
                    + " COUNT(DISTINCT load_batch) c FROM " + db + ".dim_stay WHERE del_flag='0'");
            row(c, "dim_stay (del=0 且有入科时间)", "SELECT COUNT(*) a, COUNT(DISTINCT patient_id) b,"
                    + " COUNT(DISTINCT load_batch) c FROM " + db + ".dim_stay"
                    + " WHERE del_flag='0' AND in_depart_time IS NOT NULL");
            row(c, "dim_patient", "SELECT COUNT(*) a, COUNT(DISTINCT id) b,"
                    + " COUNT(DISTINCT load_batch) c FROM " + db + ".dim_patient");
            row(c, "fact_observation", "SELECT COUNT(*) a, COUNT(DISTINCT stay_id) b,"
                    + " COUNT(DISTINCT load_batch) c FROM " + db + ".fact_observation");
            row(c, "fact_lab", "SELECT COUNT(*) a, COUNT(DISTINCT encounter_id) b,"
                    + " COUNT(DISTINCT load_batch) c FROM " + db + ".fact_lab");
            row(c, "derived_sofa", "SELECT COUNT(*) a, COUNT(DISTINCT stay_id) b,"
                    + " COUNT(DISTINCT load_batch) c FROM " + db + ".derived_sofa");

            System.out.println("\n========== 二、dim_stay 按批次分布 ==========");
            dump(c, "SELECT load_batch, COUNT(*) rows_, COUNT(DISTINCT patient_id) pts,"
                    + " SUM(CASE WHEN in_depart_time IS NULL THEN 1 ELSE 0 END) no_in_time,"
                    + " SUM(CASE WHEN del_flag='0' THEN 1 ELSE 0 END) alive"
                    + " FROM " + db + ".dim_stay GROUP BY load_batch ORDER BY load_batch");

            System.out.println("\n========== 三、走线上队列路径（空条件）==========");
            ResearchQueryService svc = new ResearchQueryService(reg, props);
            for (String f : new String[]{"{}", "{\"keyword\":\"\"}"}) {
                Map<String, Object> r = svc.cohort(
                        com.ccr.web.cohort.CohortFilterParser.parse(f), 50, null);
                System.out.println("filter=" + f
                        + " → total=" + r.get("total")
                        + " patientTotal=" + r.get("patientTotal")
                        + " unitTotal=" + r.get("unitTotal")
                        + " unitLabel=" + r.get("unitLabel")
                        + " returned=" + r.get("returned")
                        + " snapshotBatch=" + r.get("snapshotBatch"));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rows = (List<Map<String, Object>>) r.get("rows");
                if (rows != null) {
                    System.out.println("   返回 " + rows.size() + " 行");
                    int n = 0;
                    for (Map<String, Object> x : rows) {
                        if (n++ >= 5) {
                            break;
                        }
                        System.out.println("     " + x.get("patientId") + " | "
                                + x.get("ward") + " | 入 " + x.get("inDepart")
                                + " | 停留 " + x.get("losDays") + " 天");
                    }
                }
                if (r.get("error") != null) {
                    System.out.println("   ERROR: " + r.get("error"));
                }
            }

            System.out.println("\n========== 四、dim_stay 与 dim_patient 的连接命中 ==========");
            row(c, "dim_stay LEFT JOIN dim_patient", "SELECT COUNT(*) a,"
                    + " SUM(CASE WHEN p.id IS NULL THEN 1 ELSE 0 END) b,"
                    + " COUNT(DISTINCT s.patient_id) c"
                    + " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag='0'");
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    /** 三个列固定含义：a=行数 b=去重主体数 c=批次数 */
    private static void row(Connection c, String label, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    System.out.printf("  %-34s rows=%-12s distinct=%-10s batches=%s%n",
                            label, rs.getString("a"), rs.getString("b"), rs.getString("c"));
                }
            }
        } catch (Exception e) {
            System.out.println("  " + label + " → 失败: " + e.getMessage());
        }
    }

    private static void dump(Connection c, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    StringBuilder sb = new StringBuilder("  ");
                    for (int i = 1; i <= n; i++) {
                        sb.append(rs.getString(i)).append("  ");
                    }
                    System.out.println(sb);
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}
