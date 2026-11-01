import com.ccr.config.DataSourceProperties;
import com.ccr.core.DimItemDictionaryLoader;
import com.ccr.core.FactBloodgasLoader;
import com.ccr.core.FactInputLoader;
import com.ccr.core.FactLabLoader;
import com.ccr.core.FactObservationLoader;
import com.ccr.core.FactOutputLoader;
import com.ccr.core.FactScoreLoader;
import com.ccr.db.DataSourceRegistry;
import com.ccr.derived.DerivedSofaLoader;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 生产级全链路装载：按真实依赖顺序跑完「字典 → 事实 → 派生」。
 *
 * <p><b>为什么需要这个而不是继续用各条 E2E 探针：</b>那些探针是分次排查时写的，
 * 各自写死旧批号、只跑单条链路，且顺序靠自己记。真正要交付时需要的是一份
 * <b>可重复执行的完整序列</b>：字典必须先于事实（否则 item_id 找不到、
 * 大批数据被静默过滤成「非白名单」），事实必须先于派生（否则派生层算出空值）。
 * 顺序错了不会报错，只会让行数莫名变少——所以顺序必须固化在代码里。
 *
 * <p><b>顺序依据</b>（与各 Handler 的 {@code requiredPredecessors()} 一致）：
 * <pre>
 *   etl_core_dims        CORE 三层维表（停留窗口）
 *   etl_dim_*_items      四类字典（lab / abs / observe / io）
 *   fact_observation     前置：core_dims + dim_observe_items
 *   fact_lab             前置：core_dims + dim_lab_items
 *   fact_bloodgas        前置：core_dims + dim_abs_items
 *   fact_score           前置：core_dims
 *   fact_input/output    前置：core_dims + dim_io_items
 *   derived_sofa         前置：fact_score + fact_bloodgas
 * </pre>
 *
 * <p><b>不吞异常：</b>任一通道失败即记录并继续下一个（因为后续通道可能不依赖它），
 * 但最终汇总会列出失败清单并以非零退出码结束——让 CI/运维能判成败，
 * 而不是靠人翻日志。
 *
 * <p>用法：{@code java FullLoadPipeline <A|B> [batch] [--skip-lis]}
 */
public class FullLoadPipeline {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：全链路装载是最重的操作，业务时段一律拒绝（详见 ProdGuard）
        ProdGuard.check("FullLoadPipeline", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 && !args[1].startsWith("--")
                ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        Supplier<javax.sql.DataSource> etl = reg::getEtl;

        Map<String, String> results = new LinkedHashMap<>();

        try (PrintWriter out = new PrintWriter(
                new File("full-load-" + side + ".txt"), StandardCharsets.UTF_8)) {
            out.println("side=" + side + "  batch=" + batch + "  dialect="
                    + (mysql ? "mysql" : "dm"));
            out.println("顺序：字典 → 事实 → 派生（依据各 Handler 的 requiredPredecessors）");
            out.println();

            // ---------- 1. 四类字典 ----------
            // 必须先跑：事实层靠 dim_item 的 item_id 落库，字典缺项会让
            // 大批事实被当成「非白名单」静默过滤。
            out.println("########## 1. 字典同步（dim_item）");
            for (String module : new String[]{"lab", "abs", "observe", "io"}) {
                long t0 = System.currentTimeMillis();
                try {
                    DimItemDictionaryLoader loader = new DimItemDictionaryLoader(
                            reg::getIcu, etl, p.getIcu().getSchema(), DB, module);
                    DimItemDictionaryLoader.Result r = loader.load();
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    String mark = r.balanced() ? "✅" : "❌";
                    results.put("dim_" + module, mark + " 源 " + r.sourceCount()
                            + " 新增 " + r.insertedCount()
                            + " 更新 " + r.updatedCount() + "，" + sec + " s");
                    out.println("  " + mark + " dim_" + module + "：源 " + r.sourceCount()
                            + "，新增 " + r.insertedCount()
                            + "，更新 " + r.updatedCount() + "，" + sec + " s");
                } catch (Exception e) {
                    results.put("dim_" + module, "❌ " + one(e));
                    out.println("  ❌ dim_" + module + "：" + one(e));
                }
                out.flush();
            }

            // ---------- 2. 事实层 ----------
            out.println();
            out.println("########## 2. 事实层");

            run(out, results, "fact_observation", () ->
                    new FactObservationLoader(etl, DB, mysql).load(batch));

            run(out, results, "fact_lab", () ->
                    new FactLabLoader(etl, DB, mysql).load(batch));

            run(out, results, "fact_bloodgas", () ->
                    new FactBloodgasLoader(etl, DB, mysql).load(batch));

            run(out, results, "fact_score", () ->
                    new FactScoreLoader(etl, DB, mysql).load(batch));

            run(out, results, "fact_input", () ->
                    new FactInputLoader(etl, DB, mysql).load(batch));

            run(out, results, "fact_output", () ->
                    new FactOutputLoader(etl, DB, mysql).load(batch));

            // ---------- 3. 派生层 ----------
            // 依赖 fact_score（神经项）与 fact_bloodgas（呼吸项）。
            // 两者任一为空时会如实产出缺项较多的行，而不是报错——
            // 因此这里不设前置失败即中止，但要让人看到缺项分布。
            out.println();
            out.println("########## 3. 派生层（SOFA）");
            run(out, results, "derived_sofa", () ->
                    new DerivedSofaLoader(etl, DB).load(batch));

            // ---------- 汇总 ----------
            out.println();
            out.println("########## 汇总");
            int failed = 0;
            for (Map.Entry<String, String> e : results.entrySet()) {
                out.println("  " + e.getKey() + "  " + e.getValue());
                if (e.getValue().startsWith("❌")) {
                    failed++;
                }
            }
            out.println();
            out.println(failed == 0 ? "全部通道通过" : "有 " + failed + " 个通道失败");
            System.out.println("已写入 full-load-" + side + ".txt（失败 " + failed + " 个）");
            if (failed > 0) {
                System.exit(1);
            }
        } finally {
            reg.close();
        }
    }

    /** 跑一个事实/派生通道，统一记录与输出 */
    private static void run(PrintWriter out, Map<String, String> results,
                            String name, LoadCall call) {
        long t0 = System.currentTimeMillis();
        try {
            Reconciliation rec = call.load();
            long sec = (System.currentTimeMillis() - t0) / 1000;
            String mark = rec.balanced() ? "✅" : "❌";
            out.println("  " + mark + " " + name + "：源=" + rec.sourceValidCount()
                    + " 入仓=" + rec.loadedCount()
                    + " 过滤=" + rec.filteredCount()
                    + " 隔离=" + rec.quarantinedCount()
                    + "  " + sec + " s");
            for (String r : rec.reasons()) {
                out.println("       · " + r);
            }
            results.put(name, mark + " 入仓 " + rec.loadedCount() + "，" + sec + " s");
        } catch (Exception e) {
            long sec = (System.currentTimeMillis() - t0) / 1000;
            out.println("  ❌ " + name + "：" + sec + " s  " + one(e));
            results.put(name, "❌ " + one(e));
        }
        out.flush();
    }

    @FunctionalInterface
    private interface LoadCall {
        Reconciliation load() throws Exception;
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 180 ? s.substring(0, 180) : s;
    }

    private static DataSourceProperties props(String side) {
        DataSourceProperties p = new DataSourceProperties();
        boolean mysql = "A".equals(side);
        String url = mysql ? DmEnv.myUrl() : DmEnv.dmUrl();
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();

        p.getIcu().setUrl(url);
        p.getIcu().setUsername(user);
        p.getIcu().setPassword(pwd);
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getIcu().setLisSofaCodes(mysql
                ? com.ccr.etl.stg.StgMappings.LIS_SOFA_CODES
                : com.ccr.etl.stg.StgMappings.LIS_SOFA_CODES_B);

        p.getResearch().setUrl(url);
        p.getResearch().setUsername(user);
        p.getResearch().setPassword(pwd);
        return p;
    }
}
