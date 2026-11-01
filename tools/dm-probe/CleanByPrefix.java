import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 分块删除指定表里指定前缀的批次（不删正式批次）。
 *
 * <p>用法：{@code java CleanByPrefix.java <table> <prefix1> [prefix2] ...}
 * <p>为什么分块：单条 DELETE 删几百万行会超过 socketTimeout，
 * 上一版一次性删就出现 {@code Socket error} 且一行都没删掉。
 */
public class CleanByPrefix {

    private static final String DB = "zing_ccr_db_prod";
    private static final int CHUNK = 20000;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: CleanByPrefix <table> <prefix> [prefix...]");
            return;
        }
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String table = args[0];
        StringBuilder where = new StringBuilder();
        for (int i = 1; i < args.length; i++) {
            if (where.length() > 0) {
                where.append(" OR ");
            }
            where.append("load_batch LIKE '").append(args[i]).append("%'");
        }

        System.out.println("=== A 院 " + table + " ===");
        clean(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), table, where.toString());
        System.out.println("=== B 院 " + table + " ===");
        clean(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), table, where.toString());
    }

    private static void clean(String url, String user, String pwd, String table, String where) {
        String longUrl = url.replace("socketTimeout=15000", "socketTimeout=600000");
        long total = 0;
        while (true) {
            try (Connection c = DriverManager.getConnection(longUrl, user, pwd);
                 Statement st = c.createStatement()) {
                st.setQueryTimeout(300);
                int n = st.executeUpdate("DELETE FROM " + DB + "." + table
                        + " WHERE " + where + " LIMIT " + CHUNK);
                total += n;
                if (n < CHUNK) {
                    break;
                }
            } catch (Exception e) {
                System.out.println("  中断于 " + total + " 行：" + one(e));
                break;
            }
        }
        System.out.println("  删除 " + total + " 行");
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 80 ? s.substring(0, 80) : s;
    }
}
