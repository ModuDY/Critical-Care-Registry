import com.ccr.core.DimLabItemLoader;

import javax.sql.DataSource;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

/** 小规模真库验证：同步 LIS 白名单两次，核对行数与第二次幂等结果；源库只读。 */
public class DimLabItemLoadE2E {

    private static final String SOURCE = "zing_icu_db_prod";
    private static final String TARGET = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("dim-lab-item-load-e2e.txt"), StandardCharsets.UTF_8)) {
            run(out, "MariaDB", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
            run(out, "DM8", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
        }
        System.out.println("已写入 dim-lab-item-load-e2e.txt");
    }

    private static void run(PrintWriter out, String name, String url, String user, String pwd)
            throws Exception {
        DataSource ds = new SingleConnDataSource(url, user, pwd);
        DimLabItemLoader loader = new DimLabItemLoader(() -> ds, () -> ds, SOURCE, TARGET);
        out.println("[" + name + "]");
        DimLabItemLoader.Result first = loader.load();
        long afterFirst = count(ds);
        DimLabItemLoader.Result second = loader.load();
        long afterSecond = count(ds);

        out.println("  first: source=" + first.sourceCount() + ", inserted=" + first.insertedCount()
                + ", updated=" + first.updatedCount() + ", targetRows=" + afterFirst);
        out.println("  second: source=" + second.sourceCount() + ", inserted=" + second.insertedCount()
                + ", updated=" + second.updatedCount() + ", targetRows=" + afterSecond);
        boolean valid = first.balanced() && second.balanced()
                && afterFirst == first.sourceCount() && afterSecond == second.sourceCount()
                && second.insertedCount() == 0 && second.updatedCount() == second.sourceCount();
        out.println("  idempotent=" + valid);
        if (!valid) {
            throw new IllegalStateException(name + " LIS 白名单真库验证失败");
        }
    }

    private static long count(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TARGET
                     + ".dim_item WHERE source_module='lab'")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }
}
