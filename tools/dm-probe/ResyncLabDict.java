import com.ccr.config.DataSourceProperties;
import com.ccr.core.DimItemDictionaryLoader;
import com.ccr.db.DataSourceRegistry;

/**
 * 重跑 lab 字典同步，验证「取数编码缺失自动补入」补丁生效。
 *
 * <p>预期：A 院源字典 10 条 + 补入 502330/502338 两条 = 12 条；
 * B 院源字典 11 条 + 补入 100010 一条 = 12 条。
 * 补入项的名称取自 STG 里的真实 `lis_item_name`，不是编造的。
 */
public class ResyncLabDict {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        run("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(),
                com.ccr.etl.stg.StgMappings.LIS_SOFA_CODES);
        run("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(),
                com.ccr.etl.stg.StgMappings.LIS_SOFA_CODES_B);
    }

    private static void run(String side, String url, String user, String pwd,
                            java.util.List<String> codes) {
        System.out.println("========== " + side + " ==========");
        DataSourceProperties p = new DataSourceProperties();
        p.getIcu().setUrl(url);
        p.getIcu().setUsername(user);
        p.getIcu().setPassword(pwd);
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getResearch().setUrl(url);
        p.getResearch().setUsername(user);
        p.getResearch().setPassword(pwd);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        try {
            DimItemDictionaryLoader loader = new DimItemDictionaryLoader(
                    reg::getIcu, reg::getEtl, p.getIcu().getSchema(), DB, "lab",
                    new java.util.LinkedHashSet<>(codes));
            DimItemDictionaryLoader.Result r = loader.load();
            System.out.println("  源 " + r.sourceCount() + "，新增 " + r.insertedCount()
                    + "，更新 " + r.updatedCount()
                    + "  " + (r.balanced() ? "✅" : "❌"));
        } catch (Exception e) {
            System.out.println("  ❌ " + e.getMessage());
        } finally {
            reg.close();
        }
    }
}
