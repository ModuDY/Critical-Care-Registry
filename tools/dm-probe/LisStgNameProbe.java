import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：从 <b>已入仓的 STG</b> 里查 LIS 各编码的真实项目名与行数。
 *
 * <p><b>比查源库快得多：</b>源 LIS 表 8,125 万行且没有名称索引，
 * 而 STG 只装了本次取数范围的 166 万行（A）/ 81 万行（B），
 * 且 {@code lis_item_name} 已随行搬运进来，一次聚合就能看清全貌。
 *
 * <p>要回答的问题：取数白名单里的三项编码（血小板 / 总胆红素 / 肌酐）
 * 是否真的对应这三个项目？若某一编码其实是别的项目，整片数据会以
 * 「非 lab 字典白名单」被过滤掉，而报表只显示「缺项多」。
 */
public class LisStgNameProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        run("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), "lis-verify-20261101%");
        run("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), "full-20261101%");
    }

    private static void run(String side, String url, String user, String pwd, String batchLike) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            System.out.println("  -- STG 里各 LIS 编码的实际名称与行数 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT lis_item_code, MAX(lis_item_name) AS nm, COUNT(*) AS n"
                            + " FROM " + DB + ".stg_patient_info_lis_item"
                            + " WHERE load_batch LIKE '" + batchLike + "'"
                            + " GROUP BY lis_item_code ORDER BY n DESC")) {
                while (rs.next()) {
                    System.out.printf("     %-12s %-30s %,10d 行%n",
                            rs.getString(1), rs.getString(2), rs.getLong(3));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + cut(e.getMessage()));
        }
    }

    private static String cut(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 140 ? m.substring(0, 140) : m;
    }
}
