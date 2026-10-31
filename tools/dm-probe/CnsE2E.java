import com.ccr.derived.CnsItemExtractor;
import com.ccr.derived.SofaScore;

import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 神经项取数的端到端验证：真实库的 GCS → 解析 → 最差值 → SOFA 分。
 *
 * <p><b>为什么要在真实库上跑：</b>单测用的是手工构造的用例，
 * 它们和我的理解一致是因为它们就是我写的。真实库里有
 * 373 条空值、3 条越界 16、47 条缺项、几千条插管记录混在一起。
 * 只有把整批跑过一遍，才能确认装配层在真实分布下不会崩、也不会悄悄丢东西。
 *
 * <p>只读。需把 {@code target/classes} 加进 classpath。
 */
public class CnsE2E {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("cns-e2e.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            // 按 (stay_id, 24h 窗口) 分组取 GCS。这里用日期截断做窗口近似，
            // 只需验证装配层在真实数据上的行为，不做最终窗口口径定论。
            Map<String, List<CnsItemExtractor.TimedRaw>> byWindow = new LinkedHashMap<>();
            long rows = 0;

            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT r.patient_id, DATE(r.record_time) AS d, r.record_time, s.score_value "
                         + "FROM zing_icu_db_prod.patient_doc_record r "
                         + "JOIN zing_icu_db_prod.patient_doc_record_score s ON s.doc_record_id=r.id "
                         + "WHERE s.del_flag=0 AND r.doc_code='Z_ICU_GCS' AND r.record_time IS NOT NULL "
                         + "ORDER BY r.patient_id, r.record_time")) {

                while (rs.next()) {
                    rows++;
                    String key = rs.getString(1) + "|" + rs.getString(2);
                    byWindow.computeIfAbsent(key, k -> new ArrayList<>())
                            .add(new CnsItemExtractor.TimedRaw(
                                    rs.getTimestamp(3).toInstant(),
                                    rs.getString(4)));
                }
            }

            out.println("原始 GCS 行数 = " + rows);
            out.println("(stay_id, 日) 窗口数 = " + byWindow.size());
            out.println();

            int present = 0;
            int absent = 0;
            int totalExcludedOutOfRange = 0;
            int totalExcludedNoTotal = 0;
            int intubatedChosen = 0;
            int sedatedChosen = 0;
            Map<Integer, Long> sofaCnsDist = new java.util.TreeMap<>();
            Map<Integer, Long> gcsDist = new java.util.TreeMap<>();

            for (Map.Entry<String, List<CnsItemExtractor.TimedRaw>> e : byWindow.entrySet()) {
                CnsItemExtractor.Result r = CnsItemExtractor.worstInWindow(e.getValue());
                if (r.present()) {
                    present++;
                    sofaCnsDist.merge(r.score(), 1L, Long::sum);
                    gcsDist.merge(r.gcsTotal(), 1L, Long::sum);
                    if (r.intubated()) {
                        intubatedChosen++;
                    }
                    if (r.sedated()) {
                        sedatedChosen++;
                    }
                } else {
                    absent++;
                }
                totalExcludedOutOfRange += r.excludedOutOfRange();
                totalExcludedNoTotal += r.excludedNoTotal();
            }

            out.println("########## 窗口级结果");
            out.println("  有可用神经项 = " + present);
            out.println("  无可用（缺项） = " + absent);
            out.println("  窗口 total 之和 = " + (present + absent) + (present + absent == byWindow.size()
                    ? "  ✅与窗口数一致" : "  ❌与窗口数不符"));
            out.println();
            out.println("########## 被剔除的记录（须进 DQ）");
            out.println("  越界剔除 = " + totalExcludedOutOfRange);
            out.println("  无总分剔除 = " + totalExcludedNoTotal);
            out.println();
            out.println("########## 选中的 GCS 标记");
            out.println("  插管 = " + intubatedChosen);
            out.println("  镇静 = " + sedatedChosen);
            out.println();
            out.println("########## 被选中 GCS 总分分布");
            gcsDist.forEach((k, v) -> out.println(String.format("  %2d : %7d", k, v)));
            out.println();
            out.println("########## SOFA 神经项 0-4 分布");
            sofaCnsDist.forEach((k, v) -> out.println(String.format("  %d : %7d", k, v)));

            // 抽一个完整窗口走一遍 SofaScore 回填，确认接线不崩
            out.println();
            out.println("########## 抽样：完整 SofaScore 回填");
            int shown = 0;
            for (Map.Entry<String, List<CnsItemExtractor.TimedRaw>> e : byWindow.entrySet()) {
                if (shown >= 5) {
                    break;
                }
                CnsItemExtractor.Result r = CnsItemExtractor.worstInWindow(e.getValue());
                List<String> missing = new ArrayList<>(List.of("resp", "coag", "liver", "cardio", "renal", "cns"));
                SofaScore sofa = new SofaScore(null, null, null, null, null, null, missing,
                        "sofa_1996", "first_24h_worst", "none");
                SofaScore filled = sofa.fillCns(r);
                out.println("  窗口 " + e.getKey()
                        + " 点=" + e.getValue().size()
                        + " → cns=" + filled.cns()
                        + " 缺失项=" + filled.missingItems());
                shown++;
            }
        }
        System.out.println("done");
    }
}
