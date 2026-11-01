import com.ccr.config.DataSourceProperties;
import com.ccr.core.FactMedicationLoader;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.Reconciliation;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/**
 * 只跑 {@code fact_medication}（T3.2 的第三张表）。
 *
 * <p><b>为什么不并进 {@code FactOnly}：</b>{@code FactOnly} 一次跑五张表，
 * 任一张失败不影响其余，但输出都混在同一个文件里。新表首次落地时
 * 需要单独观察它的对账明细（尤其「隔离」里那 14.2% 的孤儿归因），
 * 混在别处会让排查变成翻日志。
 *
 * <p>用法：{@code java MedOnly <A|B> [batch]}
 */
public class MedOnly {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        // 生产库护栏：这是重度装载，业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("MedOnly", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        Supplier<javax.sql.DataSource> etl = reg::getEtl;

        // 直接写标准输出：先前用 PrintWriter 包文件，进程异常终止时
        // 缓冲里的内容全丢，导致「有进程、无输出」这种无法排查的状态
        System.out.println("side=" + side + " batch=" + batch);
        System.out.println();
        long t0 = System.currentTimeMillis();
        try {
            Reconciliation rec = new FactMedicationLoader(etl, DB, mysql).load(batch);
            long sec = (System.currentTimeMillis() - t0) / 1000;
            System.out.println((rec.balanced() ? "[通过] " : "[未通过] ") + rec.taskCode()
                    + "：源=" + rec.sourceValidCount()
                    + " 入仓=" + rec.loadedCount()
                    + " 过滤=" + rec.filteredCount()
                    + " 隔离=" + rec.quarantinedCount() + "  " + sec + " s");
            for (String r : rec.reasons()) {
                System.out.println("   · " + r);
            }
        } catch (Exception e) {
            long sec = (System.currentTimeMillis() - t0) / 1000;
            System.out.println("失败：" + sec + " s  " + e);
            e.printStackTrace(System.out);
        } finally {
            reg.close();
        }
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
        p.getResearch().setUrl(url);
        p.getResearch().setUsername(user);
        p.getResearch().setPassword(pwd);
        return p;
    }
}
