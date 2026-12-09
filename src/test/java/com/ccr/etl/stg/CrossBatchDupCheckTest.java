package com.ccr.etl.stg;

import com.ccr.etl.EtlWatermark;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨批重复自检的判据（{@link StgExtractor#checkCrossBatchDuplication}）。
 *
 * <p><b>这个测试守的是我自己写错的第一版。</b>初版判据是行数算术：
 * <pre>
 *   if (全表行数 &gt; (全表行数 - 本批行数) + 本次入仓行数) → 报重复
 * </pre>
 * 它在代码里<b>恒为假</b>，因为该方法在 {@code deleteBatch} 之后、
 * {@code insertInChunksDetailed} 之后执行，此刻本批在表里的行
 * = 刚删完（0）+ 刚插入（loaded），即 {@code 本批行数 ≡ loaded}。
 * 代入后不等式化作 {@code total &gt; total}。
 *
 * <p>与对账里那个 {@code sourceTotal = loaded + filtered + quarantined} 是同一类错误：
 * <b>要判的是存在性，分母却来自分子</b>。那次的教训写在 {@code extractShard} 注释里，
 * 这是它的第二次现形，所以这里用 H2 真跑 SQL 把正确判据钉住。
 *
 * <p><b>为什么必须真跑 SQL 而不是断言拼串：</b>这个判据的三种失效形态都是
 * 「语法合法但语义错」，静态断言看不出来：
 * <ul>
 *   <li>不排除本批 → 每个 id 都跟自己匹配，<b>恒报重复</b>（100% 误报，告警随即被无视）</li>
 *   <li>取下界时用 {@code >=} → 把水位线那一批本身也算进去，报出并不存在的重复</li>
 *   <li>下界方向写反 → 恰恰漏掉真正有害的那一类（已消费之后又写了一遍）</li>
 * </ul>
 */
class CrossBatchDupCheckTest {

    private JdbcDataSource ds;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dup" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
    }

    private Connection conn() throws SQLException {
        Connection c = ds.getConnection();
        c.setAutoCommit(true);
        return c;
    }

    private void createTables(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            // 与 009_stg_advice_tube_patient.sql 的键结构一致：
            // 唯一键含 load_batch，所以同一 src_record_id 可以跨批共存而不报错。
            st.execute("CREATE TABLE stg_patient_info ("
                    + " src_record_id VARCHAR(64) NOT NULL, load_batch VARCHAR(32) NOT NULL,"
                    + " CONSTRAINT uq_stg_patient_src UNIQUE (src_record_id, load_batch))");
            st.execute("CREATE TABLE job_etl_watermark ("
                    + " task_code VARCHAR(64) NOT NULL, src_table VARCHAR(128) NOT NULL,"
                    + " watermark VARCHAR(64), watermark_type VARCHAR(32),"
                    + " loaded_count BIGINT DEFAULT 0, del_flag CHAR(1) DEFAULT '0',"
                    + " create_time TIMESTAMP, update_time TIMESTAMP,"
                    + " CONSTRAINT uq_wm UNIQUE (task_code, src_table))");
        }
    }

    private void put(Connection c, String srcId, String batch) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO stg_patient_info (src_record_id, load_batch) VALUES (?, ?)")) {
            ps.setString(1, srcId);
            ps.setString(2, batch);
            ps.executeUpdate();
        }
    }

    private void setConsumed(Connection c, String task, String table, String batch)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO job_etl_watermark"
                        + " (task_code, src_table, watermark, watermark_type, del_flag)"
                        + " VALUES (?, ?, ?, 'load_batch', '0')")) {
            ps.setString(1, task);
            ps.setString(2, table);
            ps.setString(3, batch);
            ps.executeUpdate();
        }
    }

    /**
     * 自检的判据，<b>直接调生产代码的 SQL</b>（{@link StgExtractor#dupProbeSql}）。
     *
     * <p>不在这里抄一份：抄了之后主代码把条件改错、测试照样绿，
     * 那正是这个测试要防的事（初版的行数算术判据恒为假，当时也没有测试能发现）。
     */
    private boolean existsAfterConsumed(Connection c, String srcId, String batch,
                                        String consumedBefore) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                StgExtractor.dupProbeSql("stg_patient_info"))) {
            ps.setString(1, srcId);
            ps.setString(2, consumedBefore);
            ps.setString(3, batch);
            ps.setString(4, batch + "@s%");
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** 旧判据（行数算术），用来证明它恒为假——留着防止有人改回去 */
    private boolean rowArithmeticSaysDup(long total, long thisBatch, long loaded) {
        long before = total - thisBatch;
        return total > before + loaded;
    }

    @Test
    @DisplayName("旧判据恒为假：本批行数等于 loaded 时，不等式两边永远相等")
    void rowArithmeticIsTautology() {
        // 现场实测量级：观测表 1,753 万行，12-09 批写入 1,003 万行
        long total = 17_534_667L;
        long loaded = 10_034_667L;
        assertFalse(rowArithmeticSaysDup(total, loaded, loaded),
                "本批行数 = loaded 是抽取后的必然结果（删完再插），"
                        + "此时 total > (total - loaded) + loaded 即 total > total，恒假");
        // 就算真有一行重复，这个判据也看不出来
        assertFalse(rowArithmeticSaysDup(total + 1, loaded, loaded),
                "多出 1 行时旧判据仍为假 —— 它对重复完全不敏感");
    }

    @Test
    @DisplayName("真实重复：本批的 id 在消费水位线之后的历史批里也有一份 → 必须报")
    void duplicateAfterConsumedIsDetected() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            // 下游已消费到 20261207
            setConsumed(c, "etl_core_dims", "stg_patient_info", "20261207");
            // p1 在 20261208 已经有了一份（已消费）
            put(c, "p1", "20261208");
            // 本批 20261209 又抽到了同一行 —— 这才是重复抽取
            put(c, "p1", "20261209");

            assertTrue(existsAfterConsumed(c, "p1", "20261209", "20261207"),
                    "已消费过的 p1 又出现在本批，事实层按区间取数会把它双倍搬入");
        }
    }

    @Test
    @DisplayName("正常补搬不算重复：搁浅批被补搬时，同一 id 本就会出现在两个批里")
    void strandedBackfillIsNotDuplicate() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            // 12-08 那批搁浅了，下游从未消费过（水位线为空 → 自检会跳过，见下一条用例）。
            // 假设后续正常消费到 20261208，然后 20261209 补搬时又带上同一行：
            // 这一行在 20261208 里，但 20261208 <= 水位线 20261208，不在「水位线之后」。
            setConsumed(c, "etl_core_dims", "stg_patient_info", "20261208");
            put(c, "p1", "20261208");
            put(c, "p1", "20261209");

            assertFalse(existsAfterConsumed(c, "p1", "20261209", "20261208"),
                    "水位线那一批本身（20261208）是消费者已经读过的范围边界，"
                            + "不能把它算成「之后」——否则每次补搬都误报，告警随即被无视");
        }
    }

    @Test
    @DisplayName("不排除本批会 100% 误报：本批的行必然匹配到自己")
    void forgettingToExcludeOwnBatchYieldsFalsePositive() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            setConsumed(c, "etl_core_dims", "stg_patient_info", "20261207");
            put(c, "p1", "20261209");

            // 正确判据：排除本批后，p1 只存在于本批 → 不算重复
            assertFalse(existsAfterConsumed(c, "p1", "20261209", "20261207"),
                    "p1 只在本批里，不是重复");

            // 漏掉「排除本批」这个条件时的样子（去掉 NOT 子句）
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT 1 FROM stg_patient_info"
                            + " WHERE src_record_id = ? AND load_batch > ? LIMIT 1")) {
                ps.setString(1, "p1");
                ps.setString(2, "20261207");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next(),
                            "不排除本批时每一行都命中自己 —— 这就是「每天必现的假告警」");
                }
            }
        }
    }

    @Test
    @DisplayName("分片批号：本片的 @s0 不能和别的片的 @s1 互相当成对方的历史")
    void shardBatchExcludesItsOwnShardOnly() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            setConsumed(c, "etl_stg_lis", "stg_patient_info", "20261207");
            // 同一批号的三片各有一份同一 id（LIS 三片筛的是不同 code，
            // 但补搬/重跑可能让同一 id 落在不同片的批号下）
            put(c, "p1", "20261209@s0");
            put(c, "p1", "20261209@s1");

            assertTrue(existsAfterConsumed(c, "p1", "20261209@s0", "20261207"),
                    "s0 那批抽的 id 在 s1 那批里也有 —— 对 s0 而言这是跨批重复，"
                            + "因为 s0 的区间取数不会读到 s1 的行，事实层会看到两份");
        }
    }

    @Test
    @DisplayName("尚无消费水位线时不能判：升级首跑还没消费过，无从定义「之后」")
    void nullConsumedMeansSkip() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            put(c, "p1", "20261208");
            put(c, "p1", "20261209");

            // 水位线为 null（从未消费）→ 生产代码直接跳过，不查 SQL。
            // 这里钉住「为什么不查」：查了就会把搁浅补搬必然报成重复。
            EtlWatermark wm = new EtlWatermark("public");
            assertNull(wm.readMinConsumed(c, "stg_patient_info"),
                    "没有消费记录时必须返回 null，而不是空串或 0 —— "
                            + "空串会被误当成「从最早开始」，0 会被误当成「已消费」");
        }
    }

    @Test
    @DisplayName("跨任务取最落后：一张 STG 被两个下游读，最慢的那个决定「有没有未消费区间」")
    void minConsumedTakesSlowestConsumer() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            // stg_patient_info 同时被维度任务和别的任务消费，各自推进
            setConsumed(c, "etl_core_dims", "stg_patient_info", "20261209");
            setConsumed(c, "etl_other", "stg_patient_info", "20261207");

            EtlWatermark wm = new EtlWatermark("public");
            assertEquals("20261207", wm.readMinConsumed(c, "stg_patient_info"),
                    "etl_other 只读到 20261207，那段数据对它仍是未消费的。"
                            + "取最大会让自检把「etl_other 还没读的 20261208 批」"
                            + "错当成已消费范围，从而漏报真正的重复");
        }
    }
}
