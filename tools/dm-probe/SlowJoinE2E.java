import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMapping;
import com.ccr.etl.stg.StgMappings;

import javax.sql.DataSource;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.logging.Logger;

/**
 * 只跑 A 院两张卡住的大表，用长 socketTimeout，验证修复是否足够。
 *
 * <p><b>为什么要单独跑这个：</b>{@link StgExtractorE2E} 跑全量十张表要几十分钟，
 * 每轮都从头跑没法快速迭代。这里只跑 abs（153 万）与 doc_score（104 万），
 * 且<b>只改一个变量</b>：JDBC 的 {@code socketTimeout} 从站点配置的 15 秒
 * 放大到 10 分钟。其余全部走真实的生产代码路径。
 *
 * <p><b>要回答的问题：</b>去掉 {@code insertExclusion} 的相关子查询后，
 * 单批 5 万行的耗时是否已回到 15 秒以内？若仍在 15 秒附近徘徊，
 * 说明真正的约束是 socketTimeout，必须让 ETL 用一条不设该限制的连接。
 */
public class SlowJoinE2E {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "slow_" + System.currentTimeMillis() / 1000;
    /** 传 -DkeepTimeout=true 则沿用站点原配置（socketTimeout=15000） */
    private static final boolean KEEP_TIMEOUT = Boolean.getBoolean("keepTimeout");

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("slow-join-e2e.txt"), StandardCharsets.UTF_8)) {

            out.println("load_batch = " + BATCH);
            String url = KEEP_TIMEOUT
                    ? DmEnv.myUrl()
                    : DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
            out.println("socketTimeout = " + (KEEP_TIMEOUT
                    ? "15000（站点原配置）" : "600000（放大后）"));
            out.println();

            DataSource ds = new SimpleDS(url, DmEnv.myUser(), DmEnv.myPwd());
            StgExtractor ex = new StgExtractor(() -> ds, DB, SRC, true);

            run(out, ds, ex, StgMappings.abs());
            run(out, ds, ex, StgMappings.docScore());

            cleanup(out, ds, StgMappings.abs().stgTable());
            cleanup(out, ds, StgMappings.docScore().stgTable());
        }
        System.out.println("已写入 slow-join-e2e.txt");
    }

    private static void run(PrintWriter out, DataSource ds, StgExtractor ex, StgMapping m) {
        out.println("=== " + m.stgTable() + " ===");
        long t0 = System.currentTimeMillis();
        try {
            Reconciliation rec = ex.extract(new EtlTask(1L, "etl_" + m.stgTable(), BATCH,
                    EtlTaskStatus.RUNNING, "slow", null, 1, null), m);
            out.println("  " + rec.describeImbalance());
            out.println("  balanced=" + rec.balanced() + " source=" + rec.sourceValidCount()
                    + " loaded=" + rec.loadedCount() + " filtered=" + rec.filteredCount()
                    + " quarantined=" + rec.quarantinedCount());
            for (String r : rec.reasons()) {
                out.println("    · " + r);
            }
            out.println("  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " 秒");
        } catch (Exception e) {
            out.println("  【失败】" + (System.currentTimeMillis() - t0) / 1000 + " 秒  " + e);
        }
        out.println();
    }

    private static void cleanup(PrintWriter out, DataSource ds, String table) {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            int n = st.executeUpdate("DELETE FROM " + DB + "." + table
                    + " WHERE load_batch = '" + BATCH + "'");
            out.println("  清理 " + table + " " + n + " 行");
        } catch (Exception e) {
            out.println("  【清理失败】" + table + " 需手工删 load_batch='" + BATCH + "': " + e);
        }
    }

    record SimpleDS(String url, String user, String pwd) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, pwd);
        }

        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, u, p);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter o) {
        }

        @Override
        public void setLoginTimeout(int s) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> i) throws SQLException {
            throw new SQLException("不支持");
        }

        @Override
        public boolean isWrapperFor(Class<?> i) {
            return false;
        }
    }
}
