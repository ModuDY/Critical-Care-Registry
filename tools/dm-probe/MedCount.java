import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code fact_medication} 与 STG 药品明细的行数对照。
 *
 * <p>装载跑起来后最想知道的是「有没有在进」——只看日志看不出，
 * 因为日志只在整批结束时打一行。这个探针给出现场行数，
 * 让「进程活着但一行没进」与「正在稳步进」可区分。
 *
 * <p>用法：{@code java MedCount <A|B>}
 */
public class MedCount {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=600000");

        try (Connection c = DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            System.out.println(side + " fact_medication 行数="
                    + one(st, "SELECT COUNT(*) FROM zing_ccr_db_prod.fact_medication"));
            System.out.println(side + " STG drug 行数="
                    + one(st, "SELECT COUNT(*) FROM zing_ccr_db_prod.stg_advice_execute_drug"));
            System.out.println(side + " 已入仓的 execute_time 范围="
                    + one(st, "SELECT CONCAT(MIN(execute_time), ' ~ ', MAX(execute_time))"
                    + " FROM zing_ccr_db_prod.fact_medication"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            m = m.replaceAll("\\s+", " ");
            return "ERR " + (m.length() > 80 ? m.substring(0, 80) : m);
        }
    }
}
