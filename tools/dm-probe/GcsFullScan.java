import com.ccr.derived.GcsCode;
import com.ccr.derived.ScoreValueParser;

import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * 用真实数据全量回归 GCS 解析器。
 *
 * <p><b>为什么单测不够：</b>71 个单测只能证明「我想到的形态都被正确处理」，
 * 不能证明「我没见到的形态也能被正确归类」。解析器在 22.9 万条真实数据上的
 * 实际命中率、以及有多少落进 UNKNOWN，只有全量扫一遍才知道。
 *
 * <p><b>判据：UNKNOWN 应当为 0。</b>若出现 UNKNOWN，说明归纳的形态分类有缺口——
 * 那不是我漏想了一种写法，而是源库存在我完全没建模的形态，必须回去补
 * {@link ScoreValueParser} 与 {@code ScoreParseStatus}，不能让它悄悄落进"无法归类"。
 *
 * <p>只读。运行时需把 {@code target/classes} 加进 classpath。
 */
public class GcsFullScan {

    /** 模拟调用方按 doc_code 分派后应得到的归类结果 */
    static String classify(String raw) {
        if (raw == null || raw.isBlank()) {
            return "EMPTY";
        }
        String s = raw.trim();

        GcsCode code = ScoreValueParser.parseGcs(s);
        if (code != null) {
            // 缺项归 CODED_PARTIAL，与全或缺项的口径保持一致
            return code.partial() ? "CODED_PARTIAL" : "CODED";
        }

        Integer n = ScoreValueParser.parsePlainInt(s);
        if (n != null) {
            return ScoreValueParser.isGcsTotalInRange(n) ? "NUMERIC" : "OUT_OF_RANGE";
        }

        // 含 E/V/M 字母却解析不了的，才是真语法错误（如 EundefinedMundefined）
        boolean looksCoded = s.chars().anyMatch(ch -> ch == 'E' || ch == 'V' || ch == 'M');
        if (looksCoded) {
            return "MALFORMED";
        }

        // 无字母的纯文本（镇静、无法评估等）
        return "TEXT";
    }

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("gcs-fullscan.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            Map<String, long[]> byStatus = new TreeMap<>();
            Map<String, Long> unknownSamples = new TreeMap<>();
            Map<String, Long> outOfRangeSamples = new TreeMap<>();
            Map<String, Long> malformedSamples = new TreeMap<>();
            Map<String, Long> partialSamples = new TreeMap<>();
            Map<Integer, Long> gcsTotalDist = new TreeMap<>();

            long total = 0;

            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT s.score_value FROM zing_icu_db_prod.patient_doc_record r "
                         + "JOIN zing_icu_db_prod.patient_doc_record_score s ON s.doc_record_id=r.id "
                         + "WHERE s.del_flag=0 AND r.doc_code='Z_ICU_GCS'")) {

                while (rs.next()) {
                    String raw = rs.getString(1);
                    total++;
                    String status = classify(raw);
                    byStatus.computeIfAbsent(status, k -> new long[1])[0]++;

                    switch (status) {
                        case "UNKNOWN" -> unknownSamples.merge(String.valueOf(raw), 1L, Long::sum);
                        case "OUT_OF_RANGE" -> outOfRangeSamples.merge(String.valueOf(raw), 1L, Long::sum);
                        case "MALFORMED" -> malformedSamples.merge(String.valueOf(raw), 1L, Long::sum);
                        case "CODED_PARTIAL" -> partialSamples.merge(String.valueOf(raw), 1L, Long::sum);
                        default -> { }
                    }

                    Integer t = ScoreValueParser.gcsTotal(raw);
                    if (t != null) {
                        gcsTotalDist.merge(t, 1L, Long::sum);
                    }
                }
            }

            out.println("总记录数 = " + total);
            out.println();
            out.println("########## 归类分布");
            long sum = 0;
            for (Map.Entry<String, long[]> e : byStatus.entrySet()) {
                long n = e.getValue()[0];
                sum += n;
                out.println(String.format("  %-16s %8d  %6.3f%%", e.getKey(), n, n * 100.0 / total));
            }
            out.println("  合计核对 = " + sum + (sum == total ? "  ✅与总数一致" : "  ❌与总数不符"));

            out.println();
            out.println("########## GCS 总分分布（应全部落在 3-15，若出现 16 需 DQ 打标）");
            for (Map.Entry<Integer, Long> e : gcsTotalDist.entrySet()) {
                String flag = ScoreValueParser.isGcsTotalInRange(e.getKey()) ? "" : "   <<< 越界";
                out.println(String.format("  %2d : %6d%s", e.getKey(), e.getValue(), flag));
            }

            dump(out, "UNKNOWN（应为 0，非 0 即分类有缺口）", unknownSamples);
            dump(out, "OUT_OF_RANGE", outOfRangeSamples);
            dump(out, "MALFORMED", malformedSamples);
            dump(out, "CODED_PARTIAL", partialSamples);
        }
        System.out.println("done");
    }

    static void dump(PrintWriter out, String title, Map<String, Long> samples) {
        out.println();
        out.println("########## " + title + " 共 " + samples.size() + " 种");
        samples.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(20)
                .forEach(e -> out.println("  [" + e.getKey() + "]  n=" + e.getValue()));
        if (samples.isEmpty()) {
            out.println("  （无）");
        }
    }
}
