import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.derived.DerivedApache2Loader;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * 单独跑 APACHE II，验证「算法 + 取数」是否真能产出结果。
 *
 * <p><b>为什么必须实跑：</b>{@code Apache2Score} 的 12 项分档都有用例，
 * 但 {@code derived_apache2} 两侧长期是 0 行。算法正确不等于链路可用，
 * 必须用真库数字证明——包括证明「哪些项确实算得出来、哪些确实没有来源」。
 *
 * <p>用法：{@code java Apache2Only <A|B> [batch]}
 */
public class Apache2Only {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：重度装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("Apache2Only", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        String creatinineCode = p.getIcu().getLisSofaCodes().get(2);
        try (PrintWriter out = new PrintWriter(
                new File("apache2-only-" + side + ".txt"), StandardCharsets.UTF_8)) {
            out.println("side=" + side + " 肌酐编码=" + creatinineCode);
            long t0 = System.currentTimeMillis();
            try {
                Reconciliation rec = new DerivedApache2Loader(reg::getEtl, DB, creatinineCode)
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
        System.out.println("已写入 apache2-only-" + side + ".txt");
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
