import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMapping;
import com.ccr.etl.stg.StgMappings;

/**
 * 最终验收：走真实装配路径 {@link StgExtractor#from}（内部用 registry.getEtl()），
 * 在<b>站点原始 15 秒 socketTimeout 配置不变</b>的前提下抽取大表。
 *
 * <p><b>这个探针与其它探针的区别：</b>其它探针都是自己 new 一个 DataSource 并把
 * URL 换成长超时，那只能证明「换个 URL 就能跑」；本探针不碰 URL，
 * 完全按生产装配走（{@code DataSourceRegistry.getEtl()}），
 * 证明的是「代码修复本身足够」，不需要院方改任何配置。
 *
 * <p>只跑 A 院 abs（153 万，最坏情况）与 B 院 doc_score，跑完清理。
 */
public class EtlPathE2E {

    private static final String BATCH = "etlpath_" + System.currentTimeMillis() / 1000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        // A 院：站点原始 socketTimeout=15000，一字不改
        run("A 院", aProps(), StgMappings.abs());
        // B 院：同样不改
        run("B 院", bProps(), StgMappings.docScore());

        System.out.println("完成");
    }

    private static void run(String side, DataSourceProperties props, StgMapping m) {
        DataSourceRegistry reg = new DataSourceRegistry(props);
        StgExtractor ex = StgExtractor.from(props, reg);
        long t0 = System.currentTimeMillis();
        try {
            Reconciliation rec = ex.extract(new EtlTask(1L, "etl_" + m.stgTable(), BATCH,
                    EtlTaskStatus.RUNNING, "etlpath", null, 1, null), m);
            System.out.println(side + " " + m.stgTable() + "  " + rec.describeImbalance()
                    + "  balanced=" + rec.balanced()
                    + "  " + (System.currentTimeMillis() - t0) / 1000 + " s");
            for (String r : rec.reasons()) {
                System.out.println("    · " + r);
            }
        } catch (Exception e) {
            System.out.println(side + " " + m.stgTable() + "  【失败】"
                    + (System.currentTimeMillis() - t0) / 1000 + " s  " + e);
        } finally {
            reg.close();
        }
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
        p.getResearch().setUrl(DmEnv.dmUrl());
        p.getResearch().setUsername(DmEnv.dmUser());
        p.getResearch().setPassword(DmEnv.dmPwd());
        return p;
    }
}
