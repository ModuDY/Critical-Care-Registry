import com.ccr.config.DataSourceProperties;
import com.ccr.core.FactBloodgasLoader;
import com.ccr.core.FactInputLoader;
import com.ccr.core.FactLabLoader;
import com.ccr.core.FactOutputLoader;
import com.ccr.core.FactScoreLoader;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 只跑事实层（跳过耗时的字典与观测），用于把 A 院其余四张事实表先补齐。
 *
 * <p><b>为什么单独一个：</b>{@code FullLoadPipeline} 从字典开始按序跑完整个链路，
 * 观测一项就要数小时。<b>其余四张事实表不依赖观测</b>，串在它后面会让它们
 * 白等几个小时——而这四张正是 SOFA 六项、KDIGO 分期的数据来源，
 * 卡在这里等于派生层永远算不出来。
 *
 * <p>用法：{@code java FactOnly <A|B> [batch] [表名...]}
 */
public class FactOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：批量装载业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("FactOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        java.util.function.Supplier<javax.sql.DataSource> etl = reg::getEtl;

        Map<String, String> results = new LinkedHashMap<>();
        try (PrintWriter out = new PrintWriter(
                new File("fact-only-" + side + ".txt"), StandardCharsets.UTF_8)) {
            out.println("side=" + side + " batch=" + batch);
            out.println();

            run(out, results, "fact_lab", () ->
                    new FactLabLoader(etl, DB, mysql).load(batch));
            run(out, results, "fact_input", () ->
                    new FactInputLoader(etl, DB, mysql).load(batch));
            run(out, results, "fact_output", () ->
                    new FactOutputLoader(etl, DB, mysql).load(batch));
            run(out, results, "fact_score", () ->
                    new FactScoreLoader(etl, DB, mysql).load(batch));
            run(out, results, "fact_bloodgas", () ->
                    new FactBloodgasLoader(etl, DB, mysql).load(batch));

            out.println();
            out.println("########## 汇总");
            for (Map.Entry<String, String> e : results.entrySet()) {
                out.println("  " + e.getKey() + "  " + e.getValue());
            }
        } finally {
            reg.close();
        }
        System.out.println("已写入 fact-only-" + side + ".txt");
    }

    private static void run(PrintWriter out, Map<String, String> results,
                            String name, LoadCall call) {
        long t0 = System.currentTimeMillis();
        try {
            Reconciliation rec = call.load();
            long sec = (System.currentTimeMillis() - t0) / 1000;
            String mark = rec.balanced() ? "✅" : "❌";
            out.println(mark + " " + name + "：源=" + rec.sourceValidCount()
                    + " 入仓=" + rec.loadedCount()
                    + " 过滤=" + rec.filteredCount()
                    + " 隔离=" + rec.quarantinedCount() + "  " + sec + " s");
            for (String r : rec.reasons()) {
                out.println("     · " + r);
            }
            results.put(name, mark + " 入仓 " + rec.loadedCount() + "，" + sec + " s");
        } catch (Exception e) {
            long sec = (System.currentTimeMillis() - t0) / 1000;
            out.println("❌ " + name + "：" + sec + " s  " + one(e));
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
        return s.length() > 200 ? s.substring(0, 200) : s;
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
