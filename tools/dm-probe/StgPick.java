import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMappings;

/**
 * 补抽指定 STG 表（不含 LIS，LIS 走 LisFullLoad 的分片逻辑）。
 *
 * <p><b>为什么需要一个能挑表的工具：</b>全量抽取要求十一张表全跑，
 * 但实际补数时往往只缺一张（例如 B 院血气 STG 是空的）。
 * 跑全量会把已有数据的表先清空再重装，几十分钟白费，而且期间数据不可用。
 *
 * <p>用法：{@code java StgPick <A|B> <表名...>}，表名用映射里的 stg 表名。
 */
public class StgPick {

    public static void main(String[] args) throws Exception {
        // 生产库护栏：STG 抽取是重度操作，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("StgPick", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = System.getProperty("batch", "full-20261101");
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        StgExtractor ex = StgExtractor.from(p, reg);

        try {
            for (int i = 1; i < args.length; i++) {
                String want = args[i];
                var mapping = StgMappings.all().stream()
                        .filter(m -> m.stgTable().equals(want))
                        .findFirst()
                        .orElse(null);
                if (mapping == null) {
                    System.out.println("❌ 未知 STG 表: " + want);
                    continue;
                }
                long t0 = System.currentTimeMillis();
                try {
                    Reconciliation rec = ex.extract(new EtlTask(1L, "etl_" + want, batch,
                            EtlTaskStatus.RUNNING, want, null, 1, null), mapping);
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    System.out.println((rec.balanced() ? "✅" : "❌") + " " + want
                            + "：源=" + rec.sourceValidCount()
                            + " 入仓=" + rec.loadedCount()
                            + " 过滤=" + rec.filteredCount()
                            + " 隔离=" + rec.quarantinedCount() + "  " + sec + " s");
                    for (String r : rec.reasons()) {
                        System.out.println("     · " + r);
                    }
                } catch (Exception e) {
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    System.out.println("❌ " + want + "：" + sec + " s  " + e);
                }
            }
        } finally {
            reg.close();
        }
    }

    private static DataSourceProperties props(String side) {
        DataSourceProperties p = new DataSourceProperties();
        boolean mysql = "A".equals(side);
        p.getIcu().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getIcu().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getIcu().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getIcu().setLisSofaCodes(mysql
                ? StgMappings.LIS_SOFA_CODES : StgMappings.LIS_SOFA_CODES_B);
        p.getResearch().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getResearch().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getResearch().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        return p;
    }
}
