package com.ccr.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * 一批数据装载成功后，清理同表的其它旧批次。
 *
 * <p><b>为什么需要这个类——真机实测出来的重复：</b>
 * 批号由调度器按日期生成（{@code yyyyMMdd}），因此每天产生一个新批号；
 * 而各装载器的清理语义是 {@code DELETE ... WHERE load_batch = ?}，
 * <b>只删本批</b>。换批号重跑时旧批次原地不动，两批同时留在表里。
 * 事实表主键含 {@code load_batch}，于是新旧两批<b>静默共存</b>：
 * 不报错、不冲突、主键也不拦，只是查询时把同一行算了两遍。
 *
 * <p><b>实测（2026-11-05，A 院真库）：</b>
 * <pre>
 *   fact_score     总行 1,130,878  业务键 570,827  → 重复 560,051（98%）
 *   fact_bloodgas  总行   317,143  业务键 307,669  → 重复   9,474
 * </pre>
 * 且每个批次<b>内部</b>都是干净的（行数 = 业务键数），
 * 说明重复 100% 来自跨批次，与去重逻辑无关。
 *
 * <p><b>为什么在「装载成功后」删而不是「装载前」删：</b>
 * 装载前删等于先毁掉旧数据再赌新数据能装成。一旦中途失败
 * （实测 fact_observation 单次约 6 小时，中断过两次），
 * 表里就只剩半批数据，比"有重复"危险得多——重复只是统计翻倍，
 * 数据缺口是直接少病人。故本类只由调用方在<b>对账通过之后</b>调用。
 *
 * <p><b>为什么不改成 UPSERT / 主键去重：</b>两批同业务键的行
 * {@code score_time}、{@code src_record_id} 完全相同，主键里只有
 * {@code load_batch} 不同，所以去重的前提是"先认定哪批是权威的"。
 * 这个判断必须由装载流程显式做出（谁刚成功谁权威），
 * 让数据库靠约束去猜，只会把冲突变成随机胜负。
 *
 * <p><b>与增量装载的关系：</b>本类只解决"重复留存"。
 * 若将来改为增量追加（只装新增行），清理旧批次的语义就要变——
 * 那时新批次<b>不包含</b>旧批次的行，删掉旧批次等于删掉历史数据。
 * 届时必须换成"按业务键跨批次合并"，不能直接复用本类。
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
     * 删除 {@code table} 中除 {@code keepBatch} 之外的全部批次。
     *
     * <p><b>只在同一个表内生效</b>，不做跨表判断：每张事实表的
     * "当前权威批次"由各自装载流程独立决定，跨表统一会误删。
     *
     * <p><b>失败不抛异常</b>，只记 WARN：清理是为了消除重复，
     * 清不掉只是"重复还在"，而抛出异常会让一个<b>已经装载成功</b>的任务
     * 被标记为失败——运维看到失败会去重跑，重跑又生成新批次，
     * 重复反而更多。
     *
     * @param c            连接（调用方负责生命周期；本方法内部逐批提交）
     * @param db           库名
     * @param table        表名（不含库名）
     * @param keepBatch    要保留的批次（刚刚装载成功的那一批）
     * @param mysqlDialect 是否 MySQL/MariaDB（决定是否用 {@code LIMIT}）
     * @return 删除的行数；清理失败时返回 -1
     */
    public static long purgeOtherBatches(Connection c, String db, String table,
                                         String keepBatch, boolean mysqlDialect) {
        if (keepBatch == null || keepBatch.isBlank()) {
            // 空批号会变成 load_batch <> ''，等于删光全表。必须拦住。
            log.warn("{} 清理旧批次：批号为空，跳过（否则会删光全表）", table);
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
                            + "重复行仍在表中，不会导致数据丢失，但统计会偏大",
                    table, keepBatch, e.toString());
            return -1;
        }
    }
}
