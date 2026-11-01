import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读+写临时批：逐步计时 A 院两张 JOIN 大表的每个环节，定位超时点。
 *
 * <p><b>为什么必须逐步计时：</b>真机只报 {@code Socket timeout}，堆栈是
 * {@code readPacket}——看不出卡在「源总数」还是「某条归因规则」还是「JOIN 本身」。
 * 上一轮就是没定位准，只能把每批降到 5 万、把连接换成每批新建，
 * 结果 crrt 80 万过了、abs 153 万还是过不去。差别在于 abs 带 JOIN，
 * 而 JOIN 表的抽取里多了三段重活：countWithFilter、tallyUnmatched（相关子查询）、
 * 以及 JOIN 本身。必须分开量。
 *
 * <p>每条 SQL 都设 20 秒上限，超时就记「超时」并继续下一条——
 * 目的就是看哪一条过不去，而不是让整个探针死掉。
 */
public class JoinStepTimingProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final int LIMIT_SEC = 20;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("join-step-timing.txt"), StandardCharsets.UTF_8)) {

            out.println("########## A 院 MariaDB：abs（1,536,286 行，JOIN record_no 无索引）##########");
            absSteps(out);

            out.println();
            out.println("########## A 院 MariaDB：doc_score（1,040,251 行，JOIN 主键）##########");
            scoreSteps(out);
        }
        System.out.println("已写入 join-step-timing.txt");
    }

    // ---------- 血气 ----------

    private static void absSteps(PrintWriter out) {
        String item = SRC + ".patient_abs_record_item";
        String parent = SRC + ".patient_abs_record";

        step(out, "1 源总数", "SELECT COUNT(*) FROM " + item);

        step(out, "2 过滤后（del_flag=0）",
                "SELECT COUNT(*) FROM " + item + " s WHERE s.del_flag = 0");

        // 这是真正被 INSERT 用的 JOIN：子查询先按 record_no 聚合
        String join = "SELECT COUNT(*) FROM " + item + " s"
                + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                + "              MAX(patient_id) AS patient_id,"
                + "              COUNT(DISTINCT patient_id) AS patient_count"
                + "       FROM " + parent + " WHERE del_flag = 0 GROUP BY record_no) p"
                + "   ON p.record_no = s.record_id"
                + " WHERE s.del_flag = 0";
        step(out, "3 JOIN 计数（等于 INSERT 的行数）", join);

        step(out, "4 规则A 上级已作废（两个相关 EXISTS）",
                "SELECT COUNT(*) FROM " + item + " s WHERE s.del_flag = 0"
                        + " AND EXISTS (SELECT 1 FROM " + parent + " d"
                        + "              WHERE d.record_no = s.record_id AND d.del_flag <> 0)"
                        + " AND NOT EXISTS (SELECT 1 FROM " + parent + " a"
                        + "              WHERE a.record_no = s.record_id AND a.del_flag = 0)");

        step(out, "5 规则B 上级不存在（NOT EXISTS）",
                "SELECT COUNT(*) FROM " + item + " s WHERE s.del_flag = 0"
                        + " AND NOT EXISTS (SELECT 1 FROM " + parent + " x"
                        + "              WHERE x.record_no = s.record_id)");

        // 一次性聚合：把所有规则压进一条 SQL，只扫一次源表。
        // 子查询先去重再 LEFT JOIN，避免 153 万次相关子查询。
        String onePass = "SELECT"
                + " SUM(CASE WHEN pa.record_no IS NOT NULL AND pv.record_no IS NULL"
                + "          THEN 1 ELSE 0 END) AS cancelled,"
                + " SUM(CASE WHEN pa.record_no IS NULL THEN 1 ELSE 0 END) AS orphan,"
                + " COUNT(*) AS total"
                + " FROM " + item + " s"
                + " LEFT JOIN (SELECT DISTINCT record_no FROM " + parent
                + "            WHERE del_flag <> 0) pa ON pa.record_no = s.record_id"
                + " LEFT JOIN (SELECT DISTINCT record_no FROM " + parent
                + "            WHERE del_flag = 0) pv ON pv.record_no = s.record_id"
                + " WHERE s.del_flag = 0";
        stepAgg(out, "6 一次性聚合（LEFT JOIN 去重子查询，只扫一次源表）", onePass);
    }

    // ---------- 文书评分 ----------

    private static void scoreSteps(PrintWriter out) {
        String item = SRC + ".patient_doc_record_score";
        String parent = SRC + ".patient_doc_record";

        step(out, "1 源总数", "SELECT COUNT(*) FROM " + item);

        step(out, "2 过滤后（del_flag=0）",
                "SELECT COUNT(*) FROM " + item + " s WHERE s.del_flag = 0");

        step(out, "3 JOIN 计数（等于 INSERT 的行数）",
                "SELECT COUNT(*) FROM " + item + " s"
                        + " JOIN " + parent + " d"
                        + "   ON d.id = s.doc_record_id AND d.del_flag = 0"
                        + " WHERE s.del_flag = 0");

        step(out, "4 规则A 上级已作废（两个相关 EXISTS）",
                "SELECT COUNT(*) FROM " + item + " s WHERE s.del_flag = 0"
                        + " AND EXISTS (SELECT 1 FROM " + parent + " x"
                        + "              WHERE x.id = s.doc_record_id AND x.del_flag <> 0)"
                        + " AND NOT EXISTS (SELECT 1 FROM " + parent + " z"
                        + "              WHERE z.id = s.doc_record_id AND z.del_flag = 0)");

        step(out, "5 规则B 上级不存在（NOT EXISTS）",
                "SELECT COUNT(*) FROM " + item + " s WHERE s.del_flag = 0"
                        + " AND NOT EXISTS (SELECT 1 FROM " + parent + " y"
                        + "              WHERE y.id = s.doc_record_id)");

        String onePass = "SELECT"
                + " SUM(CASE WHEN pa.id IS NOT NULL AND pv.id IS NULL"
                + "          THEN 1 ELSE 0 END) AS cancelled,"
                + " SUM(CASE WHEN pa.id IS NULL THEN 1 ELSE 0 END) AS orphan,"
                + " COUNT(*) AS total"
                + " FROM " + item + " s"
                + " LEFT JOIN (SELECT DISTINCT id FROM " + parent
                + "            WHERE del_flag <> 0) pa ON pa.id = s.doc_record_id"
                + " LEFT JOIN (SELECT DISTINCT id FROM " + parent
                + "            WHERE del_flag = 0) pv ON pv.id = s.doc_record_id"
                + " WHERE s.del_flag = 0";
        stepAgg(out, "6 一次性聚合（LEFT JOIN 去重子查询，只扫一次源表）", onePass);
    }

    // ---------- 执行 ----------

    private static void step(PrintWriter out, String name, String sql) {
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl() + "&socketTimeout=30000", DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(LIMIT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                long n = rs.next() ? rs.getLong(1) : -1;
                out.println("  " + pad(name) + " " + n + " 行，"
                        + (System.currentTimeMillis() - t0) + " ms");
            }
        } catch (Exception e) {
            out.println("  " + pad(name) + "【失败】"
                    + (System.currentTimeMillis() - t0) + " ms  " + one(e));
        }
    }

    private static void stepAgg(PrintWriter out, String name, String sql) {
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl() + "&socketTimeout=30000", DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(LIMIT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("  " + pad(name) + " 作废=" + rs.getLong("cancelled")
                            + " 孤儿=" + rs.getLong("orphan")
                            + " 合计=" + rs.getLong("total")
                            + "，" + (System.currentTimeMillis() - t0) + " ms");
                }
            }
        } catch (Exception e) {
            out.println("  " + pad(name) + "【失败】"
                    + (System.currentTimeMillis() - t0) + " ms  " + one(e));
        }
    }

    private static String pad(String s) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < 46) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 80 ? s.substring(0, 80) : s;
    }
}
