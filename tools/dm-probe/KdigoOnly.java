import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.derived.DerivedKdigoLoader;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * 单独跑 KDIGO 分期，验证「算法 + 取数」是否真的能产出结果。
 *
 * <p><b>为什么必须实跑：</b>{@code KdigoStage} 有 20+ 用例、DDL 也建好了，
 * 但过去一直没有任何装载器 —— 清单上打着 ✅，页面上却是 0 行。
 * 一个测得很全的算法如果没接上数据，等于没有。这条链路必须用真库数字证明。
 *
 * <p>用法：{@code java KdigoOnly <A|B> [batch]}
 */
public class KdigoOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：重度装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("KdigoOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        // 肌酐编码按站点取：A 院 502338、B 院 100210
        String creatinineCode = p.getIcu().getLisSofaCodes().get(2);
        try (PrintWriter out = new PrintWriter(
                new File("kdigo-only-" + side + ".txt"), StandardCharsets.UTF_8)) {
            out.println("side=" + side + " 肌酐编码=" + creatinineCode);
            long t0 = System.currentTimeMillis();
            try {
                Reconciliation rec = new DerivedKdigoLoader(reg::getEtl, DB, creatinineCode)
                        .load(batch);
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println((rec.balanced() ? "✅" : "❌") + " 源=" + rec.sourceValidCount()
                        + " 入仓=" + rec.loadedCount() + "  " + sec + " s");
                out.println(rec.describeImbalance());
                for (String r : rec.reasons()) {
                    out.println("     · " + r);
                }
            } catch (Exception e) {
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println("❌ " + sec + " s  " + e);
                e.printStackTrace(out);
            }
        } finally {
            reg.close();
        }
        System.out.println("已写入 kdigo-only-" + side + ".txt");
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
