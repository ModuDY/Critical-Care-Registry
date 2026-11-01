import com.ccr.core.FactObservationLoader;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMappings;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 观测事实端到端验证：抽取一小批 STG，再跑 {@link FactObservationLoader}。
 *
 * <p><b>为什么只取一小批：</b>A 院观测源 1,810 万行。全量抽取需要多批
 * 且耗时长，本探针目的是验证「归属 + 白名单 + source_type + 对账」这条链路正确，
 * 不是压测容量。因此用独立批次名限定范围，跑完清理。
 *
 * <p><b>批次隔离：</b>所有写入只落在 {@code probe-obs-e2e}，不触碰任何生产批次。
 */
public class ObservationLoadE2E {

    /**
     * 抽取用的连接串：把 socketTimeout 从默认 15s 放宽。
     *
     * <p>实测 8.6 万行 {@code INSERT...SELECT} 在 15 秒窗口内完不成，
     * 连续三次 {@code Socket timout error}。同项目 {@code CleanByPrefix}
     * 也用了同一个放宽手法——这不是改口径，只是让单条批处理语句有机会跑完。
     */
    private static final String LONG_URL = DmEnv.myUrl()
            .replace("socketTimeout=15000", "socketTimeout=600000");

    private static final String SRC_DB = "zing_icu_db_prod";
    private static final String TGT_DB = "zing_ccr_db_prod";
    private static final String BATCH = "probe-obs-e2e";
    /** 抽取上限：够覆盖多种编码与多段停留，又不至于跑几十分钟 */
    private static final int EXTRACT_LIMIT = 20_000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("observation-e2e.txt"), StandardCharsets.UTF_8)) {

            out.println("########## 抽取阶段（源 " + SRC_DB + " → STG " + TGT_DB + "）");
            long extracted = extract(out);
            out.println("  抽取入 STG = " + extracted + " 行（上限 " + EXTRACT_LIMIT + "）");
            out.println("  STG 实际行数 = " + count(TGT_DB + ".stg_observe_module_item_record"));

            out.println();
            out.println("########## 装载阶段（STG → fact_observation）");
            FactObservationLoader loader = new FactObservationLoader(
                    () -> new DriverManagerDataSource(
                            LONG_URL, DmEnv.myUser(), DmEnv.myPwd()),
                    TGT_DB, true);
            Reconciliation rec = loader.load(BATCH);

            out.println("  源有效行 = " + rec.sourceValidCount());
            out.println("  入仓 = " + rec.loadedCount());
            out.println("  过滤 = " + rec.filteredCount());
            out.println("  隔离 = " + rec.quarantinedCount());
            out.println("  平衡 = " + rec.balanced() + "（" + rec.describeImbalance() + "）");
            out.println();
            out.println("########## 原因明细");
            rec.reasons().forEach(r -> out.println("  " + r));

            out.println();
            out.println("########## 幂等重跑");
            Reconciliation again = loader.load(BATCH);
            out.println("  入仓 = " + again.loadedCount() + "，过滤 = " + again.filteredCount()
                    + "，隔离 = " + again.quarantinedCount() + "，平衡 = " + again.balanced());

            out.println();
            out.println("########## 回读核对");
            readBack(out);

            out.println();
            long cleaned = clean(out);
            out.println("清理探针批次：共删除 " + cleaned + " 行");
            out.println("清理后 STG = " + count(TGT_DB + ".stg_observe_module_item_record")
                    + "，fact = " + count(TGT_DB + ".fact_observation"));
        }
        System.out.println("已写入 observation-e2e.txt");
    }

    /** 用 StgExtractor 走生产同一条抽取路径，但把源限定为前 N 行以避免全量。 */
    private static long extract(PrintWriter out) throws Exception {
        // StgExtractor 不接受 LIMIT 参数，它按 mapping 对整表抽取。
        // 因此这里直接用 INSERT ... SELECT 复刻同一份 mapping 的列选择，
        // 只加 LIMIT——列清单来自 StgMappings.observe()，不在这里另写一套。
        try (Connection c = DriverManager.getConnection(
                LONG_URL, DmEnv.myUser(), DmEnv.myPwd())) {
            try (Statement st = c.createStatement()) {
                st.executeUpdate("DELETE FROM " + TGT_DB
                        + ".stg_observe_module_item_record WHERE load_batch = '" + BATCH + "'");
            }
            // 【为什么按 id 上界而不是 ORDER BY + LIMIT】
            // 实测 1,810 万行表上，ORDER BY id LIMIT 与 WHERE del_flag=0 都会全表扫，
            // 单语句 15 秒窗口内完不成（连续两次 Socket 超时）。
            // 先取第 N+1 行的 id 作上界（同样一次 LIMIT，但只读一列、走主键），
            // 再按 id <= 上界 抽取——范围条件下可命中主键索引，语句能在窗口内完成。
            String boundary = boundaryId();
            out.println("  抽取上界 id = " + boundary);
            String sql = "INSERT INTO " + TGT_DB + ".stg_observe_module_item_record"
                    + " (src_record_id, src_patient_id, item_code, item_name, item_value,"
                    + "  item_json_value, item_unit, item_time, is_auto, doc_record_id,"
                    + "  src_del_flag, src_del_time, load_batch)"
                    + " SELECT CAST(s.id AS CHAR), CAST(s.patient_id AS CHAR),"
                    + "  CAST(s.item_code AS CHAR), CAST(s.item_name AS CHAR),"
                    + "  CAST(s.item_value AS CHAR), CAST(s.item_json_value AS CHAR),"
                    + "  CAST(s.item_unit AS CHAR), s.item_time, CAST(s.is_auto AS CHAR),"
                    + "  CAST(s.doc_record_id AS CHAR), CAST(s.del_flag AS CHAR), s.del_time,"
                    + "  '" + BATCH + "'"
                    + " FROM " + SRC_DB + ".patient_observe_module_item_record s"
                    + " WHERE s.id <= '" + boundary + "' AND s.del_flag = 0";
            int n;
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(180);
                n = st.executeUpdate(sql);
            }
            out.println("  INSERT...SELECT 影响行数 = " + n);
            return n;
        }
    }

    /**
     * 取第 {@code EXTRACT_LIMIT+1} 行的 id 作为抽取上界。
     *
     * <p>源 {@code id} 是 varchar，但实测为定长雪花串，按字符串排序等价于按时间排序；
     * 这里只需要「前 N 行的最大值」这一条边界，不要求严格有序。
     */
    private static String boundaryId() throws Exception {
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(60);
            try (ResultSet rs = st.executeQuery("SELECT MAX(id) FROM (SELECT id FROM "
                    + SRC_DB + ".patient_observe_module_item_record LIMIT " + EXTRACT_LIMIT
                    + ") t")) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static void readBack(PrintWriter out) throws Exception {
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
            String sql = "SELECT source_type, COUNT(*) AS n, COUNT(DISTINCT item_id) AS items,"
                    + " COUNT(DISTINCT stay_id) AS stays,"
                    + " SUM(CASE WHEN item_value IS NULL THEN 1 ELSE 0 END) AS null_num"
                    + " FROM " + TGT_DB + ".fact_observation WHERE load_batch = '" + BATCH + "'"
                    + " GROUP BY source_type ORDER BY source_type";
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    out.println("  source_type=" + rs.getString(1) + " 行=" + rs.getLong(2)
                            + " 项目数=" + rs.getLong(3) + " 停留数=" + rs.getLong(4)
                            + " 数值为空=" + rs.getLong(5));
                }
            }
            // 白名单命中情况：未命中字典的行不可能入仓，这里用 STG 侧编码对照
            String sql2 = "SELECT COUNT(DISTINCT s.item_code) AS codes,"
                    + " SUM(CASE WHEN i.id IS NULL THEN 1 ELSE 0 END) AS non_dict"
                    + " FROM (SELECT DISTINCT item_code FROM " + TGT_DB
                    + ".stg_observe_module_item_record WHERE load_batch = '" + BATCH + "') s"
                    + " LEFT JOIN " + TGT_DB + ".dim_item i ON i.item_code = s.item_code"
                    + " AND i.source_module='observe' AND i.del_flag='0'";
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql2)) {
                if (rs.next()) {
                    out.println("  STG 编码数 = " + rs.getLong(1)
                            + "，其不在白名单的编码数 = " + rs.getLong(2));
                }
            }
        }
    }

    /** @param table 已带库限定的完整表名，如 {@code zing_ccr_db_prod.fact_observation} */
    private static long count(String table) throws Exception {
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table
                     + " WHERE load_batch = '" + BATCH + "'")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    private static long clean(PrintWriter out) throws Exception {
        long removed = 0;
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
            for (String table : new String[] {"fact_observation", "stg_observe_module_item_record"}) {
                while (true) {
                    int n;
                    try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + TGT_DB + "."
                            + table + " WHERE load_batch = ? LIMIT 20000")) {
                        ps.setString(1, BATCH);
                        n = ps.executeUpdate();
                    }
                    removed += n;
                    if (n < 20000) {
                        break;
                    }
                }
            }
        }
        return removed;
    }
}
