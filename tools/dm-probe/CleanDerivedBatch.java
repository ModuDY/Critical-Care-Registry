import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;

/**
 * 删除派生表里过期的批号，只保留最新一批。
 *
 * <p><b>为什么必须处理：</b>{@code derived_sofa} 的两个批号各写了 6,623 行
 * （{@code prod-20261101} 与 {@code full-20261101}），全表 13,246 行。
 * 派生表按「一个停留一行」设计，重复批次会让 {@code COUNT(*)} 翻倍，
 * 页面上「SOFA 已算 13,246 例」与「ICU 停留 6,623 例」并列，
 * 看起来像两个不同的队列，实际是同一批数据被写了两遍。
 *
 * <p>装载器的幂等只保证「同批重跑不重复」——换批号重跑会留下旧批，
 * 这是设计如此（历史可查）。但派生层是「当前计算结果」，不是历史流水，
 * 旧批留着只会造成统计歧义，故显式清理。
 *
 * <p>用法：{@code java CleanDerivedBatch <A|B> [保留的批号]}
 */
public class CleanDerivedBatch {

    private static final String DB = "zing_ccr_db_prod";
    private static final String[] TABLES = {"derived_sofa", "derived_apache2", "derived_kdigo"};

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String keep = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=600000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();

        try (Connection c = DriverManager.getConnection(url, user, pwd)) {
            c.setAutoCommit(true);
            for (String t : TABLES) {
                String sql = "DELETE FROM " + DB + "." + t + " WHERE load_batch <> ?";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, keep);
                    int n = ps.executeUpdate();
                    System.out.println("  " + t + "：删除非 " + keep + " 的行 " + n);
                } catch (Exception e) {
                    System.out.println("  " + t + "：跳过（" + cut(e.getMessage()) + "）");
                }
            }
        }
    }

    private static String cut(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 80 ? m.substring(0, 80) : m;
    }
}
