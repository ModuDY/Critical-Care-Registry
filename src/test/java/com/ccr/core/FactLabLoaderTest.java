package com.ccr.core;

import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class FactLabLoaderTest {

    @Test
    @DisplayName("MySQL：单条 STG 检验完整写入事实并对账平衡")
    void loadsAndReconcilesMysqlBatch() throws Exception {
        Fixture f = new Fixture(true, true);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        assertEquals(1, rec.sourceValidCount());
        assertEquals(1, rec.loadedCount());
        assertEquals(0, rec.filteredCount());
        assertEquals(0, rec.quarantinedCount());
        verify(f.insert).addBatch();
        verify(f.insert).executeBatch();
        verify(f.insert).setLong(1, 11L);
        verify(f.insert).setLong(2, 22L);
        verify(f.insert).setLong(3, 33L);
        verify(f.insert).setString(12, "creatinine");
        // commit 至少两次：每批数据提交一次 + 清除检查点后再提交一次。
        // 后者不是冗余：外层连接 autoCommit=false，clear 的 DELETE 不提交
        // 会在连接关闭时被回滚，残留的检查点会让下次重跑静默跳过全部数据。
        verify(f.connection, atLeast(2)).commit();
        verify(f.connection, never()).rollback();
        assertTrue(f.sql.stream().anyMatch(s -> s.contains("id > ?") && s.endsWith("LIMIT 5000")));
        assertTrue(f.sql.stream().noneMatch(s -> s.contains("ROWNUM")));
    }

    @Test
    @DisplayName("DM：使用有序子查询加 ROWNUM 分页，业务结果与 MySQL 一致")
    void loadsAndReconcilesDmBatch() throws Exception {
        Fixture f = new Fixture(false, true);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        assertEquals(1, rec.loadedCount());
        assertTrue(f.sql.stream().anyMatch(s -> s.contains("ORDER BY id")
                && s.contains("ROWNUM <= 5000")));
        assertTrue(f.sql.stream().noneMatch(s -> s.contains("LIMIT 5000")));
    }

    @Test
    @DisplayName("源批次非空但 lab 字典为空时失败，不删除旧事实")
    void missingItemDictionaryFailsBeforeDelete() throws Exception {
        Fixture f = new Fixture(true, false);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load("20261101"));

        assertTrue(ex.getMessage().contains("source_module=lab"));
        assertTrue(f.sql.stream().noneMatch(s -> s.startsWith("DELETE FROM")));
        verify(f.insert, never()).addBatch();
    }

    /** 小型 JDBC 替身：验证 SQL 流程，不冒充真实数据库兼容性或性能测试。 */
    private static final class Fixture {
        private final Connection connection = mock(Connection.class);
        private final PreparedStatement count = mock(PreparedStatement.class);
        private final PreparedStatement encounters = mock(PreparedStatement.class);
        private final PreparedStatement items = mock(PreparedStatement.class);
        private final PreparedStatement delete = mock(PreparedStatement.class);
        private final PreparedStatement source = mock(PreparedStatement.class);
        private final PreparedStatement insert = mock(PreparedStatement.class);
        private final List<String> sql = new ArrayList<>();
        private final FactLabLoader loader;

        private Fixture(boolean mysql, boolean withItem) throws SQLException {
            DataSource ds = mock(DataSource.class);
            when(ds.getConnection()).thenReturn(connection);

            ResultSet countRs = mock(ResultSet.class);
            when(countRs.next()).thenReturn(true);
            when(countRs.getLong(1)).thenReturn(1L);
            when(count.executeQuery()).thenReturn(countRs);

            ResultSet encounterRs = mock(ResultSet.class);
            when(encounterRs.next()).thenReturn(true, false);
            when(encounterRs.getString("in_hospital_serial_no")).thenReturn("serial-1");
            when(encounterRs.getLong("patient_id")).thenReturn(11L);
            when(encounterRs.getLong("encounter_id")).thenReturn(22L);
            when(encounters.executeQuery()).thenReturn(encounterRs);

            ResultSet itemRs = mock(ResultSet.class);
            if (withItem) {
                when(itemRs.next()).thenReturn(true, false);
                when(itemRs.getString("item_code")).thenReturn("creatinine");
                when(itemRs.getLong("id")).thenReturn(33L);
            } else {
                when(itemRs.next()).thenReturn(false);
            }
            when(items.executeQuery()).thenReturn(itemRs);

            when(delete.executeUpdate()).thenReturn(0);
            ResultSet sourceRs = mock(ResultSet.class);
            when(sourceRs.next()).thenReturn(true, false, false);
            when(sourceRs.getLong("id")).thenReturn(1L);
            when(sourceRs.getString("src_record_id")).thenReturn("src-1");
            when(sourceRs.getString("in_hospital_serial_no")).thenReturn("serial-1");
            when(sourceRs.getString("lis_item_code")).thenReturn("creatinine");
            when(sourceRs.getString("lis_item_result")).thenReturn("<0.01");
            when(sourceRs.getString("lis_item_unit")).thenReturn("mg/L");
            when(sourceRs.getTimestamp("check_time"))
                    .thenReturn(Timestamp.from(Instant.parse("2026-10-31T01:02:03Z")));
            when(source.executeQuery()).thenReturn(sourceRs);
            when(insert.executeBatch()).thenReturn(new int[]{1});

            when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
                String statement = invocation.getArgument(0);
                sql.add(statement);
                // 「源侧已删除」的计数必须单独给出 0：本用例的数据里没有已删除行。
                // 若与总行数共用同一个替身（恒返回 1），对账会凭空多出 1 行过滤，
                // 于是报「入仓比源有效数多 1 行」——一个看起来像重复写入、
                // 实际只是测试替身串线的假故障。
                if (statement.contains("src_del_flag <")) {
                    ResultSet noneDeleted = mock(ResultSet.class);
                    when(noneDeleted.next()).thenReturn(true);
                    when(noneDeleted.getLong(1)).thenReturn(0L);
                    PreparedStatement p = mock(PreparedStatement.class);
                    when(p.executeQuery()).thenReturn(noneDeleted);
                    return p;
                }
                if (statement.startsWith("SELECT COUNT(*)")) {
                    return count;
                }
                // 检查点：本用例模拟「全新装载」，查不到检查点即从头开始。
                // 单独给替身而不是走通用分支，因为它的返回值语义不同（游标字符串）。
                if (statement.contains("job_etl_checkpoint")) {
                    PreparedStatement p = mock(PreparedStatement.class);
                    if (statement.startsWith("SELECT")) {
                        ResultSet noCheckpoint = mock(ResultSet.class);
                        when(noCheckpoint.next()).thenReturn(false);
                        when(p.executeQuery()).thenReturn(noCheckpoint);
                    } else {
                        when(p.executeUpdate()).thenReturn(0);
                    }
                    return p;
                }
                if (statement.contains("map_encounter")) {
                    return encounters;
                }
                if (statement.contains("source_module = 'lab'")) {
                    return items;
                }
                if (statement.startsWith("DELETE FROM")) {
                    return delete;
                }
                if (statement.contains("stg_patient_info_lis_item")
                        && statement.contains("id > ?")) {
                    return source;
                }
                // 主键改为只含业务键后，装载器用 REPLACE 做幂等覆盖
                if (statement.startsWith("INSERT INTO")
                        || statement.startsWith("REPLACE INTO")) {
                    return insert;
                }
                return fail("未预期的 SQL: " + statement);
            });
            loader = new FactLabLoader(() -> ds, "research_test", mysql);
        }
    }
}
