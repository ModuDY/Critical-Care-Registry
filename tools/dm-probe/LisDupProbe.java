import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核查 LIS 源表在 (lis_item_code, check_time) 上的重复度。
 *
 * <p><b>要解释的现象：</b>B 院 LIS 三片各自报「入仓比源多 3141 / 1661 / 2084 行」，
 * 合计多 6,886。而 {@code source} 是 scope 内 COUNT、{@code loaded} 是实际插入数，
 * 同一个 WHERE 条件不可能插入得比 COUNT 多——除非「COUNT 之后源表又减少了」，
 * 或者<b>游标按 check_time 推进时，同一 check_time 的多行被跨批重复取到</b>。
 *
 * <p>第二种是真正危险的：{@code WHERE check_time > lastId} 用的是严格大于，
 * 若某一批的末尾 check_time 上还有未取完的行（因为 LIMIT 截断在中间），
 * 下一批会把整个 check_time 组跳过——这是「漏」，不是「多」。
 * 反过来「多」只可能来自 COUNT 与 INSERT 的时刻差，或唯一键没约束住。
 *
 * <p>因此这里查三件事：该 code 的时间窗内总行数、distinct check_time 数、
 * 以及同一 check_time 的最大重复次数。三者一起才能判断游标是否会跨批错位。
 */
public class LisDupProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        System.out.println("########## A 院 MariaDB ##########");
        probe(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), "502227");
        System.out.println();
        System.out.println("########## B 院 达梦 ##########");
        probe(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), "200050");
    }

    private static void probe(String url, String user, String pwd, String code) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            String w = "lis_item_code = '" + code + "' AND check_time >= '2024-10-01'";
            p(st, "  范围总行数        ", "SELECT COUNT(*) FROM " + SRC
                    + ".patient_info_lis_item WHERE " + w);
            p(st, "  distinct check_time", "SELECT COUNT(DISTINCT check_time) FROM " + SRC
                    + ".patient_info_lis_item WHERE " + w);
            p(st, "  同一时刻最大重复  ", "SELECT MAX(n) FROM (SELECT COUNT(*) AS n FROM " + SRC
                    + ".patient_info_lis_item WHERE " + w + " GROUP BY check_time) t");
            p(st, "  重复行总数        ", "SELECT SUM(n-1) FROM (SELECT COUNT(*) AS n FROM " + SRC
                    + ".patient_info_lis_item WHERE " + w + " GROUP BY check_time) t WHERE n > 1");
            p(st, "  id 主键是否唯一   ", "SELECT COUNT(*) - COUNT(DISTINCT id) FROM " + SRC
                    + ".patient_info_lis_item WHERE " + w);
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
            System.out.println(label + " 【失败】" + (m.length() > 60 ? m.substring(0, 60) : m));
        }
    }
}
