import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMappings;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * 抽完 LIS 全部分片（三片：血小板 / 总胆红素 / 肌酐）。
 *
 * <p><b>为什么单独一个工具：</b>LIS 是全项目唯一单批 50 秒的表，
 * 全量抽取跑了 91 秒就被切断、只落下 30 万行。它必须靠
 * {@code DataSourceRegistry.getEtl()}（socketTimeout 放宽到 10 分钟）才跑得完。
 *
 * <p><b>编码必须按站点给：</b>两院 LIS 编码体系完全不同
 * （A 院 502227/502330/502338，B 院 200050/100010/100210）。
 * 用错编码不会报错，只会静默抽到 0 行——见 StgMappings.lis(List) 的注释。
 *
 * <p><b>【必须一次传全部三片，不能逐片各调一次】</b>这一点踩过：
 * {@code StgExtractor.extractShard} 用 {@code load_batch + "@s" + shardIndex}
 * 区分分片批号。若逐片单独调用，每次传的单片映射里 {@code shardIndex} 恒为 0，
 * 三片全落在 {@code @s0} 上——后一片的「清理本批」会把前一片刚搬的行删掉，
 * 再插入自己的 36 万行，于是最终只留下一片的数据，且对账报
 * 「入仓比源多 N 行」。正确做法是<b>一次调用传入完整的三片映射</b>，
 * 由 {@code extract} 内部循环，批号自然分成 {@code @s0/@s1/@s2}。
 *
 * <p>用法：{@code java LisFullLoad <A|B>}
 */
public class LisFullLoad {

    public static void main(String[] args) throws Exception {
        // 生产库护栏：LIS 三片全量抽取约需 9 小时，属最重的操作之一，
        // 业务时段一律拒绝（详见 ProdGuard）
        ProdGuard.check("LisFullLoad", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = System.getProperty("batch", "full-20261101");

        DataSourceProperties p = "B".equals(side) ? bProps() : aProps();
        var codes = "B".equals(side) ? StgMappings.LIS_SOFA_CODES_B : StgMappings.LIS_SOFA_CODES;

        try (PrintWriter out = new PrintWriter(
                new File("lis-full-load-" + side + ".txt"), StandardCharsets.UTF_8)) {
            out.println("side=" + side + "  batch=" + batch + "  codes=" + codes);
            out.println("一次调用跑完三片（批号自动分为 @s0/@s1/@s2）");
            out.println();

            DataSourceRegistry reg = new DataSourceRegistry(p);
            StgExtractor ex = StgExtractor.from(p, reg);
            long t0 = System.currentTimeMillis();
            try {
                Reconciliation rec = ex.extract(new EtlTask(1L,
                                "etl_stg_patient_info_lis_item", batch,
                                EtlTaskStatus.RUNNING, "lis", null, 1, null),
                        StgMappings.lis(codes));
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println(rec.describeImbalance());
                out.println((rec.balanced() ? "✅" : "❌")
                        + " source=" + rec.sourceValidCount()
                        + " loaded=" + rec.loadedCount()
                        + " filtered=" + rec.filteredCount()
                        + " quarantined=" + rec.quarantinedCount()
                        + "  耗时 " + sec + " s（" + (sec / 60) + " min）");
                for (String r : rec.reasons()) {
                    out.println("    · " + r);
                }
            } catch (Exception e) {
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println("【失败】" + sec + " s  " + e);
            } finally {
                reg.close();
            }
        }
        System.out.println("已写入 lis-full-load-" + side + ".txt");
    }

    private static DataSourceProperties aProps() {
        DataSourceProperties p = new DataSourceProperties();
        p.getIcu().setUrl(DmEnv.myUrl());
        p.getIcu().setUsername(DmEnv.myUser());
        p.getIcu().setPassword(DmEnv.myPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getIcu().setLisSofaCodes(StgMappings.LIS_SOFA_CODES);
        p.getResearch().setUrl(DmEnv.myUrl());
        p.getResearch().setUsername(DmEnv.myUser());
        p.getResearch().setPassword(DmEnv.myPwd());
        return p;
    }

    private static DataSourceProperties bProps() {
        DataSourceProperties p = new DataSourceProperties();
        p.getIcu().setUrl(DmEnv.dmUrl());
        p.getIcu().setUsername(DmEnv.dmUser());
        p.getIcu().setPassword(DmEnv.dmPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
        // B 院编码与 A 院完全不同，必须显式给
        p.getIcu().setLisSofaCodes(StgMappings.LIS_SOFA_CODES_B);
        p.getResearch().setUrl(DmEnv.dmUrl());
        p.getResearch().setUsername(DmEnv.dmUser());
        p.getResearch().setPassword(DmEnv.dmPwd());
        return p;
    }
}
