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
 * 只跑一个 LIS 分片，验证「getEtl() 放宽 socketTimeout 后能否完整搬完」。
 *
 * <p><b>背景：</b>LIS 完整 INSERT 实测<b>单批 5,000 行要 50–62 秒</b>
 * （{@code LisInsertTimingProbe}），远高于其余表的 5 秒。原因是从源库按
 * {@code check_time} 范围扫 + 回表取 20 多列，再写本库。之前生产代码注释里
 * 记的是「降到 5,000 后单批约 3.3 秒」，那个数字来自 COUNT 而非 INSERT，
 * 差了 15 倍。
 *
 * <p>因此 LIS 是唯一必须依赖放宽 socketTimeout 的表：不加就是每批必断。
 * 本工具只跑第一片（血小板，约 140 万行），把对账跑通即证明机制正确；
 * 三片全量约 9 小时，属于夜间调度范畴。
 */
public class LisShardE2E {

    private static final String BATCH = System.getProperty("batch", "full-20261101");

    public static void main(String[] args) throws Exception {
        // 生产库护栏：LIS 分片抽取，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("LisShardE2E", args, true);
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("lis-shard-e2e.txt"), StandardCharsets.UTF_8)) {
            out.println("load_batch = " + BATCH + "（只跑第 0 片：血小板 502227）");
            out.println();

            DataSourceProperties p = new DataSourceProperties();
            p.getIcu().setUrl(DmEnv.myUrl());
            p.getIcu().setUsername(DmEnv.myUser());
            p.getIcu().setPassword(DmEnv.myPwd());
            p.getIcu().setSchema("zing_icu_db_prod");
            p.getIcu().setLisSofaCodes(StgMappings.LIS_SOFA_CODES);
            p.getResearch().setUrl(DmEnv.myUrl());
            p.getResearch().setUsername(DmEnv.myUser());
            p.getResearch().setPassword(DmEnv.myPwd());

            DataSourceRegistry reg = new DataSourceRegistry(p);
            StgExtractor ex = StgExtractor.from(p, reg);
            long t0 = System.currentTimeMillis();
            try {
                Reconciliation rec = ex.extract(new EtlTask(1L,
                                "etl_stg_patient_info_lis_item", BATCH,
                                EtlTaskStatus.RUNNING, "lis", null, 1, null),
                        StgMappings.lis(StgMappings.LIS_SOFA_CODES));
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println(rec.describeImbalance());
                out.println("balanced=" + rec.balanced()
                        + " source=" + rec.sourceValidCount()
                        + " loaded=" + rec.loadedCount()
                        + " filtered=" + rec.filteredCount()
                        + " quarantined=" + rec.quarantinedCount()
                        + "  耗时 " + sec + " s (" + (sec / 60) + " min)");
                for (String r : rec.reasons()) {
                    out.println("  · " + r);
                }
            } catch (Exception e) {
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println("【失败】" + sec + " s  " + e);
            } finally {
                reg.close();
            }
        }
        System.out.println("已写入 lis-shard-e2e.txt");
    }
}
