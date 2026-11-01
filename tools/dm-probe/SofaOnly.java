import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.derived.DerivedSofaLoader;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * 单独跑派生层 SOFA，并把缺项分布打出来。
 *
 * <p><b>为什么单独跑：</b>SOFA 依赖 fact_score（神经项）与 fact_bloodgas（呼吸项），
 * 而这两张事实表在双院是分批装载完成的。把它串在全链路末尾，
 * 会让人为了看「事实层补齐后 SOFA 能好多少」而等待几小时的观测装载——
 * 而 SOFA 根本不读 fact_observation。
 *
 * <p>缺项分布是本轮最关键的观察点：它直接反映「还有哪些事实源没接上」。
 * A 院从「6 项缺 3,682 个」改善到「3 项缺 2,590 个」，差的就是检验与出入量。
 *
 * <p>用法：{@code java SofaOnly <A|B> [batch]}
 */
public class SofaOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：重度装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("SofaOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        try {
            try (PrintWriter out = new PrintWriter(
                    new File("sofa-only-" + side + ".txt"), StandardCharsets.UTF_8)) {
                long t0 = System.currentTimeMillis();
                Reconciliation rec = new DerivedSofaLoader(reg::getEtl, DB).load(batch);
                long sec = (System.currentTimeMillis() - t0) / 1000;
                out.println((rec.balanced() ? "✅" : "❌") + " 源=" + rec.sourceValidCount()
                        + " 入仓=" + rec.loadedCount() + "  " + sec + " s");
                out.println(rec.describeImbalance());
                for (String r : rec.reasons()) {
                    out.println("     · " + r);
                }
            }
        } catch (Exception e) {
            System.out.println("❌ " + e);
            e.printStackTrace();
        } finally {
            reg.close();
        }
        System.out.println("已写入 sofa-only-" + side + ".txt");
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
