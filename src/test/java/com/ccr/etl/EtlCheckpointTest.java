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
 * 断点续跑检查点（{@link EtlCheckpoint}）的口径守护。
 *
 * <p><b>为什么这组用例值得写：</b>检查点错了不会报错，只会让续跑<b>跳过数据</b>。
 * 跳过是最坏的一类缺陷——对账会显示「源 = 入仓 + 过滤 + 隔离」平衡
 * （因为分母也按同一个错位游标算），页面上数字好看，但少了一整段患者。
 * 而没有检查点时最多少跑几小时，问题反而更早暴露。
 *
 * <p>因此这里钉住三条：游标类型错误必须报错而不是静默从零；
 * 表缺失必须降级为「无续跑」而不是让整条通道失败；
 * 清除检查点必须真的清掉（否则下次同批重跑会跳过全部数据）。
 */
class EtlCheckpointTest {

    private static final String DB = "zing_ccr_db_prod";

    @Test
    @DisplayName("构造时空库名直接拒绝——否则 SQL 会拼成 .job_etl_checkpoint")
    void rejectsBlankDb() {
        assertThrows(IllegalArgumentException.class, () -> new EtlCheckpoint(""));
        assertThrows(IllegalArgumentException.class, () -> new EtlCheckpoint(null));
    }

    @Test
    @DisplayName("无检查点时 readLong 返回 0，表示「从头开始」而不是报错")
    void absentCheckpointMeansZero() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);   // 查不到行

        long got = new EtlCheckpoint(DB).readLong(c, "etl_fact_observation", "b1");

        assertEquals(0L, got, "查不到检查点必须返回 0（从头开始），不能抛异常让通道跑不起来");
    }

    @Test
    @DisplayName("游标是数字时原样解析出来")
    void parsesNumericWatermark() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn("1932538");

        assertEquals(1_932_538L,
                new EtlCheckpoint(DB).readLong(c, "etl_fact_observation", "b1"));
    }

    @Test
    @DisplayName("游标不是数字时报错——静默从零会重做全部数据并撞主键")
    void nonNumericWatermarkFailsLoudly() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        // 例如有人把 LIS 通道的 check_time 存进了 id 语义的通道
        when(rs.getString(1)).thenReturn("2026-11-01 10:00:00");

        SQLException ex = assertThrows(SQLException.class,
                () -> new EtlCheckpoint(DB).readLong(c, "etl_fact_observation", "b1"));
        assertTrue(ex.getMessage().contains("不是数字"),
                "必须点明游标形态不对，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("检查点表不存在时降级为「无续跑」，不让整条通道失败")
    void missingTableDegradesGracefully() throws Exception {
        Connection c = mock(Connection.class);
        // MariaDB: 1146 / 42S02
        when(c.prepareStatement(anyString())).thenThrow(
                new SQLException("Table 'zing_ccr_db_prod.job_etl_checkpoint' doesn't exist",
                        "42S02", 1146));

        EtlCheckpoint cp = new EtlCheckpoint(DB);

        assertNull(cp.read(c, "etl_fact_observation", "b1"),
                "表不存在应返回 null（无续跑），而不是抛异常让装载跑不起来");
        assertDoesNotThrow(() -> cp.write(c, "etl_fact_observation", "b1", "100", 5L),
                "写检查点失败也不该中断已完成的装载");
        assertDoesNotThrow(() -> cp.clear(c, "etl_fact_observation", "b1"));
    }

    @Test
    @DisplayName("空游标不写——避免写进一条「位置未知」的检查点")
    void blankWatermarkIsNotWritten() throws Exception {
        Connection c = mock(Connection.class);
        EtlCheckpoint cp = new EtlCheckpoint(DB);

        cp.write(c, "etl_fact_observation", "b1", null, 0L);
        cp.write(c, "etl_fact_observation", "b1", "  ", 0L);

        verify(c, never()).prepareStatement(anyString());
    }

    @Test
    @DisplayName("先 UPDATE 后 INSERT：DM 与 MariaDB 都没有通用 UPSERT")
    void writeUpdatesThenInserts() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement update = mock(PreparedStatement.class);
        PreparedStatement insert = mock(PreparedStatement.class);
        when(c.prepareStatement(argThat(s -> s != null && s.startsWith("UPDATE"))))
                .thenReturn(update);
        when(c.prepareStatement(argThat(s -> s != null && s.startsWith("INSERT"))))
                .thenReturn(insert);
        when(update.executeUpdate()).thenReturn(0);   // 还没有检查点
        when(insert.executeUpdate()).thenReturn(1);

        new EtlCheckpoint(DB).write(c, "etl_fact_observation", "b1", "1932538", 1_932_538L);

        verify(update).executeUpdate();
        verify(insert).executeUpdate();
        verify(update).setString(1, "1932538");
        verify(insert).setString(3, "1932538");
    }

    @Test
    @DisplayName("已有检查点时只 UPDATE，不再 INSERT（唯一键会撞）")
    void writeOnlyUpdatesWhenExists() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement update = mock(PreparedStatement.class);
        when(c.prepareStatement(argThat(s -> s != null && s.startsWith("UPDATE"))))
                .thenReturn(update);
        when(update.executeUpdate()).thenReturn(1);   // 命中一条

        new EtlCheckpoint(DB).write(c, "etl_fact_observation", "b1", "2000000", 2_000_000L);

        verify(update).executeUpdate();
        verify(c, never()).prepareStatement(argThat(s -> s != null && s.startsWith("INSERT")));
    }

    @Test
    @DisplayName("装载完成必须清除检查点——留着会让下次同批重跑跳过全部数据")
    void clearDeletesByTaskAndBatch() throws Exception {
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(c.prepareStatement(anyString())).thenReturn(ps);

        new EtlCheckpoint(DB).clear(c, "etl_fact_observation", "full-20261101");

        verify(ps).executeUpdate();
        verify(ps).setString(1, "etl_fact_observation");
        verify(ps).setString(2, "full-20261101");
    }

    @Test
    @DisplayName("FactLabLoader 的 clear 之后必须 commit——autoCommit=false 时否则残留检查点")
    void factLabCommitsAfterClearingCheckpoint() throws Exception {
        // 【这是实测踩到的缺陷，不是假想】
        // FactLabLoader 外层连接是 autoCommit=false。初版 clear 后没 commit，
        // 连接关闭时 DELETE 被回滚，检查点留在最后一批的位置上。
        // 后果极隐蔽：下次同批重跑认为「已跑到 cursor=X」而从 X 之后开始，
        // 前面全部数据被静默跳过，而对账依然通过（分母按同一游标算）。
        // A 院实跑残留 cursor=5735213 / loaded=76,262 就是这么来的。
        //
        // 这里扫源码钉住「clear 之后紧跟 commit」，因为行为无法用单测复现：
        // 正确性依赖于连接状态（autoCommit），而那是装载器在别处设的。
        String src = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/com/ccr/core/FactLabLoader.java"));
        int clearAt = src.indexOf("checkpoint.clear(");
        assertTrue(clearAt > 0, "FactLabLoader 应当调用 checkpoint.clear 清掉已完成的检查点");
        String after = src.substring(clearAt, Math.min(src.length(), clearAt + 200));
        assertTrue(after.contains("c.commit()"),
                "clear 之后必须 commit，否则 autoCommit=false 的连接关闭时会把 DELETE 回滚，"
                        + "残留的检查点会让下次重跑静默跳过全部数据。实际后续代码: " + after);
    }
}
