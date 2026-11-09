import com.ccr.web.cohort.DerivedSnapshot;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 实证探针：出包口径从「跨批次取 MAX」改成「先钉批次」之后，A 院数字会怎么变。
 *
 * <p>它<b>直接调用生产类</b> {@link DerivedSnapshot}，不另写一份解析逻辑 ——
 * 否则验的是探针自己，不是要上线的那份代码。
 *
 * <p>只读：全部是 SELECT，不写任何表。
 */
public class BatchImpact {

    private static final String DB = "zing_ccr_db_prod";

    /** 四张派生表里真正被读取的列（与 MetricRegistry / Table1Service 一致） */
    private static final String[][] METRICS = {
            {"derived_sofa", "sofa_total"},
            {"derived_apache2", "total_score"},
            {"derived_kdigo", "stage"},
            {"derived_fluid", "net_72h_ml"},
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=180000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(180);

            System.out.println("=== 1. 各表批次（生产类 DerivedSnapshot 的取数口径）");
            for (String[] m : METRICS) {
                System.out.printf("  %-18s %s%n", m[0], batches(st, m[0]));
            }

            String batch = DerivedSnapshot.resolve(c, DB);
            System.out.println("\n=== 2. resolve() 结果 = " + batch
                    + "   （filter 片段：" + DerivedSnapshot.filter("d", batch) + "）");
            if (batch == null) {
                System.out.println("！！ 无公共批次：读取会退回跨批 MAX，出包侧会记 missing_evidence");
                return;
            }

            System.out.println("\n=== 3. 换口径后有多少停留的取值会变");
            System.out.printf("%-18s %-10s %-8s %-10s %-10s%n",
                    "表", "列", "会变例数", "旧均值", "新均值");
            for (String[] m : METRICS) {
                impact(st, m[0], m[1], batch);
            }

            System.out.println("\n=== 4. Table 1 分母（不受影响，仅确认）");
            one(st, "SELECT COUNT(*) FROM " + DB + ".dim_stay WHERE del_flag='0'", "队列停留数");
        }
    }

    private static String batches(Statement st, String table) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(
                "SELECT load_batch, COUNT(*), MIN(create_time) FROM " + DB + "." + table
                        + " WHERE del_flag='0' GROUP BY load_batch ORDER BY MIN(create_time)")) {
            while (rs.next()) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(rs.getString(1)).append(" n=").append(rs.getLong(2))
                        .append(" @").append(rs.getString(3));
            }
        }
        return sb.toString();
    }

    private static void impact(Statement st, String table, String col, String batch) throws Exception {
        String oldSub = "(SELECT MAX(d." + col + ") FROM " + DB + "." + table
                + " d WHERE d.stay_id = s.id AND d.del_flag = '0')";
        String newSub = "(SELECT MAX(d." + col + ") FROM " + DB + "." + table
                + " d WHERE d.stay_id = s.id AND d.del_flag = '0'"
                + DerivedSnapshot.filter("d", batch) + ")";
        String sql = "SELECT COUNT(*) AS n,"
                + " SUM(CASE WHEN (oldv IS NULL) <> (newv IS NULL) THEN 1"
                + "          WHEN oldv <> newv THEN 1 ELSE 0 END) AS changed,"
                + " AVG(oldv) AS oldAvg, AVG(newv) AS newAvg"
                + " FROM (SELECT s.id, " + oldSub + " AS oldv, " + newSub + " AS newv"
                + "       FROM " + DB + ".dim_stay s WHERE s.del_flag='0') t";
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            System.out.printf("%-18s %-10s %-8d %-10s %-10s%n", table, col,
                    rs.getLong("changed"),
                    String.format("%.3f", rs.getDouble("oldAvg")),
                    String.format("%.3f", rs.getDouble("newAvg")));
        }
    }

    private static void one(Statement st, String sql, String label) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            System.out.printf("  %-14s %s%n", label, rs.next() ? rs.getString(1) : "?");
        }
    }
}
