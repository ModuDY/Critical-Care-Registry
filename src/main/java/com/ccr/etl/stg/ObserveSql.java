package com.ccr.etl.stg;

import java.util.List;

/**
 * 观测类事实的源侧 SQL 片段生成（纯函数，不碰数据库）。
 *
 * <p><b>为什么单独抽出来：</b>这段逻辑的正确性只有两条判据——
 * ①去重键对不对 ②「最新」的判据对不对。两条都<b>无法靠跑一遍数据看出来</b>：
 * 去重键错会少行、判据错会取到旧值，而两者对账都能平衡。所以必须能在离线单测里
 * 逐条钉住生成的 SQL 形态，而不是靠连库抽查几行。
 *
 * <p><b>方言约束（两院实测）：</b>
 * <ul>
 *   <li>{@code ROW_NUMBER() OVER (PARTITION BY ... ORDER BY ...)} 在
 *       MariaDB 10.5 与 DM8 都支持，是两家唯一都能用的去重写法；</li>
 *   <li>{@code DISTINCT ON} 只有 PG 有，{@code GROUP BY ... 取最大} 需要自连接，
 *       在千万行上代价高，故选窗口函数。</li>
 * </ul>
 */
public final class ObserveSql {

    /**
     * A 院去重的业务键（方案 §1.8 实测结论）。
     *
     * <p>{@code (computer_record_id, item_code, item_time)}。
     * 依据：{@code _history} 与 {@code _record} 的 {@code id} 交集为 0
     * （所以不能用 id 关联），而同键多值组数 crrt 21,461 / ecmo 2,449
     * （所以必须按业务键收敛到一行）。
     */
    public static final List<String> DEDUP_KEY =
            List.of("computer_record_id", "item_code", "item_time");

    /**
     * 「最新版本」的排序判据。
     *
     * <p>先 {@code update_time} 后 {@code create_time}，各自降序：
     * 改值会刷新 {@code update_time}，而首次写入的 {@code update_time}
     * 可能为空，此时退回 {@code create_time}。
     *
     * <p>末尾必须再补确定性 tie-breaker：若两个版本的 {@code update_time}
     * 完全相同（同秒批量改值完全可能），只按时间排序会让「保留哪一条」
     * 取决于物理扫描顺序，两次重跑得到不同结果。
     */
    public static final List<String> ORDER_BY = List.of("update_time", "create_time", "id");

    private ObserveSql() {
    }

    /**
     * 生成「按业务键保留最新版本」的源侧子查询。
     *
     * @param srcTable 源表全名（含库名前缀）
     * @param columns  要取出的列名（不含别名，按 SELECT 顺序）
     * @param filter   源侧过滤条件（不含 WHERE），可为空
     * @return 可直接作为 {@code INSERT ... SELECT ... FROM ( ... ) t} 的子查询
     */
    public static String latestPerBusinessKey(String srcTable, List<String> columns,
                                              String filter) {
        String inner = "SELECT " + String.join(", ", columns)
                + ", ROW_NUMBER() OVER (PARTITION BY " + String.join(", ", DEDUP_KEY)
                + " ORDER BY " + String.join(" DESC, ", ORDER_BY) + " DESC) AS rn"
                + " FROM " + srcTable
                + (filter == null || filter.isBlank() ? "" : " WHERE " + filter);
        return "SELECT " + String.join(", ", columns) + " FROM (" + inner + ") t WHERE t.rn = 1";
    }

    /**
     * 该口径对应的源表名。
     *
     * @param moduleBase 模块基础名，如 {@code patient_observe_module_item}
     * @param source     取数口径
     */
    public static String sourceTable(String moduleBase, ObserveSource source) {
        return moduleBase + source.tableSuffix();
    }

    /**
     * 去重口径<b>不能</b>与按 id 分批推进同时使用。
     *
     * <p><b>这是本设计里最容易踩的一处硬冲突，必须显式挡住：</b>
     * {@code StgExtractor} 的分批是「游标取本批内 MAX(id)，下批从该 id 之后继续」。
     * 而 {@code _history} 是<b>独立追加写入</b>（§1.8：与 record 的 id 交集为 0），
     * 同一业务键的多个版本有着<b>互不相邻的 id</b>——它们完全可能被切进不同批次。
     *
     * <p>一旦切开，每批各自做 {@code PARTITION BY ... rn=1}，
     * 结果是<b>每批各留一行</b>：同一个业务键在 STG 里出现多次。
     * 下游按「同一次测量取最差值」聚合时，会把已被护士修正的错误值当成真实值，
     * 而错误方向是「病情更重」——不会往安全方向偏。
     *
     * <p>更麻烦的是<b>它不报错</b>：行数看着合理（约等于业务键数 × 批数误差），
     * 对账仍然平衡。所以这个组合必须在映射构造时就拒绝，而不是留给运行期。
     */
    public static void requireFullScanForDedup(ObserveSource source, int chunkSize,
                                               String stgTable) {
        if (!source.needsDedup()) {
            return;
        }
        throw new IllegalStateException(
                stgTable + " 采用 history 去重口径，不能按 id 分批抽取（当前 chunkSize="
                + chunkSize + "）。\n"
                + "  原因：_history 是独立追加写入，同一业务键各版本的 id 不相邻，\n"
                + "  分批会把它们切到不同批次，每批各留一行 → 同一业务键在 STG 重复出现，\n"
                + "  且对账仍然平衡、不报错。\n"
                + "  正确做法：该口径必须先在内层子查询完成去重，再整体按批搬运\n"
                + "  （见 ObserveSql.latestPerBusinessKey），而不是把去重放在每批里。");
    }
}
