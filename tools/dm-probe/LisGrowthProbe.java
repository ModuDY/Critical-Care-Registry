import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：验证「LIS 入仓比源多」是否来自源表在抽取期间增长。
 *
 * <p><b>推断：</b>B 院三片各多出 3,141 / 1,661 / 2,084 行，合计 6,886。
 * 而当前源表该范围的 COUNT 是 363,152，实际入仓 363,146——两者几乎相等。
 * 这说明<b>入仓数其实是对的，是分母（抽取开始时的 COUNT）偏小</b>：
 * LIS 抽取要 8 分钟，期间源系统仍在写检验结果。
 *
 * <p><b>为什么不能用「id <= 游标」修正：</b>LIS 的游标列是 {@code check_time}
 * 而不是 id（源 id 是随机 UUID，与时间无关）。而新增行的 {@code check_time}
 * 可能落在<b>已有区间中间</b>（补录前一天的检验），所以「check_time <= 游标终点」
 * 并不能圈住「本批已扫过的行」——它可能把补录进来的新行也算进分母，
 * 也可能漏掉游标之后插入但时间更早的行。
 *
 * <p>因此 LIS 的对账口径必须换一种思路：<b>用目标表实测去反推</b>，
 * 或用「主键区间的源侧行数」而不是「scope 内总行数」。
 * 本探针先把事实量清楚：当前各范围的实际行数，以及检查时间里是否有
 * 「近期补录、时间戳却在过去」的行。
 */
public class LisGrowthProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        System.out.println("########## B 院 达梦 ##########");
        probe(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(),
                new String[]{"200050", "100010", "100210"});
        System.out.println();
        System.out.println("########## A 院 MariaDB ##########");
        probe(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(),
                new String[]{"502227", "502330", "502338"});
    }

    private static void probe(String url, String user, String pwd, String[] codes) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            for (String code : codes) {
                String w = "lis_item_code = '" + code + "' AND check_time >= '2024-10-01'";
                System.out.println("  -- code " + code + " --");
                p(st, "    当前范围行数      ", "SELECT COUNT(*) FROM " + SRC
                        + ".patient_info_lis_item WHERE " + w);
                p(st, "    最大 check_time   ", "SELECT MAX(check_time) FROM " + SRC
                        + ".patient_info_lis_item WHERE " + w);
                // 近期写入（save_time 近 1 小时）但 check_time 早于最大值的行：
                // 这类「补录」正是无法用 check_time 游标圈定的部分
                p(st, "    近1小时入库行数   ", "SELECT COUNT(*) FROM " + SRC
                        + ".patient_info_lis_item WHERE " + w
                        + " AND save_time >= DATE_SUB(NOW(), INTERVAL 1 HOUR)");
                p(st, "    近1小时入库中最早check_time", "SELECT MIN(check_time) FROM " + SRC
                        + ".patient_info_lis_item WHERE " + w
                        + " AND save_time >= DATE_SUB(NOW(), INTERVAL 1 HOUR)");
            }
        } catch (Exception e) {
            System.out.println("  失败：" + e.getMessage());
        }
    }

    private static void p(Statement st, String label, String sql) {
        try {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery(sql)) {
                System.out.println(label + " = " + (rs.next() ? rs.getString(1) : "null"));
            }
        } catch (Exception e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            System.out.println(label + " 【失败】" + (m.length() > 50 ? m.substring(0, 50) : m));
        }
    }
}
