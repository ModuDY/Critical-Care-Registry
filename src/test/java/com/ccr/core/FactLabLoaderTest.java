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

    @Test
    @DisplayName("首次跨批消费只清理当前任务残留，保留历史事实和未关联的有效检验")
    void firstConsumptionPreservesOtherBatches() throws Exception {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL");
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TABLE job_etl_watermark(task_code VARCHAR,src_table VARCHAR,watermark VARCHAR,"
                    + "watermark_type VARCHAR,loaded_count BIGINT,del_flag CHAR,create_time TIMESTAMP,update_time TIMESTAMP)");
            st.execute("CREATE TABLE job_etl_checkpoint(task_code VARCHAR,load_batch VARCHAR,watermark VARCHAR,"
                    + "loaded_count BIGINT,del_flag CHAR,create_time TIMESTAMP,update_time TIMESTAMP)");
            st.execute("CREATE TABLE stg_patient_info_lis_item(id BIGINT,load_batch VARCHAR,src_record_id VARCHAR,"
                    + "in_hospital_serial_no VARCHAR,lis_item_code VARCHAR,lis_item_result VARCHAR,"
                    + "lis_item_unit VARCHAR,check_time TIMESTAMP,src_del_flag CHAR)");
            st.execute("INSERT INTO stg_patient_info_lis_item VALUES"
                    + "(1,'20260101@s0','new','known','L','5','unit','2026-01-01','0'),"
                    + "(2,'20260102@s1','filtered','unknown','L','5','unit','2026-01-02','0'),"
                    + "(3,'20260102@s2','inactive','known','X','5','unit','2026-01-02','0')");
            st.execute("CREATE TABLE map_encounter(in_hospital_serial_no VARCHAR,patient_id INT,match_status VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO map_encounter VALUES('known',1,'matched','0')");
            st.execute("CREATE TABLE dim_encounter(id INT,in_hospital_serial_no VARCHAR,patient_id INT,del_flag CHAR)");
            st.execute("INSERT INTO dim_encounter VALUES(2,'known',1,'0')");
            st.execute("CREATE TABLE dim_item(item_code VARCHAR,id INT,source_module VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO dim_item VALUES('L',3,'lab','0'),('X',4,'lab','1')");
            st.execute("CREATE TABLE fact_lab(patient_id INT,encounter_id INT,item_id INT,check_time TIMESTAMP,"
                    + "store_time TIMESTAMP,item_value DECIMAL,item_json_value VARCHAR,item_unit VARCHAR,raw_value VARCHAR,"
                    + "comparator VARCHAR,parse_status VARCHAR,lis_item_code VARCHAR,source_type VARCHAR,del_flag CHAR,"
                    + "src_record_id VARCHAR,load_batch VARCHAR)");
            st.execute("INSERT INTO fact_lab(src_record_id,load_batch) VALUES('history','20260101'),('partial','20260102')");
            var loader = new FactLabLoader(() -> ds, "PUBLIC", true);
            var rec = loader.load("20260102");
            assertTrue(rec.balanced());
            assertEquals(1, rec.loadedCount());
            assertEquals(2, rec.filteredCount());
            assertEquals(0, loader.load("20260102").loadedCount());
            try (var rs = st.executeQuery("SELECT src_record_id,load_batch FROM fact_lab ORDER BY load_batch")) {
                assertTrue(rs.next());
                assertEquals("history", rs.getString(1));
                assertEquals("20260101", rs.getString(2));
                assertTrue(rs.next());
                assertEquals("new", rs.getString(1));
                assertEquals("20260102", rs.getString(2));
                assertFalse(rs.next());
            }
        }
    }

    /** 小型 JDBC 替身：验证 SQL 流程，不冒充真实数据库兼容性或性能测试。 */
    /**
     * SQL 里的 {@code load_batch} 谓词是不是「区间」——识别两种正确写法。
     *
     * <p>普通表：{@code load_batch > ? AND load_batch <= ?}
     * <br>分片表：{@code (load_batch > ? AND load_batch NOT LIKE ?)
     *             AND (load_batch < ? OR load_batch = ? OR load_batch LIKE ?)}
     *
     * <p>两种都必须有「下界严格大于」与「上界含本批」两个半边。
     * 裸等值 {@code load_batch = ?} 只有上界、没有下界，所以过不了。
     */
    private static boolean isBatchInterval(String sql) {
        boolean strictLower = sql.contains("load_batch > ?");
        boolean upperBound = sql.contains("load_batch <= ?")
                || sql.contains("load_batch < ?")
                || sql.contains("load_batch = ? AND")
                || sql.contains("OR load_batch = ?");
        return strictLower && upperBound;
    }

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
                // 消费水位线读取：空结果集 = 「从未消费过」。
                // 必须精确匹配（不是所有 SELECT 都放行），否则遗漏的查询再也暴露不出来。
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
                    PreparedStatement p = mock(PreparedStatement.class);
                    ResultSet noWatermark = mock(ResultSet.class);
                    when(noWatermark.next()).thenReturn(false);
                    when(p.executeQuery()).thenReturn(noWatermark);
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
                    // 【必须对 load_batch 谓词敏感】原判据只看表名与 id 游标，
                    // 把区间取数改回裸等值时桩照样放行、测试全绿（实测确认过的盲区）。
                    // 详见 FactScoreLoaderTest 同一位置的说明。
                    //
                    // 【但 LIS 这一条不能要求出现 `load_batch <= ?` 的字面量】
                    // 它走的是分片特例 batchRangePredicate()：
                    //   (load_batch > ? AND load_batch NOT LIKE ?)
                    //   AND (load_batch < ? OR load_batch = ? OR load_batch LIKE ?)
                    // 用五个占位符处理 @s<i> 后缀，本来就写不出简单的 `<= ?`。
                    // 初版断言按字面量匹配，结果在这条完全正确的 SQL 上直接失败——
                    // 判据必须认「语义是区间」，不能认「长得像区间」。
                    if (!isBatchInterval(statement)) {
                        return fail("读 STG 必须按区间取数（普通表用 load_batch > ? AND <= ?，"
                                + "分片表用 batchRangePredicate 的五占位符形式），"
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
            loader = new FactLabLoader(() -> ds, "research_test", mysql);
        }
    }
}
