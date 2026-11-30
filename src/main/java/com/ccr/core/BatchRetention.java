package com.ccr.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * 一批数据装载成功后，清理同表的其它旧批次行。
 *
 * <p><b>【2026-11-05 定位变化：从「消除重复」降级为「清理历史标记」】</b>
 *
 * <p>本类最初是为了修复跨批次重复：批号按日期生成，装载器只
 * {@code DELETE ... WHERE load_batch = ?}（只删本批），而事实表主键当时<b>含</b>
 * {@code load_batch}，于是新旧两批静默共存。实测重复规模伸：
 * <pre>
 *   fact_score     总行 1,130,878  业务键 570,827  → 重复 560,051（98%）
 *   fact_bloodgas  总行   317,143  业务键 307,669  → 重复   9,474
 * </pre>
 *
 * <p><b>但现在这个问题已经从结构上不可能发生：</b>
 * 事实表主键已改为<b>只含业务键</b>（{@code load_batch} 退出唯一性判定），
 * 装载器改用按业务键的 {@code DELETE+INSERT} 做幂等覆盖
 * （达梦不支持 REPLACE INTO，2026-11-30 起不再使用它）。
 * 同一业务键第二次写入会先删旧行再插新行，而不是多出一行。
 *
 * <p>因此本类不再承担「消除重复」的职责，现在的实际作用只剩两条：
 * <ol>
 *   <li>清理<b>历史遗留</b>：主键变更前可能已经存在多批次的行
 *       （比如某张表还没重建主键）</li>
 *   <li>把 {@code load_batch} 收敛到最新一批，让「这行是哪个批次写的」
 *       这个追溯字段保持干净</li>
 * </ol>
 *
 * <p><b>这意味着它不再是数据正确性的必需环节</b>。
 * 它的失败不会造成重复（主键会拦），只会让 {@code load_batch} 列留下多个值。
 * 故失败时只 WARN，不抛异常。
 *
 * <p><b>为什么在「装载成功后」删而不是「装载前」删：</b>
 * 装载前删等于先毁掉旧数据再赌新数据能装成。一旦中途失败
 * （实测 fact_observation 单次约 6 小时，中断过两次），
 * 表里就只剩半批数据，比"有重复"危险得多——重复只是统计翻倍，
 * 数据缺口是直接少病人。故本类只由调用方在<b>对账通过之后</b>调用。
 *
 * <p><b>为什么不靠本类去重（已由主键接管）：</b>
 * 旧方案里两批同业务键的行内容完全相同，主键只差 {@code load_batch}，
 * 所以要先去重就必须"先认定哪批是权威的"。这个判断只能由装载流程显式做出
 * （谁刚成功谁权威）——让数据库靠约束去猜，只会把冲突变成随机胜负。
 *
 * <p>现在主键只含业务键，按业务键的 {@code DELETE+INSERT} 自动以「后写入者为准」，
 * 权威关系由写入顺序天然确定，不再需要额外判断。
 *
 * <p><b>与增量装载的关系（重要，此前的说法是错的）：</b>
 * STG 层已改为增量（表级水位线，见 {@code EtlWatermark}），
 * <b>新批次不再包含旧批次的行</b>。
 * 因此对 STG 表绝不能调用本类——那会把历史数据整段删掉。
 *
 * <p><b>【2026-11-05 二次定位：事实层也不能无条件清理】</b>
 * 本类原先在这里写着「事实层每次仍从 STG <b>全量映射</b>，新批次覆盖旧批次是合理的」。
 * 那个前提<b>已经不成立</b>：事实层装载器读 STG 用的是
 * {@code WHERE load_batch = ?}（只读本批），例如
 * {@code FactScoreLoader#readChunk}。于是「只写本批增量 + 删光其他批次」
 * 叠加起来就是：
 * <pre>
 *   第 1 天  事实层写入 100 行（batch=20261104）
 *   第 2 天  事实层写入 120 行（batch=20261105）
 *            → purgeOtherBatches 删掉 batch&lt;&gt;20261105 的全部行
 *            → 第 1 天那 100 行连同更早的历史一起消失
 * </pre>
 * 而两侧对账<b>都会显示通过</b>（STG 侧只对账本批，事实侧只对本批），
 * 没有任何告警。实测证据（A 院 2026-11-05）：
 * <pre>
 *   fact_score   prod-20261101 = 570,540 行（2023-08 ~ 2026-11 的历史）
 *                full-20261101 =     287 行（当天）
 *                两批业务键完全不重叠（overlapping_pairs = 0）
 * </pre>
 * 两支互不重叠的真实数据并存，一旦以任一批为 keepBatch 清理，
 * 另一支就被删掉。这正是「事实表跨批累积是常态」的证明。
 *
 * <p>故本类现在<b>只允许在全量批次上清理</b>：批号以 {@code full-} /
 * {@code prod-} 开头的，才是「这一批本身就包含全量」，
 * 清理其它批次才等价于「以全量为准」。日常增量批（{@code yyyyMMdd}）
 * 一律拒绝清理，历史行由业务键主键 + 按业务键的 {@code DELETE+INSERT} 保护：
 * 同业务键会被覆盖成新批号（{@code load_batch} 自然收敛），
 * 不同业务键各行其是，<b>本来就不该删</b>。
 */
public final class BatchRetention {

    private static final Logger log = LoggerFactory.getLogger(BatchRetention.class);

    /**
     * 单条 DELETE 的行数上限。
     * <p>实测一次删 15 万行会 {@code Socket timeout}（A 院约 15 秒单语句窗口），
     * 2 万行约 1–2 秒，安全。与各装载器 {@code DELETE_CHUNK} 取值一致。
     */
    private static final int DELETE_CHUNK = 20_000;

    private BatchRetention() {
    }

    /**
     * 该批号是否代表「一批就含全量」。
     *
     * <p>约定来自运维侧全量装载作业单（{@code DBA作业单-观测全量装载.md}）：
     * 手工全量用 {@code full-yyyyMMdd} / {@code prod-yyyyMMdd} 前缀，
     * 而日常调度批号是 {@link java.time.format.DateTimeFormatter#BASIC_ISO_DATE}
     * 产出的纯 {@code yyyyMMdd}（见 {@code EtlScheduler#enqueueBatch}）。
     *
     * <p><b>为什么用前缀判断而不是「行数是否接近源表」：</b>
     * 行数比较要额外扫表；而且增量批恰好装了很多行时（比如首次补数）
     * 会被误判成全量，从而触发删历史——用一个「看起来更聪明」的判据
     * 换来偶发的数据丢失，不值得。前缀是运维显式声明的意图，可审计。
     */
    static boolean isFullBatch(String batch) {
        if (batch == null) {
            return false;
        }
        String b = batch.trim().toLowerCase();
        return b.startsWith("full-") || b.startsWith("prod-");
    }

    /**
     * 删除 {@code table} 中除 {@code keepBatch} 之外的全部批次。
     *
     * <p><b>只在同一个表内生效</b>，不做跨表判断：每张事实表的
     * "当前权威批次"由各自装载流程独立决定，跨表统一会误删。
     *
     * <p><b>只有全量批次才允许清理</b>（见 {@link #isFullBatch}）。
     * 增量批次调用本方法会直接跳过并返回 0：那时「删掉其它批次」
     * 删的是尚未被本批重新产出的真实历史行，不是重复行。
     *
     * <p><b>失败不抛异常</b>，只记 WARN：抛出异常会让一个<b>已经装载成功</b>
     * 的任务被标记为失败——运维看到失败会去重跑，重跑又生成新批次，
     * 把影响面进一步扩大。
     *
     * @param c            连接（调用方负责生命周期；本方法内部逐批提交）
     * @param db           库名
     * @param table        表名（不含库名）
     * @param keepBatch    要保留的批次（刚刚装载成功的那一批）
     * @param mysqlDialect 是否 MySQL/MariaDB（决定是否用 {@code LIMIT}）
     * @return 删除的行数；跳过或清理失败时返回 0 / -1
     */
    public static long purgeOtherBatches(Connection c, String db, String table,
                                         String keepBatch, boolean mysqlDialect) {
        if (keepBatch == null || keepBatch.isBlank()) {
            // 空批号会变成 load_batch <> ''，等于删光全表。必须拦住。
            log.warn("{} 清理旧批次：批号为空，跳过（否则会删光全表）", table);
            return 0;
        }
        if (!isFullBatch(keepBatch)) {
            // 【最关键的一道闸】增量批次绝不能清历史。
            //
            // 事实层只按 load_batch = ? 读本批 STG 行（STG 又是增量），
            // 本批里根本不含历史业务键。此时「删掉其它批次」等于把
            // 上一批及更早的真实数据整体抹掉，而且两侧对账都显示通过。
            // 实测：fact_score 的 prod-20261101(570,540 行历史) 与
            // full-20261101(287 行当天) 业务键完全不重叠——两支真实数据并存，
            // 以任一批为 keepBatch 清理都会丢掉另一支。
            log.info("{} 批号 {} 是增量批，跳过旧批次清理"
                            + "（增量批不含历史业务键，删其它批次会丢历史数据）",
                    table, keepBatch);
            return 0;
        }
        String target = db + "." + table;
        long removed = 0;
        try {
            while (true) {
                String sql = mysqlDialect
                        ? "DELETE FROM " + target + " WHERE load_batch <> ? LIMIT " + DELETE_CHUNK
                        : "DELETE FROM " + target + " WHERE id IN ("
                          + "SELECT id FROM " + target + " WHERE load_batch <> ?"
                          + " AND ROWNUM <= " + DELETE_CHUNK + ")";
                int n;
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, keepBatch);
                    n = ps.executeUpdate();
                }
                removed += n;
                if (n < DELETE_CHUNK) {
                    break;
                }
            }
            if (removed > 0) {
                log.info("{} 清理旧批次 {} 行（保留 batch={}）", table, removed, keepBatch);
            }
            return removed;
        } catch (SQLException e) {
            log.warn("{} 清理旧批次失败（保留 batch={}）：{}。"
                            + "不影响本批数据正确性（主键已按业务键判重），"
                            + "只是 load_batch 列会留下更多历史取值",
                    table, keepBatch, e.toString());
            return -1;
        }
    }
}
