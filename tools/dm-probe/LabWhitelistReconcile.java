import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 {@code fact_lab} 的「入仓占比低」是否由白名单过滤造成。
 *
 * <p><b>为什么必须核对而不是接受：</b>A 院 STG 有 2,064,240 行，事实层只有 60,508 行
 * （2.9%）。这个比例低到值得怀疑。两种可能：
 * <ol>
 *   <li><b>白名单只收三项</b>（血小板 / 总胆红素 / 肌酐）——那么过滤掉 97% 是设计如此，
 *       对账会显示「过滤 1,605,686」；</li>
 *   <li><b>取数缺陷</b>——比如批号匹配不到，导致明明在白名单里的项目也被丢掉。</li>
 * </ol>
 * 本探针在 STG 侧按 {@code lis_item_code} 统计各编码行数，
 * 并与事实层实际入仓数逐项对照。若白名单三项的 STG 行数与事实层接近，
 * 就是白名单过滤；若差很多，就是取数缺陷。
 */
public class LabWhitelistReconcile {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(),
                new String[]{"502227", "502330", "502338"});
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(),
                new String[]{"200050", "100010", "100210"});
    }

    private static void show(String side, String url, String user, String pwd, String[] codes) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            long stgAll = scalar(st, "SELECT COUNT(*) FROM " + DB + ".stg_patient_info_lis_item");
            long factAll = scalar(st, "SELECT COUNT(*) FROM " + DB + ".fact_lab");
            System.out.printf("  STG 全量 %,d   fact_lab %,d  （%.1f%%）%n",
                    stgAll, factAll, stgAll == 0 ? 0 : factAll * 100.0 / stgAll);

            System.out.println("  -- 白名单编码：STG 行数 vs fact_lab 行数 --");
            long stgWhite = 0;
            long factWhite = 0;
            for (String code : codes) {
                long s = scalar(st, "SELECT COUNT(*) FROM " + DB
                        + ".stg_patient_info_lis_item WHERE lis_item_code = '" + code + "'");
                long f = scalar(st, "SELECT COUNT(*) FROM " + DB
                        + ".fact_lab WHERE lis_item_code = '" + code + "'");
                System.out.printf("     %-8s STG %,10d   FACT %,10d   %s%n",
                        code, s, f, s == f ? "一致" : String.format("差 %,d", s - f));
                stgWhite += s;
                factWhite += f;
            }
            System.out.printf("     合计     STG %,10d   FACT %,10d%n", stgWhite, factWhite);
            System.out.printf("  非白名单 STG 行数 = %,d（这部分按设计被过滤）%n",
                    stgAll - stgWhite);

            System.out.println("  -- STG 里各编码 TOP10（确认白名单是否漏项）--");
            try (ResultSet rs = st.executeQuery("SELECT lis_item_code, lis_item_name,"
                    + " COUNT(*) AS n FROM " + DB + ".stg_patient_info_lis_item"
                    + " GROUP BY lis_item_code, lis_item_name ORDER BY COUNT(*) DESC LIMIT 10")) {
                while (rs.next()) {
                    System.out.printf("     %-12s %-22s %,10d%n", rs.getString(1),
                            rs.getString(2), rs.getLong(3));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }

    private static long scalar(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            return 0;
        }
    }
}
