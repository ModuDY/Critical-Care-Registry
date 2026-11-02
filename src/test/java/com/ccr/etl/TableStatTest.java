package com.ccr.etl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 统计快照（{@link TableStat}）的口径守护。
 *
 * <p><b>为什么需要这组用例：</b>{@code fact_observation} 装满后 1,700 万行、8 GB，
 * 而院方实例 buffer pool 仅 128 MB。页面为显示一个行数就 {@code COUNT(*)} 全表扫，
 * 等于每打开一次首页付一次读盘代价。快照把这次扫描挪到装载结束时做——
 * 那时本来就要对账，{@code WHERE load_batch = ?} 走索引，代价可忽略。
 *
 * <p><b>但快照本身有三类失败方式，都不会报错：</b>
 * <ol>
 *   <li>表不存在 → 若直接抛异常，等于「没跑 DDL 整页打不开」；必须降级</li>
 *   <li>无快照 → 若返回 0，页面会显示「观测记录 0 条」，比慢更糟（那是假数字）</li>
 *   <li>多批次 → 若加总会得出页面上没有对应含义的数字，还掩盖「旧批没清」</li>
 * </ol>
 * 因此这里钉住「降级而非失败」「无快照返回 null 而非 0」「只取最新一批」。
 */
class TableStatTest {

    private static final String DB = "zing_ccr_db_prod";

    @Test
    @DisplayName("构造时空库名直接拒绝——否则 SQL 会拼成 .job_table_stat")
    void rejectsBlankDb() {
        assertThrows(IllegalArgumentException.class, () -> new TableStat(""));
        assertThrows(IllegalArgumentException.class, () -> new TableStat(null));
    }

    @Test
    @DisplayName("无快照返回 null 而不是 0——0 会被页面当成「一条数据都没有」")
    void absentSnapshotIsNullNotZero() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        assertNull(new TableStat(DB).readLatest(c, "fact_observation"),
                "查不到快照必须返回 null，让调用方知道要回退；"
                        + "返回 0 会让首页显示「观测记录 0 条」，是假数字");
    }

    @Test
    @DisplayName("快照表不存在时降级为 null，不让整个页面查询失败")
    void missingTableDegradesNotFails() throws Exception {
        Connection c = mock(Connection.class);
        when(c.prepareStatement(anyString())).thenThrow(
                new SQLException("Table 'zing_ccr_db_prod.job_table_stat' doesn't exist",
                        "42S02", 1146));

        TableStat stat = new TableStat(DB);

        assertNull(stat.readLatest(c, "fact_observation"),
                "未执行 012 脚本时应降级到 COUNT，而不是让首页打不开");
        assertNull(stat.read(c, "fact_observation", "full-20261101"));
        assertDoesNotThrow(() -> stat.write(c, "fact_observation",
                        "etl_fact_observation", "full-20261101", 100L),
                "写快照失败不该让已完成的装载算失败");
    }

    @Test
    @DisplayName("MySQL 侧用 LIMIT 1，DM 侧用 ROWNUM——DM8 不支持 LIMIT")
    void dialectSpecificLimitSyntax() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        new TableStat(DB, true).readLatest(c, "fact_observation");
        verify(c).prepareStatement(org.mockito.ArgumentMatchers.contains("LIMIT 1"));

        new TableStat(DB, false).readLatest(c, "fact_observation");
        verify(c).prepareStatement(org.mockito.ArgumentMatchers.contains("ROWNUM"));
    }

    @Test
    @DisplayName("只取最新一批，不把多个批次加总")
    void latestBatchOnlyNotSum() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(315_305L);

        assertEquals(315_305L, new TableStat(DB).readLatest(c, "fact_observation"),
                "同表多批次时应取 refresh_time 最新的一条；"
                        + "加总会得出页面上没有对应含义的数字，并掩盖「旧批没清」");

        // 排序依据必须是 refresh_time：用 update_time 会在断点续跑后指错批次
        verify(c).prepareStatement(org.mockito.ArgumentMatchers.contains(
                "ORDER BY refresh_time DESC"));
    }

    @Test
    @DisplayName("先 UPDATE 后 INSERT：DM 与 MariaDB 都没有通用 UPSERT")
    void writeUpdatesThenInserts() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement update = mock(PreparedStatement.class);
        PreparedStatement insert = mock(PreparedStatement.class);
        when(c.prepareStatement(org.mockito.ArgumentMatchers.startsWith("UPDATE")))
                .thenReturn(update);
        when(c.prepareStatement(org.mockito.ArgumentMatchers.startsWith("INSERT")))
                .thenReturn(insert);
        when(update.executeUpdate()).thenReturn(0);   // 还没有快照
        when(insert.executeUpdate()).thenReturn(1);

        new TableStat(DB).write(c, "fact_observation", "etl_fact_observation",
                "full-20261101", 315_305L);

        verify(update).executeUpdate();
        verify(insert).executeUpdate();
        verify(update).setLong(2, 315_305L);
        verify(insert).setLong(4, 315_305L);
    }

    @Test
    @DisplayName("已有快照时只 UPDATE，不再 INSERT（唯一键会撞）")
    void writeOnlyUpdatesWhenExists() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement update = mock(PreparedStatement.class);
        when(c.prepareStatement(org.mockito.ArgumentMatchers.startsWith("UPDATE")))
                .thenReturn(update);
        when(update.executeUpdate()).thenReturn(1);

        new TableStat(DB).write(c, "fact_observation", "etl_fact_observation",
                "full-20261101", 1_000_000L);

        verify(update).executeUpdate();
        verify(c, never()).prepareStatement(
                org.mockito.ArgumentMatchers.startsWith("INSERT"));
    }

    @Test
    @DisplayName("行数为负直接拒绝——那说明调用方把统计口径写错了")
    void rejectsNegativeCount() {
        TableStat stat = new TableStat(DB);
        assertThrows(IllegalArgumentException.class,
                () -> stat.write(mock(Connection.class), "fact_observation",
                        "etl_fact_observation", "b1", -1L));
    }

    @Test
    @DisplayName("fact_observation 装载完成后必须写快照，否则页面只能回退到全表 COUNT")
    void loaderWritesSnapshotAfterClearingCheckpoint() throws Exception {
        // 行为测试做不到（需要真库），因此扫源码钉住调用顺序：
        // 快照必须在 checkpoint.clear 之后，且必须在数据提交之后。
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/com/ccr/core/FactObservationLoader.java"));
        int clearAt = src.indexOf("checkpoint.clear(");
        int statAt = src.indexOf("writeTableStat(");
        assertTrue(clearAt > 0, "装载完成应清除检查点");
        assertTrue(statAt > clearAt,
                "统计快照应在检查点清除之后写——" + "顺序反了会把「跑到一半」的行数记成最终值");
    }
}
