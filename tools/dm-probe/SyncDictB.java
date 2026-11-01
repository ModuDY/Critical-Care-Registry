import com.ccr.config.DataSourceProperties;
import com.ccr.core.DimItemDictionaryLoader;
import com.ccr.db.DataSourceRegistry;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 同步 B 院四类字典（lab / abs / observe / io），并先确认源库有对应配置表。
 *
 * <p><b>为什么必须先做这一步：</b>B 院 {@code dim_item} 现在只有 295 项
 * （A 院 1,927 项），缺 {@code io} 模块全部 1,722 项。
 * 事实层用 dim_item 做白名单，字典缺项会把整批数据静默判成「非白名单过滤」——
 * 对账仍平衡，但事实表里少一大半，且日志只显示「非白名单 item_code」，
 * 看不出根因是字典没同步。
 */
public class SyncDictB {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        // 先看源库有哪些字典配置表
        String url = DmEnv.dmUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("=== 源库字典配置表 ===");
        try (Connection c = DriverManager.getConnection(url, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='ZING_ICU_DB_PROD'"
                             + " AND (TABLE_NAME LIKE 'CONFIG%' OR TABLE_NAME LIKE '%ITEM%')"
                             + " ORDER BY TABLE_NAME")) {
            while (rs.next()) {
                System.out.println("  " + rs.getString(1));
            }
        } catch (Exception e) {
            System.out.println("  查询失败: " + e.getMessage());
        }

        DataSourceProperties p = new DataSourceProperties();
        p.getIcu().setUrl(DmEnv.dmUrl());
        p.getIcu().setUsername(DmEnv.dmUser());
        p.getIcu().setPassword(DmEnv.dmPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getResearch().setUrl(DmEnv.dmUrl());
        p.getResearch().setUsername(DmEnv.dmUser());
        p.getResearch().setPassword(DmEnv.dmPwd());

        DataSourceRegistry reg = new DataSourceRegistry(p);
        try {
            System.out.println();
            System.out.println("=== 字典同步 ===");
            for (String module : new String[]{"lab", "abs", "observe", "io"}) {
                long t0 = System.currentTimeMillis();
                try {
                    DimItemDictionaryLoader loader = new DimItemDictionaryLoader(
                            reg::getIcu, reg::getEtl, p.getIcu().getSchema(), DB, module);
                    DimItemDictionaryLoader.Result r = loader.load();
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    System.out.println("  " + (r.balanced() ? "✅" : "❌") + " " + module
                            + "：源 " + r.sourceCount() + "，新增 " + r.insertedCount()
                            + "，更新 " + r.updatedCount() + "，" + sec + " s");
                } catch (Exception e) {
                    System.out.println("  ❌ " + module + "：" + e.getMessage());
                }
            }
        } finally {
            reg.close();
        }
    }
}
