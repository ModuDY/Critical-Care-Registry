import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：为什么 B 院 100010（总胆红素）231,682 行 STG 全部被过滤，而
 * 同一批的 200050 / 100210 能入仓约 8%？
 *
 * <p><b>为什么必须对着「过滤原因」逐条数，而不是看总数：</b>
 * {@code FactLabMapper} 判过滤只有五条路径，每条都写了明确原因，
 * 但对账只汇总成「过滤 N 行」一个数字。一个编码全空而另两个正常，
 * 说明坏的是<b>这批行共有的某个属性</b>——按原因分组就能一眼看到是哪个。
 *
 * <p>本探针按「住院流水号是否为空」「流水号是否在 ICU 白名单」「check_time 是否为空」
 * 「结果值是否为空」四个维度，对三个编码分别统计，直接定位差异所在。
 */
public class LabFilterReasonProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "B";
        boolean mysql = "A".equals(side);
        String url = mysql ? DmEnv.myUrl() : DmEnv.dmUrl();
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        String[] codes = mysql
                ? new String[]{"502227", "502330", "502338"}
                : new String[]{"200050", "100010", "100210"};

        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.printf("  %-10s %10s %10s %10s %10s %10s%n",
                    "code", "总行数", "流水号空", "不在白名单", "时点空", "结果空");
            for (String code : codes) {
                String t = DB + ".stg_patient_info_lis_item";
                long total = scalar(st, "SELECT COUNT(*) FROM " + t
                        + " WHERE lis_item_code = '" + code + "'");
                long noSerial = scalar(st, "SELECT COUNT(*) FROM " + t
                        + " WHERE lis_item_code = '" + code + "'"
                        + " AND (in_hospital_serial_no IS NULL OR TRIM(in_hospital_serial_no) = '')");
                long notInWhite = scalar(st, "SELECT COUNT(*) FROM " + t + " s"
                        + " LEFT JOIN " + DB + ".dim_encounter e"
                        + " ON e.in_hospital_serial_no = TRIM(s.in_hospital_serial_no)"
                        + " WHERE s.lis_item_code = '" + code + "'"
                        + " AND TRIM(COALESCE(s.in_hospital_serial_no, '')) <> ''"
                        + " AND e.id IS NULL");
                long noTime = scalar(st, "SELECT COUNT(*) FROM " + t
                        + " WHERE lis_item_code = '" + code + "' AND check_time IS NULL");
                long noResult = scalar(st, "SELECT COUNT(*) FROM " + t
                        + " WHERE lis_item_code = '" + code + "'"
                        + " AND (lis_item_result IS NULL OR TRIM(lis_item_result) = '')");
                System.out.printf("  %-10s %,10d %,10d %,10d %,10d %,10d%n",
                        code, total, noSerial, notInWhite, noTime, noResult);
            }

            System.out.println("  -- dim_encounter 有多少条、字段名核对 --");
            System.out.printf("     dim_encounter = %,d%n",
                    scalar(st, "SELECT COUNT(*) FROM " + DB + ".dim_encounter"));
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }

    private static long scalar(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            System.out.println("     SQL 失败: " + e.getMessage());
            return -1;
        }
    }
}
