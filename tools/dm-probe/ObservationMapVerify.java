import com.ccr.core.FactObservationMapper;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;

/**
 * 观测映射的真机校验：直接用已落库的 STG 全量批次跑映射，<b>只读不写事实表</b>。
 *
 * <p><b>为什么不跑完整 Loader：</b>STG 表正被并行任务全量装载（{@code full-20261101}，
 * 185 万行仍在增长），此时写事实表会与它争抢同一批行的锁，且我的探针批次会混进
 * 「全量批次」的口径里。这里改为：读 STG → 跑 {@link FactObservationMapper#map} →
 * 统计三态与原因，完全不写任何表。
 *
 * <p>这样既能验证「归属 / 白名单 / source_type / 非数值值保留」四条关键逻辑，
 * 又不污染并行任务的进度。
 */
public class ObservationMapVerify {

    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "full-20261101";
    /** 抽样上限：够覆盖多编码、多来源、多停留 */
    private static final int SAMPLE = 60_000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");

        try (PrintWriter out = new PrintWriter(
                new File("observation-map-verify.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {

            Map<Long, List<com.ccr.core.FactScoreMapper.StayWindow>> stays = readStays(c);
            out.println("停留窗口患者数 = " + stays.size());

            Map<String, Long> items = readItems(c);
            out.println("观测字典项 = " + items.size());

            com.ccr.core.FactObservationMapper mapper =
                    new com.ccr.core.FactObservationMapper(stays, items, "verify-only");

            Counters c0 = mapBatch(c, mapper, out);
            out.println();
            out.println("########## 三态分布（抽样 " + c0.total + " 行）");
            out.println("  入仓 = " + c0.accepted);
            out.println("  过滤 = " + c0.filtered);
            out.println("  隔离 = " + c0.quarantined);
            out.println("  合计 = " + (c0.accepted + c0.filtered + c0.quarantined)
                    + "（源 " + c0.total + "）");
            out.println();
            out.println("########## 隔离原因 Top");
            c0.top(out, "隔离");
            out.println();
            out.println("########## 过滤原因 Top");
            c0.top(out, "过滤");
            out.println();
            out.println("########## 非数值值的保留情况");
            out.println("  数值为空但文本非空（已保留）= " + c0.textOnlyKept);
            out.println("  数值与文本都空（隔离）= " + c0.noValue);
        }
        System.out.println("已写入 observation-map-verify.txt");
    }

    private static Counters mapBatch(Connection c, com.ccr.core.FactObservationMapper mapper,
                                     PrintWriter out) throws Exception {
        Counters k = new Counters();
        String sql = "SELECT id, src_record_id, src_patient_id, item_code, item_value,"
                + " item_json_value, item_unit, item_time, is_auto"
                + " FROM " + DB + ".stg_observe_module_item_record"
                + " WHERE load_batch = '" + BATCH + "' LIMIT " + SAMPLE;
        java.time.Instant loadedAt = java.time.Instant.now();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            st.setQueryTimeout(120);
            while (rs.next()) {
                k.total++;
                String raw = rs.getString("item_value");
                String srcJson = rs.getString("item_json_value");
                com.ccr.core.FactObservationMapper.Outcome o = mapper.map(
                        new com.ccr.core.FactObservationMapper.SourceRow(
                                rs.getString("src_record_id"), rs.getString("src_patient_id"),
                                rs.getString("item_code"), raw, srcJson,
                                rs.getString("item_unit"),
                                rs.getTimestamp("item_time") == null ? null
                                        : rs.getTimestamp("item_time").toInstant(),
                                rs.getString("is_auto")),
                        loadedAt);
                switch (o.status()) {
                    case ACCEPTED -> {
                        k.accepted++;
                        if (o.fact().itemValue() == null && o.fact().itemJsonValue() != null) {
                            k.textOnlyKept++;
                        }
                    }
                    case FILTERED -> {
                        k.filtered++;
                        k.note("过滤", o.reason());
                    }
                    case QUARANTINED -> {
                        k.quarantined++;
                        k.note("隔离", o.reason());
                        if (o.reason().contains("均为空")) {
                            k.noValue++;
                        }
                    }
                }
            }
        }
        return k;
    }

    private static Map<Long, List<com.ccr.core.FactScoreMapper.StayWindow>> readStays(Connection c)
            throws Exception {
        Map<Long, List<com.ccr.core.FactScoreMapper.StayWindow>> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                + " s.in_depart_time, s.out_depart_time, s.src_stay_id"
                + " FROM " + DB + ".dim_stay s"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                // parseStayKey 是包级可见，探针在默认包无法调用；
                // 按其同一规则内联：只认 19 位以内的纯数字（雪花），UUID 形态不可关联。
                String src = rs.getString("src_stay_id");
                if (src == null) {
                    continue;
                }
                String s = src.trim();
                if (s.isEmpty() || s.length() > 19) {
                    continue;
                }
                Long key;
                try {
                    key = Long.valueOf(s);
                } catch (NumberFormatException e) {
                    continue;
                }
                stays.computeIfAbsent(key, x -> new ArrayList<>()).add(
                        new com.ccr.core.FactScoreMapper.StayWindow(
                                rs.getLong("stay_id"), rs.getLong("patient_id"),
                                rs.getLong("encounter_id"),
                                rs.getTimestamp("in_depart_time").toInstant(),
                                rs.getTimestamp("out_depart_time") == null ? null
                                        : rs.getTimestamp("out_depart_time").toInstant()));
            }
        }
        return stays;
    }

    private static Map<String, Long> readItems(Connection c) throws Exception {
        Map<String, Long> items = new LinkedHashMap<>();
        String sql = "SELECT item_code, id FROM " + DB + ".dim_item"
                + " WHERE source_module = 'observe' AND del_flag = '0'";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                String code = rs.getString(1);
                if (code != null && !code.isBlank()) {
                    items.put(code.trim(), rs.getLong(2));
                }
            }
        }
        return items;
    }

    private static final class Counters {
        long total;
        long accepted;
        long filtered;
        long quarantined;
        long textOnlyKept;
        long noValue;
        final Map<String, Long> reasons = new LinkedHashMap<>();

        void note(String kind, String reason) {
            String key = kind + "：" + reason;
            reasons.merge(key, 1L, Long::sum);
        }

        void top(PrintWriter out, String kind) {
            reasons.entrySet().stream()
                    .filter(e -> e.getKey().startsWith(kind))
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(e -> out.println("  " + e.getValue() + " 行：" + e.getKey()));
        }
    }
}
