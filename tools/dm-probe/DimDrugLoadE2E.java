import com.ccr.config.DataSourceProperties;
import com.ccr.core.DimDrugItemLoader;
import com.ccr.db.DataSourceRegistry;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 药品字典同步验证（{@code config_drug} → {@code dim_item(source_module='drug')}）。
 *
 * <p><b>为什么用 {@link DataSourceRegistry} 而不是 DriverManagerDataSource：</b>
 * 后者直接吃 {@code application.yml} 里的 URL，带 {@code socketTimeout=15000}。
 * 字典同步在 15,000 行源表上要逐项比对并写 8,745 行，超过 15 秒即被服务端切断，
 * 表现是 {@code Connection is closed} 且看不出是超时——而 ETL 池把超时放宽到可用水平。
 *
 * <p>用法：{@code java DimDrugLoadE2E <A|B>}
 */
public class DimDrugLoadE2E {

    private static final String TGT_DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);

        DataSourceProperties p = props(side);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        try {
            System.out.println("########## " + side + " 院 药品字典同步");
            System.out.println("  同步前 dim_item 各模块=" + moduleCounts(mysql));

            // 源与目标都在本院库：A 院两库同实例（MariaDB），B 院研究库在 DM
            DimDrugItemLoader loader = new DimDrugItemLoader(
                    reg::getIcu, reg::getEtl, "zing_icu_db_prod", TGT_DB);
            DimDrugItemLoader.Result rec = loader.load();
            System.out.println("  对账：" + (rec.balanced() ? "通过" : "未通过")
                    + " 源=" + rec.sourceCount() + " 新增=" + rec.insertedCount()
                    + " 更新=" + rec.updatedCount() + " 合计=" + rec.processedCount());

            System.out.println("  同步后 dim_item 各模块=" + moduleCounts(mysql));
            System.out.println("  drug 模块行数=" + query(mysql,
                    "SELECT COUNT(*) FROM " + TGT_DB + ".dim_item WHERE source_module='drug'"));

            // 幂等：再跑一次，行数不变、新增为 0
            DimDrugItemLoader.Result rec2 = loader.load();
            System.out.println("  二次运行：" + (rec2.balanced() ? "通过" : "未通过")
                    + " 源=" + rec2.sourceCount() + " 新增=" + rec2.insertedCount()
                    + " 更新=" + rec2.updatedCount());
            System.out.println("  二次后 drug 行数=" + query(mysql,
                    "SELECT COUNT(*) FROM " + TGT_DB + ".dim_item WHERE source_module='drug'"));
        } finally {
            reg.close();
        }
    }

    /**
     * 各模块行数。
     *
     * <p>DM 侧不支持 {@code GROUP_CONCAT}，用字符串聚合得换写法；
     * 这里两侧都用「逐行读出来再拼接」，避免为一行统计引入方言分支。
     */
    private static String moduleCounts(boolean mysql) {
        StringBuilder sb = new StringBuilder();
        try (Connection c = connect(mysql);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT source_module, COUNT(*) AS n FROM "
                     + TGT_DB + ".dim_item GROUP BY source_module ORDER BY source_module")) {
            while (rs.next()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(rs.getString(1)).append('=').append(rs.getString(2));
            }
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }

    private static String query(boolean mysql, String sql) {
        try (Connection c = connect(mysql);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? String.valueOf(rs.getString(1)) : "(空)";
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
    }

    /** 本院研究库连接（A=MariaDB / B=DM） */
    private static Connection connect(boolean mysql) throws Exception {
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=600000");
        return DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 100 ? m.substring(0, 100) : m;
    }

    /**
     * 两侧连接参数。
     *
     * <p><b>目标库必须跟着 side 走，不能写死 A 院：</b>先前把研究库固定成
     * {@code DmEnv.myUrl()}，于是跑 B 院时源读 DM 的 {@code config_drug}、
     * 却写进了 A 院的 {@code dim_item}——3,806 个 B 院编码污染了 A 院研究库。
     * 两院研究库是独立实例（A=MariaDB / B=DM），{@code dim_item} 唯一键是
     * {@code (source_module, item_code)}，同名不同义会被覆盖且不报错。
     */
    private static DataSourceProperties props(String side) {
        DataSourceProperties p = new DataSourceProperties();
        boolean mysql = "A".equals(side);
        String srcUrl = mysql ? DmEnv.myUrl() : DmEnv.dmUrl();
        String srcUser = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String srcPwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        p.getIcu().setUrl(srcUrl);
        p.getIcu().setUsername(srcUser);
        p.getIcu().setPassword(srcPwd);
        p.getIcu().setSchema("zing_icu_db_prod");
        // 目标 = 本院研究库，与 side 一致
        p.getResearch().setUrl(srcUrl);
        p.getResearch().setUsername(srcUser);
        p.getResearch().setPassword(srcPwd);
        return p;
    }
}
