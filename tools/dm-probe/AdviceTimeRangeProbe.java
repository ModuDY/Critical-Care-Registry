import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 patient_advice_execute 各时间列的取值范围。
 *
 * <p><b>为什么查：</b>真机抽取报
 * {@code Incorrect datetime value: '3025-11-16 12:35:00' for column start_time}。
 * MySQL/MariaDB 的 {@code TIMESTAMP} 上界是 2038-01-19，3025 年超出。
 * 一个 3025 年的日期显然是录入错误（把 2025 打成 3025），
 * 但它会让<b>整批</b>插入失败——不是丢一行，是这张表一条都进不去。
 *
 * <p>需要看清：是个别脏值，还是某个时间段系统性偏移。
 * 这决定了处理方式是「夹取到合法区间」还是「隔离这些行」。
 *
 * <p>列类型也一并核：若源列本身就是 varchar（非日期类型），
 * 那么非法值更可能是任意字符串，无法靠类型约束兜底。
 */
public class AdviceTimeRangeProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String T = "patient_advice_execute";

    /** 与 StgMappings.advice() 映射到时间列的那些源列 */
    private static final String[] TIME_COLS = {
            "open_time", "stop_advice_time", "check_time",
            "plan_start_time", "plan_end_time", "start_time", "end_time"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("advice-time-range.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("--- 1. 各时间列的源类型 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
                                 + " WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='" + T + "'"
                                 + "   AND COLUMN_NAME IN ('open_time','stop_advice_time',"
                                 + " 'check_time','plan_start_time','plan_end_time',"
                                 + " 'start_time','end_time')")) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1) + " : " + rs.getString(2));
                }
            }

            out.println("--- 2. 各时间列的 MIN / MAX 与越界计数 ---");
            for (String col : TIME_COLS) {
                // over / under 是 MySQL 保留字，做别名会报 1064。改用 ov_cnt / un_cnt。
                String sql = "SELECT MIN(" + col + "), MAX(" + col + "),"
                        + " SUM(CASE WHEN " + col + " > '2038-01-19 03:14:07' THEN 1 ELSE 0 END) AS ov_cnt,"
                        + " SUM(CASE WHEN " + col + " < '1970-01-01 00:00:01' THEN 1 ELSE 0 END) AS un_cnt,"
                        + " COUNT(" + col + ") AS nonnull"
                        + " FROM " + SRC + "." + T;
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(600);
                    try (ResultSet rs = st.executeQuery(sql)) {
                        if (rs.next()) {
                            out.println("  " + String.format("%-18s", col)
                                    + " min=" + rs.getString(1)
                                    + " max=" + rs.getString(2)
                                    + " 超上界=" + rs.getLong(3)
                                    + " 低上界=" + rs.getLong(4)
                                    + " 非空=" + rs.getLong(5));
                        }
                    }
                } catch (Exception e) {
                    out.println("  " + col + " -> 失败: " + one(e.getMessage()));
                }
            }

            out.println("--- 3. 越界值样例（start_time 超 2038 的前 10 行）---");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);
                st.setMaxRows(10);
                try (ResultSet rs = st.executeQuery("SELECT id, start_time, end_time,"
                        + " create_time, name FROM " + SRC + "." + T
                        + " WHERE start_time > '2038-01-19 03:14:07' ORDER BY start_time")) {
                    boolean any = false;
                    while (rs.next()) {
                        out.println("    id=" + rs.getString(1)
                                + " start=" + rs.getString(2)
                                + " end=" + rs.getString(3)
                                + " create=" + rs.getString(4)
                                + " name=" + trunc(rs.getString(5), 40));
                        any = true;
                    }
                    if (!any) {
                        out.println("    （无越界值）");
                    }
                }
            }

            out.println("--- 4. 越界行是否集中在某段时间（按年）---");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);
                try (ResultSet rs = st.executeQuery("SELECT YEAR(create_time) AS y, COUNT(*) AS n"
                        + " FROM " + SRC + "." + T
                        + " WHERE start_time > '2038-01-19 03:14:07'"
                        + " GROUP BY YEAR(create_time) ORDER BY y")) {
                    while (rs.next()) {
                        out.println("    录入年 " + rs.getString(1) + " -> " + rs.getLong(2) + " 行");
                    }
                }
            } catch (Exception e) {
                out.println("    失败: " + one(e.getMessage()));
            }
        }
        System.out.println("已写入 advice-time-range.txt");
    }

    private static String trunc(String s, int n) {
        if (s == null) {
            return "null";
        }
        return s.length() <= n ? s : s.substring(0, n) + "...";
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}
