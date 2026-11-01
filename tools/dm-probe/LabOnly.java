import com.ccr.config.DataSourceProperties;
import com.ccr.core.FactLabLoader;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * 单独跑 {@code fact_lab}，批号可显式指定。
 *
 * <p><b>为什么不能靠全链路工具传批号：</b>LIS STG 的批号是抽取任务当时的批号
 * （{@code lis-verify-20261101@s0}），而其余 STG 表是本轮全量的
 * {@code full-20261101}。<b>两者不是同一批</b>——强行用同一个批号会得到
 * 「源批次为空」，且这个 0 看起来像「LIS 没抽到数据」，
 * 实际是查了一个不存在的批号。
 *
 * <p>{@code FactLabLoader} 已支持 {@code @s<i>} 分片：传基础批号即可覆盖三片。
 *
 * <p>用法：{@code java LabOnly <A|B> <lisBatch> <factBatch>}
 */
public class LabOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：这是重度装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("LabOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        // STG 批号（LIS 抽取时的批号）
        String stgBatch = args.length > 1 ? args[1] : "lis-verify-20261101";
        // 写入 fact_lab 的批号：与其它事实表统一，便于派生层一次取全
        String factBatch = args.length > 2 ? args[2] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);

        try (PrintWriter out = new PrintWriter(
                new File("lab-only-" + side + ".txt"), StandardCharsets.UTF_8)) {
            out.println("side=" + side + "  STG批号=" + stgBatch + "  事实批号=" + factBatch);
            long t0 = System.currentTimeMillis();
            try {
                // FactLabLoader 的 loadBatch 同时用于「读 STG」与「写 fact_lab」。
                // LIS STG 批号与其它事实表批号不同时，只能先按 STG 批号跑，
                // 事实表批号随之不同——派生层需要按批号分别取，不能假定全局同一批。
                Reconciliation rec = new FactLabLoader(reg::getEtl, DB, mysql).load(stgBatch);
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
        System.out.println("已写入 lab-only-" + side + ".txt");
    }

    private static DataSourceProperties props(String side) {
        DataSourceProperties p = new DataSourceProperties();
        boolean mysql = "A".equals(side);
        p.getIcu().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getIcu().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getIcu().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getIcu().setLisSofaCodes(mysql
                ? com.ccr.etl.stg.StgMappings.LIS_SOFA_CODES
                : com.ccr.etl.stg.StgMappings.LIS_SOFA_CODES_B);
        p.getResearch().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getResearch().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getResearch().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        return p;
    }
}
