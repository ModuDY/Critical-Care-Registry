package com.ccr.web.cohort;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 派生层「快照批次」的解析与读取谓词。
 *
 * <p><b>它解决的是什么问题：</b>派生表按批次累积。{@code DerivedLoadTemplate}
 * 重装时只删自己那一批（{@code DELETE ... WHERE load_batch = ?}），
 * 于是历次装载的行会同时留在表里 —— 实测某院四张派生表各有 3 个批次、
 * 每批 6,623 行，且<b>每个 stay 在 3 个批次里都有行</b>。
 *
 * <p>而所有读取点原本都写成
 * {@code (SELECT MAX(d.col) ... WHERE d.stay_id = s.id AND d.del_flag='0')}，
 * 不挑批次。那个 {@code MAX} 的本意是<b>防扇出</b>（一停留多行会让 JOIN 变成多行），
 * 但在多批次共存之后，它悄悄变成了<b>跨三次装载取最大值</b>：
 * 实测 {@code derived_apache2.total_score} 有 1,663 / 6,623 例（25%）
 * 在三次装载间取值不一致，{@code derived_sofa} 231 例、{@code derived_kdigo} 133 例。
 *
 * <p><b>判据：</b>去重手段不能兼任取值口径。要"一停留一行"，
 * 必须先决定"取哪一批"，再谈聚合 —— 顺序反了，聚合就在替你做选择。
 *
 * <p><b>为什么由读取侧钉批次、而不是给派生表加「当前批」标记：</b>
 * 派生装载器按批次留痕是有意设计（见 {@code 006_p3_derived.sql} 关于唯一键含
 * {@code load_batch} 的说明），写侧不该为读侧的方便而改变契约。
 */
public final class DerivedSnapshot {

    private static final Logger log = LoggerFactory.getLogger(DerivedSnapshot.class);

    /**
     * 批号字符集白名单。
     *
     * <p>批号会被拼进 SQL 字面量（见 {@link #filter}），故必须校验。
     * 这个值来自本库 {@code load_batch} 列，不是外部输入，但"来自库所以安全"
     * 这种理由一旦成立，下一个把它换成用户输入的人就不会再想一遍。
     */
    private static final Pattern SAFE_BATCH = Pattern.compile("[A-Za-z0-9._-]{1,96}");

    /**
     * 参与取证的派生表：{@code key -> 物理表名}。
     *
     * <p><b>{@code derived_fluid} 为什么单独加：</b>{@link MetricRegistry#all()}
     * 收的是「可作为<b>筛选轴</b>的指标」（有 min/max 取值域、可排序），
     * 而 fluid 产出的是 Table 1 的累积平衡列，不是筛选轴，故不在其中。
     * 但它的行同样参与读取，漏掉它会让「各表是否同批」这个判断少看一张表。
     *
     * <p>本映射是<b>唯一来源</b>：{@code ManifestService} 的取证清单也由它生成，
     * 避免两处各维护一份表名列表而慢慢分叉。
     */
    private static final Map<String, String> KEY_TO_TABLE = buildKeyToTable();

    private DerivedSnapshot() {
    }

    private static Map<String, String> buildKeyToTable() {
        Map<String, String> m = new LinkedHashMap<>();
        for (MetricRegistry.Metric x : MetricRegistry.all()) {
            m.put(x.key(), x.table());
        }
        m.put("fluid", "derived_fluid");
        return Collections.unmodifiableMap(m);
    }

    /** 参与读取的派生表（{@code key -> 表名}），顺序即证据串里的顺序 */
    public static Map<String, String> keyToTable() {
        return KEY_TO_TABLE;
    }

    /**
     * 解析当前应读取的派生批次：取「在所有派生表里都存在」的批号中装载最晚的那个。
     *
     * <p><b>为什么要求"在所有表里都存在"：</b>若某张表没有这一批，
     * 按它过滤会让该表的列整列变 NULL —— 那等于把一个不一致问题
     * 换成一个"数据莫名缺失"问题，更难发现。
     *
     * <p><b>为什么要判"交集"而不是直接取全局最新：</b>各表的批次集合可能不同
     * （实测某院三张表有 {@code full-20261101} 而 fluid 没有，fluid 另有一批
     * {@code 20261106225000}）。直接取全局最新会选到某张表没有的批号。
     *
     * @return 批号；无公共批次或任一表为空时返回 {@code null}，
     *         由调用方决定如何声明（绝不在此编造一个默认批号）
     */
    public static String resolve(Connection c, String db) {
        Map<String, Timestamp> common = null;
        for (String table : KEY_TO_TABLE.values()) {
            Map<String, Timestamp> cur;
            try {
                cur = batchesOf(c, db, table);
            } catch (SQLException e) {
                log.warn("解析派生快照批次时读 {} 失败，视为无快照", table, e);
                return null;
            }
            if (cur.isEmpty()) {
                // 该表一行都没有（未装载或全被软删）：没有可对齐的快照
                log.warn("派生表 {} 无可用行，解析不出快照批次", table);
                return null;
            }
            if (common == null) {
                common = cur;
                continue;
            }
            common.keySet().retainAll(cur.keySet());
            // 同一批号在不同表里的装载时刻可能差几秒，取较晚者作为该批的"装载时刻"
            for (Map.Entry<String, Timestamp> e : common.entrySet()) {
                Timestamp other = cur.get(e.getKey());
                if (other != null && other.after(e.getValue())) {
                    e.setValue(other);
                }
            }
            if (common.isEmpty()) {
                // 【这里必须留日志，否则是最难发现的一种退化】
                // 四张表各自的批次互不相交时，所有读取点会拿到 null，
                // 于是批次谓词变成空串、退回「跨批次取 MAX」——不报错、不空值、
                // 数字看起来完全正常（实测 apache2 有 25% 的停留跨批取值不同）。
                // 出包侧会把 snapshot_batch 记进 missing_evidence 显式留痕；
                // 页面路径没有这种出口，故至少要在这里说话。
                log.warn("派生层四张表的 load_batch 无交集（已读到 {}），"
                        + "本次读取将退回跨批次口径，涉及批次：{}", table, common.keySet());
                return null;
            }
        }
        if (common == null || common.isEmpty()) {
            return null;
        }
        return common.entrySet().stream()
                .max(Comparator.comparing(Map.Entry::getValue))
                .map(Map.Entry::getKey)
                .orElse(null);
    }

    /** 某张派生表里各批次的装载起点（{@code create_time} 的最小值） */
    static Map<String, Timestamp> batchesOf(Connection c, String db, String table)
            throws SQLException {
        String sql = "SELECT load_batch, MIN(create_time)"
                + " FROM " + db + "." + table
                + " WHERE del_flag = '0' GROUP BY load_batch";
        Map<String, Timestamp> m = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp ts = rs.getTimestamp(2);
                // create_time 为空时不能参与"最晚"比较，但批次本身要留着
                m.put(rs.getString(1), ts == null ? new Timestamp(0L) : ts);
            }
        }
        return m;
    }

    /**
     * 批号是否合法（{@link #filter} 的那套字符集白名单）。
     *
     * <p>公开它是为了让<b>写入侧</b>能在存库之前先判一次：批号一旦进了
     * {@code research_project.snapshot_batch}，就会被出表、出图、建库三处
     * 拼进 SQL 字面量。等 {@link #filter} 在读取时抛 {@code IllegalArgumentException}，
     * 表现是「点开表 1 报 500」，而根因是几天前某个请求写了脏值。
     */
    public static boolean isSafeBatch(String batch) {
        return batch != null && SAFE_BATCH.matcher(batch).matches();
    }

    /**
     * 给定批号在哪些派生表里<b>没有行</b>。
     *
     * <p><b>为什么需要这个判断：</b>{@link #resolve} 之所以要求「在所有表里
     * 都存在」，是因为按一个某表没有的批号过滤，会让该表的列整列变 NULL ——
     * 一个不一致问题被换成「数据莫名缺失」，更难发现。
     *
     * <p>当批号不是由 {@code resolve} 算出来的、而是从课题行里取出来的
     * （032 之后就是这样），上面那条保证就断了：课题可能是在某批数据还在时
     * 绑的，之后那批被清理，批号仍留在表里。此时若照着它去建库，
     * 得到的是一张指标列全空、却「构建成功」的宽表。
     *
     * @return 缺失该批次的表名（顺序与 {@link #keyToTable} 一致）；
     *         空表示四张表都有这一批，可以照此钉住
     * @throws SQLException 读派生表失败时抛出。<b>不把「读不到」并进「缺失」</b>——
     *         两者给用户的下一步动作不同（一个是补数据，一个是查权限/表结构），
     *         合并成一句会让排查从一开始就走错方向
     */
    public static List<String> missingFor(Connection c, String db, String batch)
            throws SQLException {
        List<String> missing = new ArrayList<>();
        if (batch == null || batch.isBlank()) {
            return missing;
        }
        for (String table : KEY_TO_TABLE.values()) {
            if (!batchesOf(c, db, table).containsKey(batch)) {
                missing.add(table);
            }
        }
        return missing;
    }

    /**
     * 派生表的批次过滤片段，形如 {@code " AND d.load_batch = '20261109'"}。
     *
     * <p>返回空串表示<b>不过滤</b>（{@code batch} 为 null）。调用方必须在
     * 拿到空串时知道自己在读"混合批次"，而不是以为过滤生效了。
     *
     * @param alias 该派生表在 SQL 里的别名（{@code d} / {@code sofa} / 无别名传表名）
     * @param batch 批号；null 或空表示不过滤
     */
    public static String filter(String alias, String batch) {
        if (batch == null || batch.isBlank()) {
            return "";
        }
        if (!SAFE_BATCH.matcher(batch).matches()) {
            throw new IllegalArgumentException(
                    "非法批号（允许字母数字与 ._-，长度 1-96）：" + batch);
        }
        return " AND " + alias + ".load_batch = '" + batch + "'";
    }
}
