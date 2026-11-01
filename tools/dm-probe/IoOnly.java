import com.ccr.config.DataSourceProperties;
import com.ccr.core.FactInputLoader;
import com.ccr.core.FactOutputLoader;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * 单独跑 {@code fact_input} 或 {@code fact_output}。
 *
 * <p><b>为什么需要单独跑：</b>这两张表首次装载时出现死锁——InnoDB 记录显示
 * 两个事务分别在 {@code DELETE ... WHERE load_batch=?} 与 {@code INSERT} 上
 * 争同一索引的间隙锁。怀疑是两个装载进程同时跑同一张表所致。
 * 单表独占跑一次即可判定：若不再死锁，说明是并发相撞而非代码缺陷。
 *
 * <p>用法：{@code java IoOnly <A|B> <input|output> [batch]}
 */
public class IoOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：重度装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("IoOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String which = args.length > 1 ? args[1].toLowerCase() : "input";
        String batch = args.length > 2 ? args[2] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);

        try (PrintWriter out = new PrintWriter(
                new File("io-" + which + "-" + side + ".txt"), StandardCharsets.UTF_8)) {
            out.println("side=" + side + "  table=fact_" + which + "  batch=" + batch);
            long t0 = System.currentTimeMillis();
            try {
                Reconciliation rec = "input".equals(which)
                        ? new FactInputLoader(reg::getEtl, DB, mysql).load(batch)
                        : new FactOutputLoader(reg::getEtl, DB, mysql).load(batch);
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println((rec.balanced() ? "✅" : "❌")
                        + " 源=" + rec.sourceValidCount()
                        + " 入仓=" + rec.loadedCount()
                        + " 过滤=" + rec.filteredCount()
                        + " 隔离=" + rec.quarantinedCount() + "  " + sec + " s");
                out.println(rec.describeImbalance());
                for (String r : rec.reasons()) {
                    out.println("     · " + r);
                }
            } catch (Exception e) {
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println("❌ " + sec + " s  " + e);
            }
        } finally {
            reg.close();
        }
        System.out.println("已写入 io-" + which + "-" + side + ".txt");
    }

    private static DataSourceProperties props(String side) {
        DataSourceProperties p = new DataSourceProperties();
        boolean mysql = "A".equals(side);
        p.getIcu().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getIcu().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getIcu().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getResearch().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getResearch().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getResearch().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        return p;
    }
}
