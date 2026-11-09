import com.ccr.core.FactLabLoader;
import com.ccr.core.FactObservationLoader;
import com.ccr.derived.DerivedSofaLoader;
import com.ccr.etl.Reconciliation;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;

/**
 * 单表补数：绕过 ETL 队列的前置闸门，直接对指定批次调用既有的 Loader。
 *
 * <p><b>为什么需要这个工具：</b>队列的 {@code unmetPredecessors} 是「前置任务在本批
 * 必须 success」的硬闸门。补历史批次时，前置往往因为别的通道（与本表无关）在那一批
 * 对账失败而处于 failed，于是本表永远领不到——哪怕它的 STG 数据早已完整落库。
 * 现场就卡在这里：{@code stg_patient_info_lis_item} 的 20261107 批有 355 万行，
 * 只因另一片对账差 111 行被判 failed，{@code etl_core_dims} 连带 failed，
 * 于是 {@code etl_fact_lab} 从未对这一批跑过。
 *
 * <p><b>它做了什么、没做什么：</b>只调用与队列里完全相同的 {@code Loader.load(batch)}，
 * 因此对账、检查点、旧批清理、批量提交全部保持原语义；它不做任何绕过数据的“快路径”。
 * 它替代的仅仅是「排队与前置判定」这一步，而这一步的前提（STG 已在库）由使用者确认。
 *
 * <p><b>为什么 fact_observation 全量要显式 {@code --allow-long}：</b>
 * 该表 STG 单批 1,828 万行，注释里实测全量约 6 小时，院方实例 buffer pool 只有 128MB，
 * 白天跑会占满 IO 影响临床业务。工具默认拒绝，必须人工声明“已在夜间窗口”。
 *
 * <p>用法（在 tools/dm-probe 下，classpath 见 runtime-cp.txt）：
 * <pre>
 *   java -Dallow.prod=true -cp ".;$(cat runtime-cp.txt)" Backfill \
 *        --task fact_lab --batch 20261107
 *
 *   # 白天只验证映射与对账，跑 2 块（4 万行，不写检查点、不清旧数据）
 *   java -Dallow.prod=true -cp ".;$(cat runtime-cp.txt)" Backfill \
 *        --task fact_observation --batch 20261107 --max-chunks 2
 *
 *   # 夜间全量
 *   java -Dallow.prod=true -cp ".;$(cat runtime-cp.txt)" Backfill \
 *        --task fact_observation --batch 20261107 --allow-long
 * </pre>
 */
public final class Backfill {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        String task = null;
        String batch = null;
        int maxChunks = 0;
        boolean allowLong = false;
        boolean dry = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--task" -> task = args[++i];
                case "--batch" -> batch = args[++i];
                case "--max-chunks" -> maxChunks = Integer.parseInt(args[++i]);
                case "--allow-long" -> allowLong = true;
                case "--dry" -> dry = true;
                default -> {
                    System.err.println("未知参数: " + args[i]);
                    usage();
                    System.exit(2);
                }
            }
        }
        if (task == null || batch == null) {
            usage();
            System.exit(2);
        }
        if (!task.equals("fact_lab") && !task.equals("fact_observation")
                && !task.equals("derived_sofa")) {
            System.err.println("本工具只支持 fact_lab / fact_observation / derived_sofa；"
                    + "其余表的补数请走 ETL 队列，避免出现两套口径。");
            System.exit(2);
        }
        if (task.equals("fact_observation") && maxChunks == 0 && !allowLong) {
            System.err.println("拒绝在未声明夜间窗口的情况下全量装载 fact_observation："
                    + "STG 单批 1,828 万行、实测约 6 小时，会占满院方实例 IO 并影响临床业务。\n"
                    + "  白天验证请用 --max-chunks 2（不写检查点、不清旧数据）；\n"
                    + "  夜间全量请显式加 --allow-long。");
            System.exit(3);
        }

        System.out.printf("补数任务=%s 批次=%s 分块上限=%s%n",
                task, batch, maxChunks == 0 ? "全量" : String.valueOf(maxChunks));
        if (dry) {
            System.out.println("[dry] 仅检查连接与参数，不执行装载");
        }

        HikariDataSource ds = dataSource();
        try (var c = ds.getConnection()) {
            System.out.println("连接 OK: " + c.getMetaData().getURL());
            if (dry) {
                return;
            }
        }

        Instant t0 = Instant.now();
        Reconciliation rec;
        try {
            if (task.equals("fact_lab")) {
                if (maxChunks > 0) {
                    System.err.println("fact_lab 的 Loader 没有样本模式入口；"
                            + "它的单批只有 5,000 行，全量跑即可。忽略 --max-chunks。");
                }
                rec = new FactLabLoader(() -> ds, DB, true).load(batch);
            } else if (task.equals("fact_observation")) {
                rec = new FactObservationLoader(() -> ds, DB, true).load(batch, maxChunks);
            } else {
                // SOFA 派生层不按 load_batch 取事实：它一次性读全表 fact_lab /
                // fact_bloodgas / fact_score / fact_observation，因此「重装 fact_lab 之后再跑」
                // 才是口径正确的顺序。批次号只作为本次结果的归属标签。
                rec = new DerivedSofaLoader(() -> ds, DB).load(batch);
            }
        } finally {
            ds.close();
        }

        Duration d = Duration.between(t0, Instant.now());
        System.out.printf("%n耗时 %d 分 %d 秒%n", d.toMinutes(), d.toSeconds() % 60);
        System.out.println("对账结论: " + rec.describeImbalance());
        System.out.printf("源=%d 入仓=%d 过滤=%d 隔离=%d 未解释=%d%n",
                rec.sourceValidCount(), rec.loadedCount(), rec.filteredCount(),
                rec.quarantinedCount(), rec.unexplainedCount());
        if (!rec.reasons().isEmpty()) {
            System.out.println("去向原因（前 20 类）:");
            rec.reasons().stream().limit(20).forEach(r -> System.out.println("  - " + r));
        }
        if (!rec.balanced()) {
            System.out.println("\n[注意] 对账未闭合——入仓行数本身可用，但差额必须有人解释，"
                    + "不能当成“跑成功了”。");
            System.exit(1);
        }
    }

    private static HikariDataSource dataSource() {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(withLongSocketTimeout(DmEnv.myUrl()));
        cfg.setUsername(DmEnv.myUser());
        cfg.setPassword(DmEnv.myPwd());
        // 装载是串行写，4 条足够：外层统计 1 条 + 内层批次 1 条，留出余量即可。
        // 开大只会让院方实例承担更多并发写，收益为零。
        cfg.setMaximumPoolSize(4);
        cfg.setMinimumIdle(1);
        cfg.setPoolName("ccr-backfill");
        cfg.setConnectionTimeout(20_000);
        return new HikariDataSource(cfg);
    }

    /**
     * 把 URL 里的 socketTimeout 抬到 15 分钟。
     *
     * <p>A 院站点 URL 自带 {@code socketTimeout=15000}，含义是「服务端 15 秒没吐字节就断」。
     * 分批 INSERT 与 LIMIT 扫描都可能超过它，表现为装载跑到一半
     * {@code Connection is closed}——这正是本次要绕开的坑，不能在补数工具里重犯。
     */
    static String withLongSocketTimeout(String url) {
        String patched = url.replaceAll("(?i)([?&])socketTimeout=\\d+", "$1socketTimeout=900000");
        if (patched.matches("(?i).*socketTimeout=.*")) {
            return patched;
        }
        return patched + (patched.contains("?") ? "&" : "?") + "socketTimeout=900000";
    }

    private static void usage() {
        System.out.println("""
                用法: java -Dallow.prod=true -cp ".;<runtime-cp>" Backfill --task <t> --batch <b> [选项]
                  --task fact_lab|fact_observation|derived_sofa   要补的表
                  --batch 20261107                  取自 STG 的完整批次号
                  --max-chunks N                    fact_observation 样本模式（不写检查点、不清旧数据）
                  --allow-long                      fact_observation 全量：声明已协调夜间窗口
                  --dry                             只验证连接，不装载
                """);
    }

    private Backfill() {
    }
}
