import com.ccr.core.DimItemDictionaryLoader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 观测字典真库同步验证（两院各跑一次 + 幂等重跑）。
 *
 * <p>只读源库 {@code config_observe_item}，只写目标库 {@code dim_item} 的
 * {@code observe} 模块；检验与血气字典必须保持不变。
 */
public class DimObserveItemLoadE2E {

    private static final String SRC_DB = "zing_icu_db_prod";
    private static final String TGT_DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("dim-observe-item-load-e2e.txt"), StandardCharsets.UTF_8)) {

            site(out, "A 院 MariaDB", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
            site(out, "B 院 DM8", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
        }
        System.out.println("已写入 dim-observe-item-load-e2e.txt");
    }

    private static void site(PrintWriter out, String label, String url, String user,
                             String pwd, boolean mysql) throws Exception {
        out.println("########## " + label);
        out.println("  同步前：" + counts(url, user, pwd));

        DimItemDictionaryLoader loader = new DimItemDictionaryLoader(
                () -> new DriverManagerDataSource(url, user, pwd),
                () -> new DriverManagerDataSource(url, user, pwd),
                SRC_DB, TGT_DB, "observe");

        DimItemDictionaryLoader.Result first = loader.load();
        out.println("  首次：源=" + first.sourceCount() + " 新增=" + first.insertedCount()
                + " 更新=" + first.updatedCount() + " 平衡=" + first.balanced());

        DimItemDictionaryLoader.Result second = loader.load();
        out.println("  重跑：源=" + second.sourceCount() + " 新增=" + second.insertedCount()
                + " 更新=" + second.updatedCount() + " 平衡=" + second.balanced());

        out.println("  同步后：" + counts(url, user, pwd));
        out.println("  is_number 分布：" + isNumberDist(url, user, pwd));
        out.println();
    }

    /** 三个字典模块的行数 + 观测模块 is_number 分布，用于确认未越界影响他人数据。 */
    private static String counts(String url, String user, String pwd) throws Exception {
        String sql = "SELECT source_module, COUNT(*) AS n FROM " + TGT_DB + ".dim_item"
                + " GROUP BY source_module ORDER BY source_module";
        StringBuilder sb = new StringBuilder();
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(rs.getString(1)).append("=").append(rs.getLong(2));
            }
        }
        return sb.toString();
    }

    private static String isNumberDist(String url, String user, String pwd) throws Exception {
        String sql = "SELECT COALESCE(is_number,'(null)') AS v, COUNT(*) AS n FROM " + TGT_DB
                + ".dim_item WHERE source_module = 'observe' GROUP BY is_number ORDER BY v";
        StringBuilder sb = new StringBuilder();
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(rs.getString(1)).append("=").append(rs.getLong(2));
            }
        }
        return sb.toString();
    }
}
