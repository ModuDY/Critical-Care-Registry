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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link FactScoreLoader} 的用例。
 *
 * <p>与 {@link FactLabLoaderTest} 的差别只在归属口径：评分靠停留时间窗，
 * 而一个患者可能有多次停留。其余（分页、对账、幂等）沿用同一套做法。
 */
class FactScoreLoaderTest {

    private static final long SRC_PATIENT = 1845642951340900353L;

    @Test
    @DisplayName("MySQL：单条评分按停留窗口归属并写入事实")
    void loadsSingleScoreMysql() throws Exception {
        Fixture f = new Fixture(true, Stays.SINGLE);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        assertEquals(1, rec.sourceValidCount());
        assertEquals(1, rec.loadedCount());
        verify(f.insert).setLong(1, 1001L);
        verify(f.insert).setLong(2, 2001L);
        verify(f.insert).setLong(3, 3001L);
        verify(f.insert).setString(6, "Z_ICU_GCS");
        verify(f.connection).commit();
        verify(f.connection, never()).rollback();
        assertTrue(f.sql.stream().anyMatch(s -> s.contains("id > ?") && s.endsWith("LIMIT 2000")));
    }

    @Test
    @DisplayName("清理必须分批带 LIMIT——单条 DELETE 会撞 A 院 15 秒窗口")
    void deleteIsChunked() throws Exception {
        // 实测：重跑时本批已有 57 万行，一条 DELETE ... WHERE load_batch=? 直接
        // Socket timeout，整个装载连第一批都进不去。改成带 LIMIT 分批后通过。
        Fixture f = new Fixture(true, Stays.SINGLE);

        f.loader.load("20261101");

        assertTrue(f.sql.stream().anyMatch(s -> s.startsWith("DELETE FROM")
                        && s.contains("LIMIT")),
                "清理必须分批；不带 LIMIT 的 DELETE 在大批上会超时。实际 SQL: "
                        + f.sql.stream().filter(s -> s.startsWith("DELETE")).toList());
    }

    @Test
    @DisplayName("DM：用 ROWNUM 分页，结果与 MySQL 一致")
    void loadsSingleScoreDm() throws Exception {
        Fixture f = new Fixture(false, Stays.SINGLE);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        assertEquals(1, rec.loadedCount());
        assertTrue(f.sql.stream().anyMatch(s -> s.contains("ORDER BY id")
                && s.contains("ROWNUM <= 2000")));
    }

    @Test
    @DisplayName("同一患者两次入 ICU，评分按各自时点归到对的那次停留")
    void routesToCorrectStay() throws Exception {
        // 这是本类相对 FactLabLoader 最关键的一条：用单窗口实现会让
        // 3 月的评分落到 1 月的停留上，行数对得上、归属错。
        Fixture f = new Fixture(true, Stays.TWO);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        // 源行时点是 2025-03-05，应归第二次停留（1002），而非第一次（1001）
        verify(f.insert).setLong(1, 1002L);
        verify(f.insert, never()).setLong(1, 1001L);
    }

    @Test
    @DisplayName("两次停留窗口重叠时隔离，不猜测归属")
    void overlappingQuarantined() throws Exception {
        Fixture f = new Fixture(true, Stays.OVERLAP);

        Reconciliation rec = f.loader.load("20261101");

        assertEquals(1, rec.quarantinedCount(), "歧义必须隔离而非猜一个");
        assertEquals(0, rec.loadedCount());
        assertTrue(rec.reasons().stream().anyMatch(r -> r.contains("归属歧义")),
                "原因须点明歧义，便于裁决维表口径");
    }

    @Test
    @DisplayName("停留表为空时失败，不删除旧事实")
    void noStaysFailsBeforeDelete() throws Exception {
        Fixture f = new Fixture(true, Stays.EMPTY);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load("20261101"));

        assertTrue(ex.getMessage().contains("dim_stay"));
        assertTrue(f.sql.stream().noneMatch(s -> s.startsWith("DELETE FROM")),
                "必须先校验前置，再删旧数据；顺序反了会先毁掉上一批");
        verify(f.insert, never()).addBatch();
    }

    @Test
    @DisplayName("空批次直接返回，不报错")
    void emptyBatchReturnsZero() throws Exception {
        Fixture f = new Fixture(true, Stays.SINGLE, 0L);

        Reconciliation rec = f.loader.load("20261101");

        assertEquals(0, rec.sourceValidCount());
        verify(f.insert, never()).addBatch();
    }

    /** 停留窗口的几种形态 */
    private enum Stays {
        SINGLE, TWO, OVERLAP, EMPTY
    }

    /** 小型 JDBC 替身：验证 SQL 流程，不冒充真实数据库兼容性或性能测试。 */
    private static final class Fixture {
        private final Connection connection = mock(Connection.class);
        private final PreparedStatement count = mock(PreparedStatement.class);
        private final PreparedStatement stays = mock(PreparedStatement.class);
        private final PreparedStatement delete = mock(PreparedStatement.class);
        private final PreparedStatement source = mock(PreparedStatement.class);
        private final PreparedStatement insert = mock(PreparedStatement.class);
        private final List<String> sql = new ArrayList<>();
        private final FactScoreLoader loader;

        private Fixture(boolean mysql, Stays shape) throws SQLException {
            this(mysql, shape, 1L);
        }

        private Fixture(boolean mysql, Stays shape, long sourceCount) throws SQLException {
            DataSource ds = mock(DataSource.class);
            when(ds.getConnection()).thenReturn(connection);

            ResultSet countRs = mock(ResultSet.class);
            when(countRs.next()).thenReturn(true);
            when(countRs.getLong(1)).thenReturn(sourceCount);
            when(count.executeQuery()).thenReturn(countRs);

            ResultSet stayRs = mock(ResultSet.class);
            configureStays(stayRs, shape);
            when(stays.executeQuery()).thenReturn(stayRs);

            when(delete.executeUpdate()).thenReturn(0);

            ResultSet sourceRs = mock(ResultSet.class);
            when(sourceRs.next()).thenReturn(true, false, false);
            when(sourceRs.getLong("id")).thenReturn(1L);
            when(sourceRs.getString("src_record_id")).thenReturn("src-1");
            when(sourceRs.getString("src_patient_id")).thenReturn(Long.toString(SRC_PATIENT));
            when(sourceRs.getString("doc_code")).thenReturn("Z_ICU_GCS");
            // 时点取 2025-03-05：SINGLE 窗口（1/1~1/10）会把它过滤掉，
            // 故 SINGLE 场景单独用 windowTime；TWO/OVERLAP 用这个时点
            when(sourceRs.getTimestamp("record_time")).thenReturn(Timestamp.from(recordAt(shape)));
            when(sourceRs.getTimestamp("store_time"))
                    .thenReturn(Timestamp.from(Instant.parse("2025-03-05T01:00:00Z")));
            when(sourceRs.getString("score_value")).thenReturn("E4VTM3");
            when(sourceRs.getString("score_json_value")).thenReturn(null);
            when(source.executeQuery()).thenReturn(sourceRs);
            when(insert.executeBatch()).thenReturn(new int[]{1});

            when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
                String statement = invocation.getArgument(0);
                sql.add(statement);
                // 【消费水位线读取，返回空结果集 = 「从未消费过」】
                // 这一条必须精确匹配而不是顺手放行：桩的职责是「只接受预期的 SQL」，
                // 放宽成「所有 SELECT 都通过」会让遗漏的查询再也暴露不出来。
                // ConsumeStart 推导首次起点时查「STG 最早现存批次」。
                // 返回空结果 = 视为无数据，从 OF_FIRST 起（本测试不关心该值）。
                if (statement.contains("MIN(load_batch)")) {
                    PreparedStatement p2 = mock(PreparedStatement.class);
                    ResultSet noMin = mock(ResultSet.class);
                    when(noMin.next()).thenReturn(false);
                    when(p2.executeQuery()).thenReturn(noMin);
                    return p2;
                }
                if (statement.contains("job_etl_watermark")) {
                    // 空结果集 = 「从未消费过」，ConsumeStart 会退化为从最早批次读起
                    PreparedStatement wm = mock(PreparedStatement.class);
                    ResultSet wmRs = mock(ResultSet.class);
                    when(wmRs.next()).thenReturn(false);
                    when(wm.executeQuery()).thenReturn(wmRs);
                    return wm;
                }
                if (statement.startsWith("SELECT COUNT(*)")) {
                    return count;
                }
                if (statement.contains("dim_stay")) {
                    return stays;
                }
                if (statement.startsWith("DELETE FROM")) {
                    return delete;
                }
                // 【这个分支必须对 load_batch 谓词敏感】
                //
                // 原判据是 `contains("stg_doc_record_score") && contains("id > ?")`，
                // 它对「读 STG 用的是区间还是裸等值」完全不敏感：
                // 把 `load_batch > ? AND load_batch <= ?` 改回 `load_batch = ?`，
                // 桩照样放行、mock 照样返回行、对账照样平衡 —— 测试全绿。
                // 实测确认过这个盲区（静态门禁拦住了，单测没拦住）。
                //
                // 所以这里要求同时出现区间上界 `load_batch <= ?`。
                // 它一旦缺失就直接 fail，把「回退成裸等值」变成编译期之后立刻可见的红。
                if (statement.contains("stg_doc_record_score") && statement.contains("id > ?")) {
                    if (!statement.contains("load_batch > ?")
                            || !statement.contains("load_batch <= ?")) {
                        return fail("读 STG 必须按区间取数（load_batch > ? AND load_batch <= ?），"
                                + "裸等值只读本批，跨天跳批时那批数据会永久搁浅。实际 SQL: "
                                + statement);
                    }
                    return source;
                }
                // 事实表主键改为只含业务键后，装载器用按业务键的 DELETE+INSERT 做幂等覆盖
                // （达梦不支持 REPLACE INTO；详见 FactScoreLoader.insertChunk 与
                // FactPrimaryKeyTest 的说明）
                if (statement.startsWith("INSERT INTO")) {
                    return insert;
                }
                return fail("未预期的 SQL: " + statement);
            });
            loader = new FactScoreLoader(() -> ds, "research_test", mysql);
        }

        /** 各场景的评分时点：SINGLE 落在唯一窗口内，TWO/OVERLAP 取第二段覆盖 */
        private static Instant recordAt(Stays shape) {
            return switch (shape) {
                case SINGLE, EMPTY -> Instant.parse("2025-01-05T00:00:00Z");
                case TWO, OVERLAP -> Instant.parse("2025-03-05T00:00:00Z");
            };
        }

        private static void configureStays(ResultSet rs, Stays shape) throws SQLException {
            switch (shape) {
                case EMPTY -> when(rs.next()).thenReturn(false);
                case SINGLE -> {
                    when(rs.next()).thenReturn(true, false);
                    when(rs.getLong("stay_id")).thenReturn(1001L);
                    when(rs.getLong("patient_id")).thenReturn(2001L);
                    when(rs.getLong("encounter_id")).thenReturn(3001L);
                    when(rs.getString("src_stay_id")).thenReturn(Long.toString(SRC_PATIENT));
                    when(rs.getTimestamp("in_depart_time"))
                            .thenReturn(Timestamp.from(Instant.parse("2025-01-01T00:00:00Z")));
                    when(rs.getTimestamp("out_depart_time"))
                            .thenReturn(Timestamp.from(Instant.parse("2025-01-10T00:00:00Z")));
                }
                case TWO -> {
                    when(rs.next()).thenReturn(true, true, false);
                    when(rs.getLong("stay_id")).thenReturn(1001L, 1002L);
                    when(rs.getLong("patient_id")).thenReturn(2001L, 2001L);
                    when(rs.getLong("encounter_id")).thenReturn(3001L, 3002L);
                    when(rs.getString("src_stay_id"))
                            .thenReturn(Long.toString(SRC_PATIENT), Long.toString(SRC_PATIENT));
                    when(rs.getTimestamp("in_depart_time")).thenReturn(
                            Timestamp.from(Instant.parse("2025-01-01T00:00:00Z")),
                            Timestamp.from(Instant.parse("2025-03-01T00:00:00Z")));
                    when(rs.getTimestamp("out_depart_time")).thenReturn(
                            Timestamp.from(Instant.parse("2025-01-10T00:00:00Z")),
                            Timestamp.from(Instant.parse("2025-03-10T00:00:00Z")));
                }
                case OVERLAP -> {
                    when(rs.next()).thenReturn(true, true, false);
                    when(rs.getLong("stay_id")).thenReturn(1001L, 1002L);
                    when(rs.getLong("patient_id")).thenReturn(2001L, 2001L);
                    when(rs.getLong("encounter_id")).thenReturn(3001L, 3002L);
                    when(rs.getString("src_stay_id"))
                            .thenReturn(Long.toString(SRC_PATIENT), Long.toString(SRC_PATIENT));
                    // 两段都覆盖 2025-03-05
                    when(rs.getTimestamp("in_depart_time")).thenReturn(
                            Timestamp.from(Instant.parse("2025-01-01T00:00:00Z")),
                            Timestamp.from(Instant.parse("2025-03-01T00:00:00Z")));
                    when(rs.getTimestamp("out_depart_time")).thenReturn(
                            Timestamp.from(Instant.parse("2025-03-20T00:00:00Z")),
                            Timestamp.from(Instant.parse("2025-03-10T00:00:00Z")));
                }
            }
        }
    }
}
