import com.ccr.config.DataSourceProperties;
import com.ccr.core.FactObservationLoader;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/**
 * 单独跑 {@code fact_observation}，带进度输出。
 *
 * <p><b>为什么要单独一个且有进度：</b>这张表是 STG 1,812 万行的落点，
 * 按当前实例的写入吞吐要跑数小时，中途还有可能被服务端切断。
 * 全链路工具把它串在中间时，跑失败只留一行 {@code Connection is closed}，
 * 既不知道跑到哪，也不知道是「跑到 90% 才断」还是「一开始就断」——
 * 而这两种情况的重跑成本差几个数量级。
 *
 * <p><b>进度怎么看：</b>本工具本身只在跑完（或失败）时写结果文件，
 * 中途不打印。装载期间请只读 {@code job_etl_checkpoint} 的那一行
 * （SQL 见《DBA作业单-观测全量装载》§5）——每批提交后 {@code watermark}
 * 会推进，那就是实时进度。
 * 不要在此期间跑 {@code CheckpointProbe}：它附带全表 {@code COUNT(*)}，
 * 在 1,812 万行的表上本身就是一次重扫描。
 *
 * <p>用法：{@code java ObsOnly <A|B> [batch] [--limit N] [--yes]}
 */
public class ObsOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：这是重度装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("ObsOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        // --limit N：只处理 N 块（每块 2 万行），用于验证而不跑全量。
        // 不写检查点、不清理旧数据——样本结果不能当作该批次完成的依据。
        int maxChunks = 0;
        for (int i = 0; i < args.length - 1; i++) {
            if ("--limit".equals(args[i])) {
                try {
                    maxChunks = Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException e) {
                    System.out.println("--limit 需要一个整数块数，实际: " + args[i + 1]);
                    System.exit(2);
                }
            }
        }

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);

        String outFile = maxChunks > 0
                ? "obs-only-" + side + "-sample.txt"
                : "obs-only-" + side + ".txt";
        try (PrintStream out = new PrintStream(new FileOutputStream(outFile),
                true, StandardCharsets.UTF_8)) {
            out.println("side=" + side + "  table=fact_observation  batch=" + batch
                    + (maxChunks > 0 ? "  样本模式 limit=" + maxChunks + " 块" : "  全量模式")
                    + "  started=" + Instant.now());
            long t0 = System.currentTimeMillis();
            try {
                Reconciliation rec = new FactObservationLoader(reg::getEtl, DB, mysql)
                        .load(batch, maxChunks);
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println((rec.balanced() ? "✅" : "❌")
                        + " 源=" + rec.sourceValidCount()
                        + " 入仓=" + rec.loadedCount()
                        + " 过滤=" + rec.filteredCount()
                        + " 隔离=" + rec.quarantinedCount()
                        + "  " + sec + " s（" + fmt(sec) + "）");
                out.println(rec.describeImbalance());
                int shown = 0;
                for (String r : rec.reasons()) {
                    out.println("     · " + r);
                    if (++shown >= 25) {
                        out.println("     · ...（其余原因略）");
                        break;
                    }
                }
            } catch (Exception e) {
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println("❌ " + sec + " s（" + fmt(sec) + "）  " + e);
                e.printStackTrace(out);
            }
        } finally {
            reg.close();
        }
        System.out.println("已写入 obs-only-" + side + ".txt");
    }

    private static String fmt(long sec) {
        return Duration.ofSeconds(sec).toString().substring(2);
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
