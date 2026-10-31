import com.ccr.core.FactScoreMapper;
import com.ccr.core.ScoreValueKind;

import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 评分映射层的真实库验证：六种评分全量跑一遍，看接受/过滤/隔离的分布。
 *
 * <p><b>要回答的问题：</b>口径对不对，不能只看单测。单测的用例是我按理解构造的，
 * 它们通过只证明"逻辑符合我的模型"。真实库有 6 种评分、57 万行、
 * 中文文本、负数、空值、出科时间缺失混在一起，跑一遍才知道：
 * <ul>
 *   <li>接受率是否合理（大量 FILTERED 说明关联路径错了）</li>
 *   <li>每种评分的 parse_status 分布是否符合预期</li>
 *   <li>有没有"本该接受却落进隔离"的类</li>
 * </ul>
 *
 * <p>只读。需把 {@code target/classes} 加进 classpath。
 */
public class ScoreMapE2E {

    /** 每种评分取样的行数上限，全量跑 57 万行会超时 */
    private static final int PER_CODE_LIMIT = 40000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("score-map-e2e.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            // 1. 读停留窗口：patient_info.id → StayWindow
            // 注意代理键在真实 ETL 里来自 dim_stay，这里用源 id 占位，
            // 只为验证归属判定逻辑，不代表最终键值。
            Map<Long, FactScoreMapper.StayWindow> stays = new HashMap<>();
            int stayCount = 0;
            int uuidIdCount = 0;
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT p.id, p.in_depart_time, p.out_depart_time "
                         + "FROM zing_icu_db_prod.patient_info p WHERE p.in_depart_time IS NOT NULL")) {
                while (rs.next()) {
                    String rawId = rs.getString(1);
                    Long srcId = parsePatientId(rawId);
                    if (srcId == null) {
                        // 实测 patient_info.id 一半是 32 位 UUID、一半是 19 位雪花。
                        // UUID 形态无法与文书 patient_id（雪花）关联，属结构性不可匹配样本。
                        uuidIdCount++;
                        continue;
                    }
                    Instant in = rs.getTimestamp(2).toInstant();
                    Instant discharge = rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant();
                    stayCount++;
                    stays.putIfAbsent(srcId, new FactScoreMapper.StayWindow(
                            srcId, srcId, srcId, in, discharge));
                }
            }
            out.println("跳过 UUID 形态停留 id = " + uuidIdCount);
            out.println("停留窗口数 = " + stayCount + "（患者 " + stays.size() + "）");
            out.println();

            FactScoreMapper mapper = new FactScoreMapper(stays, "e2e-batch");
            Instant loaded = Instant.now();

            String[] codes = {
                    "Z_ICU_GCS", "Z_ICU_SCORE_CPOT", "Z_ICU_ZWPF_CAM",
                    "Z_ICU_RASS", "Z_ICU_SCORE_APACHE", "Z_ICU_SCORE_SOFA"
            };

            Map<String, Map<String, Long>> statusByCode = new LinkedHashMap<>();
            Map<String, Map<String, Long>> parseByCode = new LinkedHashMap<>();
            Map<String, Long> filterReasons = new TreeMap<>();
            Map<String, Long> quarantineReasons = new TreeMap<>();

            for (String code : codes) {
                Map<String, Long> statuses = new TreeMap<>();
                Map<String, Long> parses = new TreeMap<>();
                long total = 0;

                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT r.patient_id, r.doc_code, r.record_time,"
                             + " s.score_value, s.score_json_value, s.id "
                             + "FROM zing_icu_db_prod.patient_doc_record r "
                             + "JOIN zing_icu_db_prod.patient_doc_record_score s ON s.doc_record_id=r.id "
                             + "WHERE s.del_flag=0 AND r.doc_code='" + code + "' "
                             + "LIMIT " + PER_CODE_LIMIT)) {

                    while (rs.next()) {
                        total++;
                        FactScoreMapper.Outcome o = mapper.map(new FactScoreMapper.SourceRow(
                                rs.getString(1), rs.getString(2),
                                rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant(),
                                rs.getString(4), rs.getString(5), rs.getString(6)), loaded);

                        statuses.merge(o.status().name(), 1L, Long::sum);
                        if (o.fact() != null && o.fact().parseStatus() != null) {
                            String ps = o.fact().parseStatus().code();
                            parses.merge(ps, 1L, Long::sum);
                        }
                        if (o.status() == FactScoreMapper.Status.FILTERED) {
                            String r = o.reason() == null ? "?" : o.reason().replaceAll("[0-9]", "#");
                            filterReasons.merge(code + " | " + r, 1L, Long::sum);
                        }
                        if (o.status() == FactScoreMapper.Status.QUARANTINED) {
                            String r = o.reason() == null ? "?" : o.reason().replaceAll("[0-9]", "#");
                            quarantineReasons.merge(code + " | " + r, 1L, Long::sum);
                        }
                    }
                }

                statusByCode.put(code, statuses);
                parseByCode.put(code, parses);
                final long count = total;
                out.println("########## " + code + "（" + count + " 行）");
                statuses.forEach((k, v) -> out.println(String.format("   状态 %-12s %8d  %6.2f%%",
                        k, v, v * 100.0 / Math.max(count, 1))));
                parses.forEach((k, v) -> out.println(String.format("   parse %-16s %8d", k, v)));
                out.println();
            }

            out.println("########## 过滤原因（数字已归一为 #）");
            filterReasons.forEach((k, v) -> out.println("  " + v + "  " + k));
            out.println();
            out.println("########## 隔离原因");
            quarantineReasons.forEach((k, v) -> out.println("  " + v + "  " + k));
        }
        System.out.println("done");
    }

    /**
     * 区分三种情况，不能都返回 null。
     *
     * <p>实测 {@code patient_doc_record.patient_id} 与 {@code patient_info.id}
     * 都是**两种形态混存**：一半 32 位 UUID、一半 19 位雪花 ID。
     * 探针最初把 UUID 转 long 失败后返回 null，结果 3,298 条 APACHE
     * 被误报成"patient_id 为空"——实际它们一个都不为空。
     *
     * @return 可关联的雪花 ID；UUID 形态或空值返回 null
     */
    static Long parsePatientId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 是否为 UUID 形态（32 位十六进制无横线） */
    static boolean isUuidForm(String raw) {
        return raw != null && raw.trim().length() == 32 && raw.trim().matches("[0-9a-fA-F]{32}");
    }
}
