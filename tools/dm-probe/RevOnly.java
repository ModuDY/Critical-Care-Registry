import com.ccr.config.DataSourceProperties;
import com.ccr.core.FactObservationRevisionLoader;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/**
 * 单独跑 {@code fact_observation_revision}（修订层）。
 *
 * <p><b>为什么不并进 {@code ObsOnly}：</b>两者性质不同。
 * {@code ObsOnly} 是 STG 1,812 万行的落点，要跑 6 小时以上、且可断点续跑；
 * 修订层按患者读源 history、只筛出约 146 万行旧值，快得多，且<b>不支持断点续跑</b>
 * （它按患者推进，没有 STG 那样严格递增的游标）。
 * 混在一个工具里，"跑到一半断了"到底是哪种语义就说不清。
 *
 * <p><b>本工具没有 {@code --limit} 样本模式。</b>原因：修订层的幂等靠
 * 「先按 load_batch 清空再插入」，样本模式若只跑一部分患者，会先删掉整批
 * 再只补回一小块——数据静默变少，且对账照样平衡。
 * 白天想验证映射，请用一条只读 SQL 抽查（见作业单 §4）。
 *
 * <p>用法：{@code java RevOnly <A|B> [batch] [--yes]}
 */
public class RevOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：按重度操作对待。它比 ObsOnly 轻，但仍是百万行级批量读，
        // 且同样会写生产实例——白天跑一样会影响科室。
        ProdGuard.check("RevOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);

        String outFile = "rev-only-" + side + ".txt";
        try (PrintStream out = new PrintStream(new FileOutputStream(outFile),
                true, StandardCharsets.UTF_8)) {
            out.println("side=" + side + "  table=fact_observation_revision  batch=" + batch
                    + "  started=" + Instant.now());
            long t0 = System.currentTimeMillis();
            try {
                Reconciliation rec = new FactObservationRevisionLoader(
                        reg::getEtl, DB, "zing_icu_db_prod", mysql).load(batch);
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println((rec.balanced() ? "✅" : "❌")
                        + " 源=" + rec.sourceValidCount()
                        + " 入仓=" + rec.loadedCount()
                        + " 过滤=" + rec.filteredCount()
                        + " 隔离=" + rec.quarantinedCount()
                        + "  " + sec + " s（" + fmt(sec) + "）");
                out.println(rec.describeImbalance());
                out.println();
                out.println("口径说明：源 = history 中除每组最新版本外的行数"
                        + "（最新版本等价 record 的当前值，由 fact_observation 承载）");
                out.println("覆盖模块：observe + io。measure 的 history 覆盖不全、"
                        + "crrt/ecmo 无字典，三者均已排除，详见 Loader 类注释。");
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
        System.out.println("已写入 " + outFile);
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
