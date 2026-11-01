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
 * 两侧十张 STG 表全量抽取，走真实装配路径 {@link StgExtractor#from}。
 *
 * <p><b>与 {@code StgExtractorE2E} 的区别：</b>后者跳过百万级大表，只能证明
 * 「SQL 能执行、对账逻辑对」；本工具<b>不跳过任何表</b>，是一轮真正可用的数据装载，
 * 结果直接留给 CORE / 事实层当上游。
 *
 * <p><b>站点配置一字不改</b>：不覆盖 URL 的 socketTimeout，证明
 * {@code DataSourceRegistry.getEtl()} 的修复本身就够——不需要院方配合改配置。
 *
 * <p>每张表独立提交（{@code StgExtractor} 内部按批提交），某张失败不影响其余；
 * 失败的表在结果里标出来，便于单独重跑。
 */
public class StgFullLoad {

    private static final String BATCH = System.getProperty("batch",
            "full-" + java.time.LocalDate.now().toString().replace("-", ""));

    public static void main(String[] args) throws Exception {
        // 生产库护栏：全量 STG 抽取，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("StgFullLoad", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("stg-full-load.txt"), StandardCharsets.UTF_8)) {

            out.println("load_batch = " + BATCH);
            out.println("走 StgExtractor.from() → DataSourceRegistry.getEtl()");
            out.println("站点 URL 的 socketTimeout 保持原值不变");
            out.println();

            List<String> summary = new ArrayList<>();

            out.println("########## A 院 MariaDB ##########");
            out.flush();
            runSide(out, summary, "A", aProps());

            out.println();
            out.println("########## B 院 达梦 ##########");
            out.flush();
            runSide(out, summary, "B", bProps());

            out.println();
            out.println("########## 汇总 ##########");
            for (String s : summary) {
                out.println("  " + s);
            }
        }
        System.out.println("已写入 stg-full-load.txt");
    }

    private static void runSide(PrintWriter out, List<String> summary,
                                String side, DataSourceProperties props) {
        DataSourceRegistry reg = new DataSourceRegistry(props);
        StgExtractor ex = StgExtractor.from(props, reg);
        try {
            for (StgMapping m : mappingsFor(side)) {
                out.println("=== " + m.stgTable() + " ===");
                out.flush();
                long t0 = System.currentTimeMillis();
                try {
                    Reconciliation rec = ex.extract(new EtlTask(1L, "etl_" + m.stgTable(), BATCH,
                            EtlTaskStatus.RUNNING, "full", null, 1, null), m);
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
                    summary.add(side + " " + pad(m.stgTable()) + (rec.balanced() ? " ✅ " : " ❌ ")
                            + rec.loadedCount() + " 行，" + sec + " s");
                } catch (Exception e) {
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    out.println("  【失败】" + sec + " s  " + one(e));
                    summary.add(side + " " + pad(m.stgTable()) + " ❌ 失败，" + sec + " s");
                }
                out.flush();
            }
        } finally {
            reg.close();
        }
    }

    /**
     * 按站点取映射列表——LIS 一项的编码两院不同，不能共用 {@code StgMappings.all()}。
     * <p>
     * 这正是本轮暴露的问题：{@code all()} 里 {@code lis()} 用 A 院写死的编码，
     * 在 B 院抽到 0 行，而 scope 机制让对账报「通过 0 = 0」，一路绿灯。
     */
    private static List<StgMapping> mappingsFor(String side) {
        List<StgMapping> list = new ArrayList<>();
        for (StgMapping m : StgMappings.all()) {
            if ("stg_patient_info_lis_item".equals(m.stgTable())) {
                list.add(StgMappings.lis("B".equals(side)
                        ? StgMappings.LIS_SOFA_CODES_B
                        : StgMappings.LIS_SOFA_CODES));
            } else {
                list.add(m);
            }
        }
        return list;
    }

    private static String pad(String s) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < 32) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    private static DataSourceProperties aProps() {
        DataSourceProperties p = new DataSourceProperties();
        p.getIcu().setUrl(DmEnv.myUrl());
        p.getIcu().setUsername(DmEnv.myUser());
        p.getIcu().setPassword(DmEnv.myPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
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
        // B 院 LIS 编码与 A 院不同，必须显式指定（实测 200050/100010/100210）
        p.getIcu().setLisSofaCodes(StgMappings.LIS_SOFA_CODES_B);
        p.getResearch().setUrl(DmEnv.dmUrl());
        p.getResearch().setUsername(DmEnv.dmUser());
        p.getResearch().setPassword(DmEnv.dmPwd());
        return p;
    }
}
