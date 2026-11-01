import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMapping;
import com.ccr.etl.stg.StgMappings;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 补跑上一轮失败/未通过的表。
 *
 * <p><b>为什么只跑这几张：</b>上一轮全量已完成，18 张表通过；剩三处要重跑：
 * <ol>
 *   <li>A 院 abs：报 30 行「未归因」，实为抽取期间源表新增（已改为按游标界定）；</li>
 *   <li>B 院 observe：报 1 行「未归因」，同上；</li>
 *   <li>A/B 院 LIS：A 院 508 秒失败；B 院抽到 0 行（编码写死 A 院的，已改为按站点配置）。</li>
 * </ol>
 *
 * <p>走真实 {@code StgExtractor.from()}，不覆盖 URL 的 socketTimeout。
 */
public class StgRerun {

    private static final String BATCH = System.getProperty("batch", "full-20261101");

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("stg-rerun.txt"), StandardCharsets.UTF_8)) {
            out.println("load_batch = " + BATCH);
            out.println();

            out.println("########## A 院 ##########");
            out.flush();
            runSide(out, "A", aProps(),
                    StgMappings.lis(StgMappings.LIS_SOFA_CODES),
                    StgMappings.abs());

            out.println();
            out.println("########## B 院 ##########");
            out.flush();
            runSide(out, "B", bProps(),
                    StgMappings.lis(StgMappings.LIS_SOFA_CODES_B),
                    StgMappings.observe());
        }
        System.out.println("已写入 stg-rerun.txt");
    }

    private static void runSide(PrintWriter out, String side, DataSourceProperties props,
                                StgMapping... targets) {
        DataSourceRegistry reg = new DataSourceRegistry(props);
        StgExtractor ex = StgExtractor.from(props, reg);
        try {
            for (StgMapping m : targets) {
                out.println("=== " + m.stgTable() + "（" + side + " 院）===");
                out.flush();
                long t0 = System.currentTimeMillis();
                try {
                    Reconciliation rec = ex.extract(new EtlTask(1L, "etl_" + m.stgTable(), BATCH,
                            EtlTaskStatus.RUNNING, "rerun", null, 1, null), m);
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    out.println("  " + rec.describeImbalance());
                    out.println("  " + (rec.balanced() ? "✅" : "❌")
                            + " source=" + rec.sourceValidCount()
                            + " loaded=" + rec.loadedCount()
                            + " filtered=" + rec.filteredCount()
                            + " quarantined=" + rec.quarantinedCount()
                            + "  耗时 " + sec + " s");
                    for (String r : rec.reasons()) {
                        out.println("    · " + r);
                    }
                } catch (Exception e) {
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    out.println("  【失败】" + sec + " s  " + one(e));
                }
                out.flush();
            }
        } finally {
            reg.close();
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 180 ? s.substring(0, 180) : s;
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
        p.getIcu().setLisSofaCodes(StgMappings.LIS_SOFA_CODES_B);
        p.getResearch().setUrl(DmEnv.dmUrl());
        p.getResearch().setUsername(DmEnv.dmUser());
        p.getResearch().setPassword(DmEnv.dmPwd());
        return p;
    }
}
