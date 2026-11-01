import com.ccr.core.FactObservationMapper;
import com.ccr.core.FactScoreMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只读：抽 2 万行 STG 观测，用真实 Mapper 跑一遍，统计入仓 / 过滤 / 隔离比例与耗时。
 *
 * <p><b>要回答的问题：</b>观测装载跑了 60 分钟只落 75 万行。要判断全量还有多远，
 * 必须先知道「1,812 万行 STG 里到底有多少行属于 ICU 白名单」。
 * 若入仓率只有 5%，那剩余工作量是 1,700 万行的映射 + 少量写入，
 * 瓶颈在 Java 侧逐行判定；若入仓率 50%，瓶颈在写入。两者优化方向完全不同。
 *
 * <p>顺带拿到单批真实耗时，用来估算剩余时间——而不是靠「看起来慢」瞎猜。
 */
public class ObsAcceptRateProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "full-20261101";
    private static final int N = 20_000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            c.setAutoCommit(true);

            long t0 = System.currentTimeMillis();
            Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
            Map<String, Long> items = readItems(c);
            long loadMs = System.currentTimeMillis() - t0;
            System.out.println("停留窗口：" + stays.size() + " 患者，字典项：" + items.size()
                    + "，加载耗时 " + loadMs + " ms");

            // 取三个不同位置各 2 万行，避免只看开头造成偏差
            for (long cursor : new long[]{0L, 4_000_000L, 9_000_000L}) {
                runChunk(c, stays, items, cursor);
            }
        }
    }

    private static void runChunk(Connection c, Map<Long, List<FactScoreMapper.StayWindow>> stays,
                                 Map<String, Long> items, long cursor) throws Exception {
        FactObservationMapper mapper = new FactObservationMapper(stays, items, BATCH);
        String sql = "SELECT id, src_record_id, src_patient_id, item_code, item_value,"
                + " item_json_value, item_unit, item_time, is_auto"
                + " FROM " + DB + ".stg_observe_module_item_record"
                + " WHERE load_batch = ? AND id > ? ORDER BY id LIMIT " + N;

        long tRead = 0;
        long tMap = 0;
        int total = 0;
        int accepted = 0;
        int filtered = 0;
        int quarantined = 0;
        Map<String, Integer> reasons = new LinkedHashMap<>();
        Instant loadedAt = Instant.now();

        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, BATCH);
            ps.setLong(2, cursor);
            ps.setFetchSize(N);
            long r0 = System.currentTimeMillis();
            try (ResultSet rs = ps.executeQuery()) {
                List<FactObservationMapper.SourceRow> rows = new ArrayList<>(N);
                while (rs.next()) {
                    Timestamp tt = rs.getTimestamp("item_time");
                    rows.add(new FactObservationMapper.SourceRow(
                            rs.getString("src_record_id"), rs.getString("src_patient_id"),
                            rs.getString("item_code"), rs.getString("item_value"),
                            rs.getString("item_json_value"), rs.getString("item_unit"),
                            tt == null ? null : tt.toInstant(), rs.getString("is_auto")));
                }
                tRead = System.currentTimeMillis() - r0;

                long m0 = System.currentTimeMillis();
                for (FactObservationMapper.SourceRow row : rows) {
                    FactObservationMapper.Outcome o = mapper.map(row, loadedAt);
                    total++;
                    switch (o.status()) {
                        case ACCEPTED -> accepted++;
                        case FILTERED -> filtered++;
                        case QUARANTINED -> quarantined++;
                    }
                    if (o.reason() != null) {
                        String key = o.status() + "：" + normalize(o.reason());
                        reasons.merge(key, 1, Integer::sum);
                    }
                }
                tMap = System.currentTimeMillis() - m0;
            }
        }
        System.out.println();
        System.out.println("cursor=" + cursor + "  行数=" + total
                + "  入仓=" + accepted + "(" + pct(accepted, total) + ")"
                + "  过滤=" + filtered + "(" + pct(filtered, total) + ")"
                + "  隔离=" + quarantined + "(" + pct(quarantined, total) + ")");
        System.out.println("  读 " + tRead + " ms，映射 " + tMap + " ms");
        reasons.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .limit(8)
                .forEach(e -> System.out.println("    " + e.getValue() + " 行：" + e.getKey()));
    }

    /** 原因里带具体 id/时间，归并成同一类才能看出分布 */
    private static String normalize(String reason) {
        String s = reason.replaceAll("\\d{6,}", "N");
        return s.length() > 80 ? s.substring(0, 80) : s;
    }

    private static String pct(int part, int total) {
        return total == 0 ? "-" : String.format("%.1f%%", part * 100.0 / total);
    }

    /** 源停留 id 可能是纯数字或带前缀；只取纯数字形态 */
    private static Long parseKey(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty() || !s.chars().allMatch(Character::isDigit)) {
            return null;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Map<Long, List<FactScoreMapper.StayWindow>> readStays(Connection c)
            throws Exception {
        Map<Long, List<FactScoreMapper.StayWindow>> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                + " s.in_depart_time, s.out_depart_time, s.src_stay_id"
                + " FROM " + DB + ".dim_stay s"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Long key = parseKey(rs.getString("src_stay_id"));
                if (key == null) {
                    continue;
                }
                Timestamp in = rs.getTimestamp("in_depart_time");
                Timestamp out = rs.getTimestamp("out_depart_time");
                stays.computeIfAbsent(key, k -> new ArrayList<>()).add(
                        new FactScoreMapper.StayWindow(rs.getLong("stay_id"),
                                rs.getLong("patient_id"), rs.getLong("encounter_id"),
                                in == null ? null : in.toInstant(),
                                out == null ? null : out.toInstant()));
            }
        }
        return stays;
    }

    private static Map<String, Long> readItems(Connection c) throws Exception {
        Map<String, Long> items = new LinkedHashMap<>();
        String sql = "SELECT item_code, id FROM " + DB + ".dim_item"
                + " WHERE source_module = 'observe' AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = rs.getString("item_code");
                if (code != null && !code.isBlank()) {
                    items.put(code.trim(), rs.getLong("id"));
                }
            }
        }
        return items;
    }
}
