package com.ccr.core;

import com.ccr.etl.EtlWatermark;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/**
 * 决定下游装载器「从哪一批开始消费 STG」。
 *
 * <p><b>为什么需要这一层——2026-12-09 事故的直接补救：</b>
 * 装载器原来读 {@code WHERE load_batch = ?}（只读本批）。当某批的下游任务
 * 被 {@code skipStaleBatch} 置为 skipped 后，那批 STG 行既没有任务来消费、
 * 也不会被清理，永久搁浅。现场表现是「样本量从 4,205 掉到 7」，
 * 而 STG 侧与事实侧的对账各自按本批计算，<b>都显示通过</b>。
 *
 * <p>改成区间取数 {@code load_batch > 已消费 AND load_batch <= 本批} 之后，
 * 搁浅的批次会在下一个成功的批次里被顺带消费掉，状态从「永久丢失」
 * 变成「延迟一天」。
 *
 * <p><b>本类只回答一个问题：已消费水位线为空时，从哪开始。</b>
 * 存量库升级到本版本时水位线必然为空（首次运行），这一步判错就是数据丢失，
 * 所以单独成类、单独测试，不散落在 11 个装载器里各写一遍。
 *
 * <h2>为什么不用「目标表已有最大批号」作起点</h2>
 *
 * <p>直觉上「目标表已经有 20261209 的数据了，那就从 20261209 之后开始」是合理的。
 * <b>但它在事故现场恰好是错的</b>：那次的目标表最大批号是 {@code 20261209}
 * （8 行新患者），而搁浅的 4,197 行在 {@code 20261208}。
 * 按「最大批号」起算会把 {@code 20261208} 永久跳过 —— 正是要修的那个 bug，
 * 换了个位置复发。批号单调不等于「已消费」单调：晚的批次可能先跑完、
 * 早的批次可能整批被跳过。
 *
 * <h2>本类的判据：取 STG 里仍存在的最早批次</h2>
 *
 * <ul>
 *   <li><b>为什么这样安全：</b>比「最早现存批次」更早的数据，要么已经不在 STG 里
 *       （被清理过，说明已消费或被判定作废），要么从未存在。从最早现存批次读起，
 *       <b>不可能跳过任何一条仍在 STG 里的行</b>。这一条是硬保证，
 *       不依赖「批号顺序」这类会失效的假设。</li>
 *   <li><b>为什么可以接受它的代价：</b>代价是升级后第一次跑会重读窗口内的全部
 *       STG（含历史批次）。而事实层写入是「按业务键先删后插」（
 *       {@code FactObservationLoader.insertChunk} 第 480 行的说明），
 *       重复读取不会产生重复行，只多花时间。按方案 §4.4 的估算，
 *       这个代价本来就是维护窗口内那 2–4 小时的一部分。</li>
 *   <li><b>为什么不查事实表：</b>事实表不保留「消费到哪」的信息 ——
 *       {@code load_batch} 是普通列、记的是「最近由哪批写入」，
 *       而且 {@code BatchRetention.purgeOtherBatches} 会定期清掉旧批次，
 *       从它推不出可靠的起点（清完之后看起来像「从没消费过」）。</li>
 * </ul>
 *
 * <p><b>失效方向：</b>判错只允许「多搬一次」（幂等，代价是时间），
 * 不允许「少搬」（数据永久丢失）。本类所有分支都朝这个方向倒：
 * 查不到就从头、解析不了就从头，没有「查不到就当作已完成」的分支。
 */
public final class ConsumeStart {

    private static final Logger log = LoggerFactory.getLogger(ConsumeStart.class);

    /**
     * 已消费水位线为空时，用来表示「从最早开始」的哨兵。
     *
     * <p>用空串而不是 {@code null}：{@code null} 在 {@link EtlWatermark#compare}
     * 里会抛「水位线值不能为空」，而 SQL 侧 {@code load_batch > ''} 对任何
     * 非空批号都成立，正好等价于「不限下界」。空串让「未开始」这件事
     * 在 Java 与 SQL 两侧都有意义，不需要在每个调用点判空。
     */
    public static final String FROM_EARLIEST = "";

    private ConsumeStart() {
    }

    /**
     * 算出本批消费的下界（不含）。
     *
     * @param c        连接
     * @param watermark 水位线存取器
     * @param taskCode 下游任务编码（{@code etl_core_dims} 等）
     * @param srcTables 本装载器会读的 STG 表名（不含库名），用于推导首次起点
     * @param db       科研库名
     * @return 不含的下界；{@link #FROM_EARLIEST} 表示从最早开始
     */
    public static String resolve(Connection c, EtlWatermark watermark, String taskCode,
                                 List<String> srcTables, String db) throws SQLException {
        // 正常路径：已经消费过，按水位线走。键用第一个源表（与本类写入时一致）。
        String key = srcTables.get(0);
        String consumed = watermark.readConsumed(c, taskCode, key);
        if (consumed != null) {
            return consumed;
        }

        // 首次：取本装载器所有源表里最早现存的批次。
        // 取「所有源表的最早」而不是「每表各自最早」——下界只有一个，
        // 取最小的那个才能保证不跳过任何一张表的数据。
        String earliest = null;
        for (String table : srcTables) {
            String min = minBatch(c, db, table);
            if (min == null) {
                continue;
            }
            if (earliest == null || min.compareTo(earliest) < 0) {
                earliest = min;
            }
        }

        if (earliest == null) {
            // 所有源表都不存在或为空。返回 FROM_EARLIEST（不是 null）：
            // 这样装载器照常跑一趟，得到「源批次为空」的对账结果，
            // 而不是因为 null 而在某个调用点抛空指针。
            log.info("{} 首次消费：源表 {} 均无数据，按空区间处理", taskCode, srcTables);
            return FROM_EARLIEST;
        }

        log.info("{} 首次消费：水位线为空，取 STG 最早现存批次 {} 之前为下界"
                        + "（升级后首次会重读窗口内全部批次；重复读取不产生重复行，"
                        + "事实层按业务键先删后插）", taskCode, earliest);
        // 「不含下界」要取比 earliest 更小的值。批号是字符串，无法减一，
        // 故返回空串表示「不限下界」——比任何批号都小，语义精确。
        return FROM_EARLIEST;
    }

    /**
     * 查某张 STG 表里现存的最小批号；表不存在或无数据返回 {@code null}。
     *
     * <p><b>表不存在不能抛异常：</b>各家部署启用的通道不同（有的没开 LIS、
     * 有的没开 CRRT），缺一张表是常态。为一张未启用的表让整条通道起不来，
     * 属于「用严格性换可用性」，代价不对等。
     */
    static String minBatch(Connection c, String db, String table) {
        String sql = "SELECT MIN(load_batch) FROM " + db + "." + table;
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            String v = rs.getString(1);
            return v == null || v.isBlank() ? null : v;
        } catch (SQLException e) {
            log.debug("查 {} 的最早批次失败（按未启用该通道处理）：{}", table, e.getMessage());
            return null;
        }
    }
}
