import com.ccr.config.DataSourceProperties;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMappings;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 真库验证：血气抽取的对账现在是否平衡。
 *
 * <p><b>验的是什么：</b>{@code StgExtractor} 的隔离归因是新加的，
 * 单测只能证明「给定数字算得对」，证明不了「那两条 SQL 在两种方言上真能跑、
 * 且算出来的数正好是 1,714 / 1」。所以必须真跑一次。
 *
 * <p>为避免搬 153 万行，本探针不调用 insertInChunks，而是直接复用
 * 提取器的归因逻辑做一次完整对账——即调用 {@code extract} 后再清理本批。
 * 但 153 万行的插入本身就要几分钟，且会占空间，因此改为：
 * 用同一个 {@code StgMappings.abs()} 生成归因 SQL，手工执行并核对等式。
 * 这样验的是<b>同一份映射定义</b>，而不是另写一套。
 */
public class AbsReconcileE2E {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "e2e_abs_" + System.currentTimeMillis() / 1000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new java.io.File("abs-reconcile-e2e.txt"), java.nio.charset.StandardCharsets.UTF_8)) {

            out.println("load_batch = " + BATCH);
            out.println();

            out.println("########## A 院 MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                run(out, c);
            }

            out.println();
            out.println("########## B 院 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                run(out, c);
            }
        }
        System.out.println("已写入 abs-reconcile-e2e.txt");
    }

    private static void run(PrintWriter out, Connection c) {
        var m = StgMappings.abs();
        String source = SRC + "." + m.srcTable();

        // 入仓数：含 INNER JOIN（与 insertInChunks 一致）
        String joinedFrom = source + " s " + m.joinClause().replace("{srcDb}", SRC).trim();
        // 归因数：只取主表、不加 JOIN——归因对象是「被 JOIN 丢掉的行」，
        // 在 JOIN 之后数永远是 0（第一版就是这样，两条规则都返回 0）
        String plainFrom = source + " s";
        String filter = m.sourceFilter().replaceAll("\\bdel_flag\\b", "s.del_flag");

        long total = count(c, "SELECT COUNT(*) FROM " + source);
        long sourceValid = count(c, "SELECT COUNT(*) FROM " + plainFrom + " WHERE " + filter);
        long loaded = count(c, "SELECT COUNT(*) FROM " + joinedFrom + " WHERE " + filter);

        out.println("  源总行数            = " + total);
        out.println("  源有效数（del_flag=0）= " + sourceValid);
        out.println("  入仓（INNER JOIN 后） = " + loaded);
        out.println("  差额                = " + (sourceValid - loaded));

        long filteredSum = 0;
        long quarantinedSum = 0;
        for (var rule : m.unmatchedRules()) {
            String pred = rule.predicate().replace("{srcDb}", SRC);
            String sql = "SELECT COUNT(*) FROM " + plainFrom
                    + " WHERE (" + filter + ") AND (" + pred + ")";
            long n = count(c, sql);
            if (rule.quarantined()) {
                quarantinedSum += n;
            } else {
                filteredSum += n;
            }
            out.println("  归因「" + rule.reason() + "」= " + n
                    + "（" + (rule.quarantined() ? "隔离" : "过滤") + "）");
        }

        // 单表过滤损失（del_flag<>0），与 JOIN 无关
        long delFiltered = total - sourceValid;

        Reconciliation rec = new Reconciliation("etl_" + m.stgTable(), BATCH,
                sourceValid, loaded, delFiltered + filteredSum, quarantinedSum,
                java.util.List.of("归因验证"));
        out.println("  --- 对账 ---");
        out.println("  " + rec.describeImbalance());
        out.println("  balanced = " + rec.balanced());
    }

    private static long count(Connection c, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(900);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (Exception e) {
            // 不能只返回 -1：那会让后续算式算出荒唐数字（如差额 = 1,536,287），
            // 看起来像对账灾难，实际只是 SQL 写错。把语句与错误都打出来。
            System.out.println("  [SQL 失败] " + e.getMessage());
            System.out.println("    " + sql.replaceAll("\\s+", " ").substring(0,
                    Math.min(400, sql.length())));
            return -1;
        }
    }
}
