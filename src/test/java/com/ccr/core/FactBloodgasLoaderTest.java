package com.ccr.core;

import com.ccr.derived.SofaItemCodes;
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
 * {@link FactBloodgasLoader} 的用例。
 *
 * <p>最要紧的一条是对账口径：源总数必须覆盖整个批次（含不在取数范围的面板项），
 * 否则 122 万行非取数项会既不进任一桶也不出现在原因里，等式永远差一截。
 */
class FactBloodgasLoaderTest {

    private static final long SRC_PATIENT = 1845642951340900353L;

    @Test
    @DisplayName("MySQL：面板项按停留窗口归属并写入")
    void loadsPanelItemMysql() throws Exception {
        Fixture f = new Fixture(true, true);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        assertEquals(1, rec.loadedCount());
        verify(f.insert).setLong(1, 1001L);
        verify(f.insert).setLong(2, 2001L);
        verify(f.insert).setLong(3, 3001L);
        verify(f.insert).setLong(4, 501L);
        assertTrue(f.sql.stream().anyMatch(s -> s.contains("id > ?") && s.endsWith("LIMIT 5000")));
    }

    @Test
    @DisplayName("DM：用 ROWNUM 分页")
    void loadsPanelItemDm() throws Exception {
        Fixture f = new Fixture(false, true);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        assertTrue(f.sql.stream().anyMatch(s -> s.contains("ORDER BY id")
                && s.contains("ROWNUM <= 5000")));
    }

    @Test
    @DisplayName("面板外项计入「明确过滤」，不让差额悬空")
    void outOfPanelCountedAsFiltered() throws Exception {
        // 源批次 100 行，面板三项占 1 行（替身只喂 1 行源数据），
        // 其余 99 行属面板外 → 必须计入过滤而非消失
        Fixture f = new Fixture(true, true, 100L, 1L);

        Reconciliation rec = f.loader.load("20261101");

        assertTrue(rec.balanced(), rec.describeImbalance());
        assertEquals(100, rec.sourceValidCount());
        assertTrue(rec.filteredCount() >= 99,
                "面板外 99 行必须出现在过滤数里，实得 " + rec.filteredCount());
        assertTrue(rec.reasons().stream().anyMatch(r -> r.contains("不在本层取数范围")));
    }

    @Test
    @DisplayName("dim_item(abs) 缺取数项时直接失败，不写进空维度")
    void missingDimItemFails() throws Exception {
        Fixture f = new Fixture(true, false);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load("20261101"));

        // 断言「点名了缺哪个编码」而不是笼统说 dim_item 为空：
        // 只有说清缺哪一项，值班的人才知道是字典没同步还是同步漏了某一项
        assertTrue(ex.getMessage().contains(SofaItemCodes.PAO2)
                        || ex.getMessage().contains("dim_item"),
                "异常须指明缺失的具体编码，实得: " + ex.getMessage());
        assertTrue(f.sql.stream().noneMatch(s -> s.startsWith("DELETE FROM")),
                "校验必须早于删除，否则先毁上一批再报错");
        verify(f.insert, never()).addBatch();
    }

    @Test
    @DisplayName("停留表为空时失败")
    void noStaysFails() throws Exception {
        Fixture f = Fixture.withNoStays(true);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load("20261101"));

        assertTrue(ex.getMessage().contains("dim_stay"));
        verify(f.insert, never()).addBatch();
    }

    @Test
    @DisplayName("空批次直接返回")
    void emptyBatch() throws Exception {
        Fixture f = new Fixture(true, true, 0L, 0L);

        Reconciliation rec = f.loader.load("20261101");

        assertEquals(0, rec.sourceValidCount());
        verify(f.insert, never()).addBatch();
    }

    /** 小型 JDBC 替身：验证 SQL 流程与对账，不冒充真实数据库兼容性测试。 */
    private static final class Fixture {
        private final Connection connection = mock(Connection.class);
        private final PreparedStatement totalCount = mock(PreparedStatement.class);
        private final PreparedStatement panelCountStmt = mock(PreparedStatement.class);
        private final PreparedStatement stays = mock(PreparedStatement.class);
        private final PreparedStatement items = mock(PreparedStatement.class);
        private final PreparedStatement delete = mock(PreparedStatement.class);
        private final PreparedStatement source = mock(PreparedStatement.class);
        private final PreparedStatement insert = mock(PreparedStatement.class);
        private final ResultSet stayRs = mock(ResultSet.class);
        private final List<String> sql = new ArrayList<>();
        private final FactBloodgasLoader loader;

        private Fixture(boolean mysql, boolean withItems) throws SQLException {
            this(mysql, withItems, 1L, 1L, true);
        }

        private Fixture(boolean mysql, boolean withItems, long sourceCount, long panelCount)
                throws SQLException {
            this(mysql, withItems, sourceCount, panelCount, true);
        }

        private static Fixture withNoStays(boolean mysql) throws SQLException {
            return new Fixture(mysql, true, 1L, 1L, false);
        }

        private Fixture(boolean mysql, boolean withItems, long sourceCount, long panelCount,
                        boolean hasStays) throws SQLException {
            DataSource ds = mock(DataSource.class);
            when(ds.getConnection()).thenReturn(connection);

            // 两个 COUNT：整批总数与面板三项数
            ResultSet totalRs = mock(ResultSet.class);
            when(totalRs.next()).thenReturn(true);
            when(totalRs.getLong(1)).thenReturn(sourceCount);
            when(totalCount.executeQuery()).thenReturn(totalRs);

            ResultSet panelRs = mock(ResultSet.class);
            when(panelRs.next()).thenReturn(true);
            when(panelRs.getLong(1)).thenReturn(panelCount);
            when(panelCountStmt.executeQuery()).thenReturn(panelRs);

            when(stayRs.next()).thenReturn(hasStays, false);
            when(stayRs.getLong("stay_id")).thenReturn(1001L);
            when(stayRs.getLong("patient_id")).thenReturn(2001L);
            when(stayRs.getLong("encounter_id")).thenReturn(3001L);
            when(stayRs.getString("src_stay_id")).thenReturn(Long.toString(SRC_PATIENT));
            when(stayRs.getTimestamp("in_depart_time"))
                    .thenReturn(Timestamp.from(Instant.parse("2025-01-01T00:00:00Z")));
            when(stayRs.getTimestamp("out_depart_time"))
                    .thenReturn(Timestamp.from(Instant.parse("2025-01-31T00:00:00Z")));
            when(stays.executeQuery()).thenReturn(stayRs);

            ResultSet itemRs = mock(ResultSet.class);
            if (withItems) {
                when(itemRs.next()).thenReturn(true, true, true, false);
                when(itemRs.getString("item_code"))
                        .thenReturn(SofaItemCodes.PAO2, SofaItemCodes.FIO2_BLOODGAS, "505845");
                when(itemRs.getLong("id")).thenReturn(501L, 502L, 503L);
            } else {
                when(itemRs.next()).thenReturn(false);
            }
            when(items.executeQuery()).thenReturn(itemRs);

            when(delete.executeUpdate()).thenReturn(0);

            ResultSet sourceRs = mock(ResultSet.class);
            when(sourceRs.next()).thenReturn(true, false, false);
            when(sourceRs.getLong("id")).thenReturn(1L);
            when(sourceRs.getString("src_record_id")).thenReturn("src-1");
            when(sourceRs.getString("src_patient_id")).thenReturn(Long.toString(SRC_PATIENT));
            when(sourceRs.getInt("abs_patient_count")).thenReturn(1);
            when(sourceRs.getString("src_abs_record_id")).thenReturn("rec-no-1");
            when(sourceRs.getString("item_code")).thenReturn(SofaItemCodes.PAO2);
            when(sourceRs.getString("item_value")).thenReturn("95");
            when(sourceRs.getString("item_unit")).thenReturn("mmHg");
            when(sourceRs.getTimestamp("sample_time"))
                    .thenReturn(Timestamp.from(Instant.parse("2025-01-10T00:00:00Z")));
            when(source.executeQuery()).thenReturn(sourceRs);
            when(insert.executeBatch()).thenReturn(new int[]{1});

            when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
                String statement = invocation.getArgument(0);
                sql.add(statement);
                // 消费水位线：读取返回「从未消费」，MIN 查询返回「无数据」。
                // 两者都必须精确匹配 —— 桩放宽成「所有 SELECT 都通过」
                // 会让遗漏的查询再也暴露不出来。
                if (statement.contains("job_etl_watermark")) {
                    PreparedStatement wm = mock(PreparedStatement.class);
                    ResultSet wmRs = mock(ResultSet.class);
                    when(wmRs.next()).thenReturn(false);
                    when(wm.executeQuery()).thenReturn(wmRs);
                    return wm;
                }
                if (statement.contains("MIN(load_batch)")) {
                    PreparedStatement mn = mock(PreparedStatement.class);
                    ResultSet mnRs = mock(ResultSet.class);
                    when(mnRs.next()).thenReturn(false);
                    when(mn.executeQuery()).thenReturn(mnRs);
                    return mn;
                }
                if (statement.startsWith("SELECT COUNT(*)") && statement.contains("item_code IN")) {
                    return panelCountStmt;
                }
                if (statement.startsWith("SELECT COUNT(*)")) {
                    return totalCount;
                }
                if (statement.contains("dim_stay")) {
                    return stays;
                }
                if (statement.contains("dim_item")) {
                    return items;
                }
                if (statement.startsWith("DELETE FROM")) {
                    return delete;
                }
                if (statement.contains("stg_abs_record_item") && statement.contains("id > ?")) {
                    // 【必须对 load_batch 谓词敏感】见 FactScoreLoaderTest 同处说明：
                    // 原判据对「区间取数还是裸等值」不敏感，回退后测试仍绿。
                    if (!statement.contains("load_batch > ?")
                            || !statement.contains("load_batch <= ?")) {
                        return fail("读 STG 必须按区间取数（load_batch > ? AND load_batch <= ?），"
                                + "裸等值只读本批。实际 SQL: " + statement);
                    }
                    return source;
                }
                // 主键改为只含业务键后，装载器用按业务键的 DELETE+INSERT 做幂等覆盖
                // （达梦不支持 REPLACE INTO）
                if (statement.startsWith("INSERT INTO")) {
                    return insert;
                }
                return fail("未预期的 SQL: " + statement);
            });
            loader = new FactBloodgasLoader(() -> ds, "research_test", mysql);
        }
    }
}
