package com.ccr.core;

import com.ccr.etl.EtlWatermark;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 方向 C（消费水位线）的端到端验证：跨批搁浅能否被顺带消费。
 *
 * <p><b>这个测试守的是 2026-12-09 事故那个确切形态：</b>
 * <pre>
 *  12-08 批：STG 抽取成功（4,197 行患者进 STG）
 *           下游任务被 skipStaleBatch 整批置 skipped
 *  12-09 批：STG 只抽到 8 行
 *           下游按 `load_batch='20261209'` 读 → 只看到 8 行
 *  → dim_patient 永远停在 8 行，4,197 行躺在 STG 里，两侧对账都显示通过
 * </pre>
 *
 * <p>改成区间取数后，12-09 的下游应读到 4,197 + 8 = 4,205 行，
 * 消费水位线推进到 20261209，且<b>再跑一次不会重复</b>（幂等）。
 *
 * <p><b>为什么用 H2 而不是只做静态断言：</b>
 * 这个改动的失效方式是「SQL 语义写错但语法合法」——例如把 {@code >} 写成 {@code >=}
 * 会重复消费，把区间方向写反会读不到数据。静态断言看不出这些，
 * 只有真跑一遍 SQL 才能钉住。H2 用 {@code MODE=MySQL}，方言与生产一致到本测试够用的程度。
 */
class ConsumeWatermarkTest {

    private JdbcDataSource source;
    private static final String DB = "public";

    @BeforeEach
    void setUp() {
        // 每个用例独立库，避免互相污染
        source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:consume" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
    }

    private Connection conn() throws SQLException {
        Connection c = source.getConnection();
        c.setAutoCommit(true);
        return c;
    }

    /** 建 STG 与水位线表（与 019 的列契约一致，只留本测试用到的列） */
    private void createTables(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE stg_patient_info ("
                    + " src_record_id VARCHAR(64), load_batch VARCHAR(32))");
            st.execute("CREATE TABLE job_etl_watermark ("
                    + " task_code VARCHAR(64) NOT NULL, src_table VARCHAR(128) NOT NULL,"
                    + " watermark VARCHAR(64), watermark_type VARCHAR(32),"
                    + " loaded_count BIGINT DEFAULT 0, del_flag CHAR(1) DEFAULT '0',"
                    + " create_time TIMESTAMP, update_time TIMESTAMP,"
                    + " CONSTRAINT uq_wm UNIQUE (task_code, src_table))");
        }
    }

    private void insertPatient(Connection c, String srcId, String batch) throws SQLException {
        try (var ps = c.prepareStatement(
                "INSERT INTO stg_patient_info (src_record_id, load_batch) VALUES (?, ?)")) {
            ps.setString(1, srcId);
            ps.setString(2, batch);
            ps.executeUpdate();
        }
    }

    /** 复现事故现场：12-08 有 3 行、12-09 有 1 行，下游此前从未消费过 */
    private void seedAccident(Connection c) throws SQLException {
        insertPatient(c, "p1", "20261208");
        insertPatient(c, "p2", "20261208");
        insertPatient(c, "p3", "20261208");
        insertPatient(c, "p4", "20261209");
    }

    /** 按方向 C 的口径读 STG：> 已消费、<= 本批 */
    private int readRange(Connection c, String from, String batch) throws SQLException {
        try (var ps = c.prepareStatement(
                "SELECT COUNT(*) FROM stg_patient_info"
                        + " WHERE load_batch > ? AND load_batch <= ?")) {
            ps.setString(1, from);
            ps.setString(2, batch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    @Test
    @DisplayName("首次消费：水位线为空时应从最早批次读起，把搁浅的 12-08 一起带上")
    void firstConsumeReadsFromEarliestSoStrandedBatchIsPickedUp() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            seedAccident(c);

            // 水位线为空 → ConsumeStart 应返回 FROM_EARLIEST（空串）
            EtlWatermark wm = new EtlWatermark(DB);
            String from = ConsumeStart.resolve(c, wm, "etl_core_dims",
                    List.of("stg_patient_info"), DB);
            assertEquals(ConsumeStart.FROM_EARLIEST, from,
                    "首次消费必须从最早开始；若返回非空，搁浅的 12-08 会被永久跳过");

            // 12-09 批的下游读到 4 行（3 行 12-08 + 1 行 12-09）
            assertEquals(4, readRange(c, from, "20261209"),
                    "12-09 批必须读到 12-08 的 3 行 —— 这正是原实现漏掉的 4,197 行的缩影");
        }
    }

    @Test
    @DisplayName("反向：若按「目标表最大批号」起算，搁浅的 12-08 会被永久跳过")
    void maxBatchHeuristicWouldDropTheStrandedRows() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            seedAccident(c);

            // 这是方案原稿的判据：以「目标表现有最大批号」为起点。
            // 事故现场目标表最大批号是 20261209，而搁浅数据在 20261208。
            //
            // 注意实际结果是 **0 行**（不是 1 行）：区间写成 > 20261209 且 <= 20261209
            // 本身为空，连 12-09 自己的那 1 行也读不到。
            // 这说明「按最大批号起算」不只是丢掉搁浅的旧批，
            // 在跨批补齐场景下连本批都读不到 —— 比原以为的更糟。
            // 本用例存在的意义是把这个错误判据钉在测试里，防止有人改回去。
            assertEquals(0, readRange(c, "20261209", "20261209"),
                    "按最大批号起算读到 0 行：搁浅的 3 行与本批 1 行全部丢失");
        }
    }

    @Test
    @DisplayName("消费后推进水位线，再跑同批不会重复读（幂等）")
    void advancingWatermarkMakesRerunIdempotent() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            seedAccident(c);
            EtlWatermark wm = new EtlWatermark(DB);

            String from = ConsumeStart.resolve(c, wm, "etl_core_dims",
                    List.of("stg_patient_info"), DB);
            assertEquals(4, readRange(c, from, "20261209"));

            // 装完推进到 20261209
            assertTrue(wm.advanceConsumed(c, "etl_core_dims", "stg_patient_info", "20261209"));

            // 同批重跑：区间变成 > 20261209 且 <= 20261209，为空
            String from2 = ConsumeStart.resolve(c, wm, "etl_core_dims",
                    List.of("stg_patient_info"), DB);
            assertEquals("20261209", from2);
            assertEquals(0, readRange(c, from2, "20261209"),
                    "同批重跑必须读到 0 行（幂等），否则每跑一次就重复搬一遍");

            // 次日新批：只读新增
            insertPatient(c, "p5", "20261210");
            assertEquals(1, readRange(c, from2, "20261210"));
        }
    }

    @Test
    @DisplayName("水位线只前进不后退：低于当前值不生效")
    void watermarkNeverGoesBackwards() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            seedAccident(c);
            EtlWatermark wm = new EtlWatermark(DB);

            assertTrue(wm.advanceConsumed(c, "etl_core_dims", "stg_patient_info", "20261209"));
            // 试图回退到 20261208
            assertFalse(wm.advanceConsumed(c, "etl_core_dims", "stg_patient_info", "20261208"),
                    "回退必须被拒绝：否则已消费的批次会被重新搬一遍");
            assertEquals("20261209", wm.readConsumed(c, "etl_core_dims", "stg_patient_info"));
        }
    }

    @Test
    @DisplayName("源表不存在时返回 FROM_EARLIEST，不抛异常")
    void missingSourceTableDegradesSafely() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);   // 故意不插数据
            EtlWatermark wm = new EtlWatermark(DB);
            String from = ConsumeStart.resolve(c, wm, "etl_core_dims",
                    List.of("stg_not_exists"), DB);
            assertEquals(ConsumeStart.FROM_EARLIEST, from,
                    "表不存在应按「空区间」处理而不是让整条通道起不来");
        }
    }

    @Test
    @DisplayName("区间下界用空串时，SQL 侧能匹配到所有非空批号")
    void emptyLowerBoundMatchesEverything() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            seedAccident(c);
            // FROM_EARLIEST 是空串，靠 `load_batch > ''` 表达「不限下界」。
            // 这条必须在真库语义下成立 —— 若空串比较行为与预期不同，
            // 「首次从最早开始」的整个设计就落空了。
            assertEquals(4, readRange(c, ConsumeStart.FROM_EARLIEST, "20261209"));
        }
    }

    @Test
    @DisplayName("多个源表取最早：CoreDim 只有一个，但口径要对所有装载器一致")
    void resolvesEarliestAcrossMultipleTables() throws SQLException {
        try (Connection c = conn()) {
            createTables(c);
            try (Statement st = c.createStatement()) {
                st.execute("CREATE TABLE stg_b (src_record_id VARCHAR(64),"
                        + " load_batch VARCHAR(32))");
            }
            insertPatient(c, "p1", "20261207");
            try (var ps = c.prepareStatement(
                    "INSERT INTO stg_b (src_record_id, load_batch) VALUES (?, ?)")) {
                ps.setString(1, "q1");
                ps.setString(2, "20261205");
                ps.executeUpdate();
            }
            EtlWatermark wm = new EtlWatermark(DB);
            // 取所有源表的最早 → 应为 FROM_EARLIEST（不限下界）
            assertEquals(ConsumeStart.FROM_EARLIEST,
                    ConsumeStart.resolve(c, wm, "etl_x",
                            List.of("stg_patient_info", "stg_b"), DB));
        }
    }
}
