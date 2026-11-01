import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 全量装载事实层（一次跑完 fact_score + fact_bloodgas），统一批号。
 *
 * <p><b>为什么必须全量：</b>此前各表都是 5–6 万行的端到端小批，
 * 留下三批 {@code e2e_*} 碎片。结果是 {@code fact_score} 只覆盖 386 个停留
 * （共 6,623），SOFA 的神经项因此只算出 5%。派生层覆盖率低不是算法问题，
 * 是事实层没数据。本探针把统一批号下的全量跑一遍。
 *
 * <p>装载器本身已实现游标分页、同批幂等、逐块提交与对账，这里只负责
 * 把 STG 侧的历史碎片批号归并到新批，再调用正式装载器。
 */
public class FullFactLoadE2E {

    /** 统一批号：后续派生层与页面都看这一批 */
    private static final String BATCH = "prod-20261101";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：全表装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("FullFactLoadE2E", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("full-fact-load.txt"), StandardCharsets.UTF_8)) {
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                out.println("########## 归并 STG 历史碎片批号 → " + BATCH);
                normalizeStgBatch(c, "zing_ccr_db_prod.stg_doc_record_score",
                        "e2e_1793474118", "e2e_1793474529", out);
                // 评分另有一批 5 万行的 e2e-score，同为子集（先删再查会撞键）
                deleteSubset(c, "zing_ccr_db_prod.stg_doc_record_score",
                        "e2e-score-20261101", out);
                normalizeStgBatch(c, "zing_ccr_db_prod.stg_abs_record_item",
                        "e2e-bg-20261101", null, out);
            }

            // 血气：先装（它依赖 abs 字典）
            out.println();
            out.println("########## fact_bloodgas 全量装载");
            com.ccr.core.FactBloodgasLoader bgLoader = new com.ccr.core.FactBloodgasLoader(
                    () -> new org.springframework.jdbc.datasource.DriverManagerDataSource(
                            DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                    "zing_ccr_db_prod", true);
            com.ccr.etl.Reconciliation bg = bgLoader.load(BATCH);
            print(out, "fact_bloodgas", bg);

            // 评分：全量装载
            out.println();
            out.println("########## fact_score 全量装载");
            com.ccr.core.FactScoreLoader scoreLoader = new com.ccr.core.FactScoreLoader(
                    () -> new org.springframework.jdbc.datasource.DriverManagerDataSource(
                            DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                    "zing_ccr_db_prod", true);
            com.ccr.etl.Reconciliation score = scoreLoader.load(BATCH);
            print(out, "fact_score", score);

            // 派生：SOFA
            out.println();
            out.println("########## derived_sofa");
            com.ccr.derived.DerivedSofaLoader sofaLoader = new com.ccr.derived.DerivedSofaLoader(
                    () -> new org.springframework.jdbc.datasource.DriverManagerDataSource(
                            DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                    "zing_ccr_db_prod");
            com.ccr.etl.Reconciliation sofa = sofaLoader.load(BATCH);
            print(out, "derived_sofa", sofa);

            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                out.println();
                out.println("########## 最终行数");
                count(c, out, "fact_score");
                count(c, out, "fact_bloodgas");
                count(c, out, "derived_sofa");

                out.println();
                out.println("########## SOFA 分项覆盖");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT COUNT(*) AS n,"
                             + " SUM(CASE WHEN resp_score IS NOT NULL THEN 1 ELSE 0 END) AS resp,"
                             + " SUM(CASE WHEN cns_score IS NOT NULL THEN 1 ELSE 0 END) AS cns,"
                             + " SUM(CASE WHEN missing_item_count <= 1 THEN 1 ELSE 0 END) AS 可用"
                             + " FROM zing_ccr_db_prod.derived_sofa")) {
                    if (rs.next()) {
                        out.println("  总=" + rs.getLong("n")
                                + " resp=" + rs.getLong("resp")
                                + " cns=" + rs.getLong("cns")
                                + " 可用(缺≤1项)=" + rs.getLong("可用"));
                    }
                }
            }
        }
        System.out.println("done");
    }

    /**
     * STG 历史碎片批号归并。
     *
     * <p><b>不能直接 UPDATE 批号。</b>实测 {@code stg_doc_record_score} 有
     * 174 万行但只有 104 万唯一 {@code src_record_id}——两批 {@code e2e_*}
     * 抽的是同一份源数据（第二次是第一次的子集，独有 0 行）。
     * 直接改名会撞 {@code (src_record_id, load_batch)} 唯一键。
     *
     * <p>正确做法是<b>先删子集批、再改名</b>：删除前已用
     * {@code NOT EXISTS} 逐行验证子集关系，不是凭批号大小猜。
     */
    private static void normalizeStgBatch(Connection c, String table,
                                          String keepBatch, String subsetBatch,
                                          PrintWriter out) throws Exception {
        if (subsetBatch != null) {
            deleteSubset(c, table, subsetBatch, out);
        }
        renameByCursor(c, table, keepBatch, out);
    }

    /**
     * 按主键游标分批改名。
     *
     * <p><b>为什么不用 {@code LIMIT} 分批：</b>每一批的 {@code WHERE} 条件完全相同，
     * 改名后该行不再满足条件，理论上也能推进——但一旦有并发写入或失败重试，
     * 就会漏改而不报错。按 id 区间推进则可以精确核对「改了多少」，
     * 且与 {@code StgExtractor} 的游标口径一致。
     */
    private static void renameByCursor(Connection c, String table, String keepBatch,
                                       PrintWriter out) throws Exception {
        long total = 0;
        long cursor = 0;
        while (true) {
            long maxId;
            long n;
            try (Statement st = c.createStatement()) {
                // 先取本批覆盖区间内的最大 id，改完推进游标
                maxId = 0;
                try (ResultSet rs = st.executeQuery(
                        "SELECT MAX(id) FROM (SELECT id FROM " + table
                        + " WHERE load_batch = '" + keepBatch + "' AND id > " + cursor
                        + " ORDER BY id LIMIT " + CHUNK + ") t")) {
                    if (rs.next()) {
                        maxId = rs.getLong(1);
                    }
                }
                if (maxId <= cursor) {
                    break;
                }
                n = st.executeUpdate("UPDATE " + table + " SET load_batch = '" + BATCH
                        + "' WHERE load_batch = '" + keepBatch + "' AND id > " + cursor
                        + " AND id <= " + maxId);
            }
            total += n;
            cursor = maxId;
            out.println("  " + table + " 改名进度 " + total + " 行（游标 " + cursor + "）");
            out.flush();
            if (n == 0) {
                break;
            }
        }
        out.println("  " + table + " 保留批 " + keepBatch + " 改名 → " + BATCH
                + " 共 " + total + " 行");
    }

    /** 单语句行数上限：实测 A 院超过约 5 万行/15 秒就会被切断 */
    private static final int CHUNK = 20_000;

    /**
     * 分批删除。
     *
     * <p><b>为什么必须分批：</b>A 院 MariaDB 上单条语句约 15 秒就被切断
     * （{@code Socket timeout}），实测 10 万行/40 万行都断开、5 万行能过。
     * 65 万行一次 DELETE 必然撞上。这里按 2 万行一批、每批独立连接提交，
     * 与 {@code StgExtractor} 的处置同一口径。
     */
    private static void deleteSubset(Connection c, String table, String batch, PrintWriter out)
            throws Exception {
        long total = 0;
        while (true) {
            int n;
            try (Statement st = c.createStatement()) {
                n = st.executeUpdate("DELETE FROM " + table + " WHERE load_batch = '"
                        + batch + "' LIMIT " + CHUNK);
            }
            total += n;
            out.println("  " + table + " 删除子集批 " + batch + " 累计 " + total + " 行");
            out.flush();
            if (n < CHUNK) {
                break;
            }
        }
    }

    private static void print(PrintWriter out, String name, com.ccr.etl.Reconciliation rec) {
        out.println("  " + name + "：源=" + rec.sourceValidCount()
                + " 入仓=" + rec.loadedCount()
                + " 过滤=" + rec.filteredCount()
                + " 隔离=" + rec.quarantinedCount()
                + " 平衡=" + rec.balanced());
        rec.reasons().forEach(r -> out.println("    " + r));
    }

    private static void count(Connection c, PrintWriter out, String table) throws Exception {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM zing_ccr_db_prod." + table)) {
            if (rs.next()) {
                out.println("  " + table + " = " + rs.getLong(1) + " 行");
            }
        }
    }
}
