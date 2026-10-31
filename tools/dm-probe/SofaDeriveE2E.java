import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * SOFA 派生层真机端到端：事实层 → derived_sofa。
 *
 * <p>只有真机能验证三件事：
 * <ol>
 *   <li>{@code fact_score} 用 {@code score_code} 而非 {@code item_id} 的关联是否正确；</li>
 *   <li>{@code fact_lab} 无 {@code stay_id}，按 (patient, check_time) 推导归属是否落对；</li>
 *   <li>血气 PaO2/FiO2 是否真的配对到同一次检测（同 stay 同 item_time）。</li>
 * </ol>
 */
public class SofaDeriveE2E {

    private static final String BATCH = "e2e-sofa-20261101";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("sofa-derive-e2e.txt"), StandardCharsets.UTF_8)) {

            com.ccr.derived.DerivedSofaLoader loader = new com.ccr.derived.DerivedSofaLoader(
                    () -> new org.springframework.jdbc.datasource.DriverManagerDataSource(
                            DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                    "zing_ccr_db_prod");

            com.ccr.etl.Reconciliation rec = loader.load(BATCH);

            out.println("########## 对账");
            out.println("  停留数 = " + rec.sourceValidCount());
            out.println("  入仓 = " + rec.loadedCount());
            out.println("  平衡 = " + rec.balanced() + "  （" + rec.describeImbalance() + "）");
            rec.reasons().forEach(r -> out.println("  " + r));

            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                out.println();
                out.println("########## 分项覆盖（有多少行真的算出了该项）");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT COUNT(*) AS n,"
                             + " SUM(CASE WHEN resp_score IS NOT NULL THEN 1 ELSE 0 END) AS resp,"
                             + " SUM(CASE WHEN coag_score IS NOT NULL THEN 1 ELSE 0 END) AS coag,"
                             + " SUM(CASE WHEN liver_score IS NOT NULL THEN 1 ELSE 0 END) AS liver,"
                             + " SUM(CASE WHEN cardio_score IS NOT NULL THEN 1 ELSE 0 END) AS cardio,"
                             + " SUM(CASE WHEN cns_score IS NOT NULL THEN 1 ELSE 0 END) AS cns,"
                             + " SUM(CASE WHEN renal_score IS NOT NULL THEN 1 ELSE 0 END) AS renal"
                             + " FROM zing_ccr_db_prod.derived_sofa")) {
                    if (rs.next()) {
                        out.println("  总行数=" + rs.getLong("n")
                                + "  resp=" + rs.getLong("resp")
                                + "  coag=" + rs.getLong("coag")
                                + "  liver=" + rs.getLong("liver")
                                + "  cardio=" + rs.getLong("cardio")
                                + "  cns=" + rs.getLong("cns")
                                + "  renal=" + rs.getLong("renal"));
                    }
                }

                out.println();
                out.println("########## 缺项分布（missing_item_count）");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT missing_item_count, COUNT(*) AS n"
                             + " FROM zing_ccr_db_prod.derived_sofa"
                             + " GROUP BY missing_item_count ORDER BY missing_item_count")) {
                    while (rs.next()) {
                        out.println("  " + rs.getInt(1) + " 项缺失 → " + rs.getLong(2) + " 个停留");
                    }
                }

                out.println();
                out.println("########## 神经项抽样（GCS 是否真被解析成 0-4 分）");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT cns_score, cns_data, COUNT(*) AS n"
                             + " FROM zing_ccr_db_prod.derived_sofa"
                             + " WHERE cns_score IS NOT NULL"
                             + " GROUP BY cns_score, cns_data ORDER BY n DESC LIMIT 8")) {
                    while (rs.next()) {
                        out.println("  cns=" + rs.getInt(1) + "  " + rs.getString(2)
                                + "  → " + rs.getLong(3) + " 行");
                    }
                }

                out.println();
                out.println("########## 呼吸项抽样（PaO2/FiO2 配对）");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT resp_score, resp_data, COUNT(*) AS n"
                             + " FROM zing_ccr_db_prod.derived_sofa"
                             + " WHERE resp_score IS NOT NULL"
                             + " GROUP BY resp_score, resp_data ORDER BY n DESC LIMIT 8")) {
                    while (rs.next()) {
                        out.println("  resp=" + rs.getInt(1) + "  " + rs.getString(2)
                                + "  → " + rs.getLong(3) + " 行");
                    }
                }

                out.println();
                out.println("########## 总分范围（须 ≤ 已知项之和）");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT MIN(sofa_total), MAX(sofa_total),"
                             + " SUM(CASE WHEN sofa_total > 24 THEN 1 ELSE 0 END) AS 越界"
                             + " FROM zing_ccr_db_prod.derived_sofa")) {
                    if (rs.next()) {
                        out.println("  min=" + rs.getInt(1) + " max=" + rs.getInt(2)
                                + " 越界=" + rs.getLong(3));
                    }
                }
            }
        }
        System.out.println("done");
    }
}
