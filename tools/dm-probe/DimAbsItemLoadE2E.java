import com.ccr.core.DimAbsItemLoader;
import com.ccr.core.DimItemDictionaryLoader;

import javax.sql.DataSource;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 血气字典真库验证：同步 config_abs_item → dim_item(source_module='abs')，连跑两次核对幂等。
 * 源库只读；目标库仅按 source_module='abs' 计数，不触碰检验白名单。
 */
public class DimAbsItemLoadE2E {

    private static final String SOURCE = "zing_icu_db_prod";
    private static final String TARGET = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String site = args.length == 0 ? "all" : args[0];
        try (PrintWriter out = new PrintWriter(
                new File("dim-abs-item-load-e2e-" + site + ".txt"), StandardCharsets.UTF_8)) {
            if (site.equals("all") || site.equals("mariadb")) {
                run(out, "MariaDB", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
            }
            if (site.equals("all") || site.equals("dm")) {
                run(out, "DM8", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
            }
        }
        System.out.println("已写入 dim-abs-item-load-e2e-" + site + ".txt");
    }

    private static void run(PrintWriter out, String name, String url, String user, String pwd)
            throws Exception {
        DataSource ds = new SingleConnDataSource(url, user, pwd);
        DimAbsItemLoader loader = new DimAbsItemLoader(() -> ds, () -> ds, SOURCE, TARGET);
        out.println("[" + name + "]");
        DimItemDictionaryLoader.Result first = loader.load();
        long afterFirst = count(ds);
        DimItemDictionaryLoader.Result second = loader.load();
        long afterSecond = count(ds);

        out.println("  first: source=" + first.sourceCount() + ", inserted=" + first.insertedCount()
                + ", updated=" + first.updatedCount() + ", absRows=" + afterFirst);
        out.println("  second: source=" + second.sourceCount() + ", inserted=" + second.insertedCount()
                + ", updated=" + second.updatedCount() + ", absRows=" + afterSecond);
        boolean valid = first.balanced() && second.balanced()
                && afterFirst == first.sourceCount() && afterSecond == first.sourceCount()
                && second.insertedCount() == 0
                && second.updatedCount() == second.sourceCount();
        out.println("  idempotent=" + valid);
        if (!valid) {
            throw new IllegalStateException(name + " 血气字典真库验证失败");
        }
        out.println("  labRowsUntouched=" + countModule(ds, "lab"));
    }

    private static long count(DataSource ds) throws Exception {
        return countModule(ds, "abs");
    }

    private static long countModule(DataSource ds, String module) throws Exception {
        try (Connection c = ds.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TARGET
                     + ".dim_item WHERE source_module='" + module + "'")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }
}
