import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 B 院 advice_execute 的 2,511 行未归因缺口。
 *
 * <p><b>现象：</b>B 院 {@code source=637,048 loaded=473,482 filtered=161,055}，
 * 差额 2,511 既没入仓也没被归因。
 *
 * <p><b>已排除的：</b>{@code sourceFilter} 是 {@code del_flag = 0}，
 * 隔离规则是时间越界（{@code > 2038-01-19}）。若这 2,511 行两个条件都不满足，
 * 那它们应该被 INSERT 带上——没带上说明 INSERT 本身丢了行。
 *
 * <p><b>最可能的原因：主键冲突。</b>STG 的 {@code uq_stg_advice_src} 是
 * {@code (src_record_id, load_batch)}。若源表 {@code id} 有重复，
 * 同批次内后插入的那行会撞唯一键——而 MariaDB 在 {@code INSERT ... SELECT}
 * 中遇到重复键是<b>静默跳过该行</b>（不像单行 INSERT 会报错），
 * 于是行数少了但没有任何异常。
 *
 * <p>只发 SELECT。
 */
public class AdviceGapProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String T = "patient_advice_execute";
    private static final String MAX_TS = "'2038-01-19 03:14:07'";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("advice-gap.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("--- 1. 各口径行数（与 E2E 中的数字对齐）---");
            long total = count(c, "SELECT COUNT(*) FROM " + SRC + "." + T);
            long dl0 = count(c, "SELECT COUNT(*) FROM " + SRC + "." + T + " WHERE del_flag = 0");
            long dlOther = total - dl0;
            long overTs = count(c, "SELECT COUNT(*) FROM " + SRC + "." + T
                    + " WHERE del_flag = 0 AND (start_time > " + MAX_TS
                    + " OR end_time > " + MAX_TS + ")");
            long insertable = count(c, "SELECT COUNT(*) FROM " + SRC + "." + T
                    + " WHERE del_flag = 0 AND NOT (start_time > " + MAX_TS
                    + " OR end_time > " + MAX_TS + ")");

            out.println("  源总行数            = " + total);
            out.println("  del_flag=0          = " + dl0);
            out.println("  del_flag<>0         = " + dlOther + "（应为 filtered）");
            out.println("  时间越界（隔离）    = " + overTs);
            out.println("  应入仓（del0 且不越界）= " + insertable);
            out.println("  校验：" + dl0 + " - " + overTs + " = " + (dl0 - overTs)
                    + " ?= " + insertable);

            out.println("--- 2. 源 id 是否唯一（重复会让 INSERT 撞唯一键）---");
            long cntAll = count(c, "SELECT COUNT(*) FROM " + SRC + "." + T);
            long cntDistinct = count(c, "SELECT COUNT(DISTINCT id) FROM " + SRC + "." + T);
            out.println("  COUNT(*)           = " + cntAll);
            out.println("  COUNT(DISTINCT id) = " + cntDistinct);
            out.println("  差（重复行数）     = " + (cntAll - cntDistinct));

            out.println("--- 3. 重复 id 的组数与涉及行数 ---");
            long dupGroups = count(c, "SELECT COUNT(*) FROM (SELECT id FROM " + SRC + "." + T
                    + " GROUP BY id HAVING COUNT(*) > 1) t");
            long dupRows = count(c, "SELECT SUM(n) FROM (SELECT COUNT(*) AS n FROM " + SRC + "."
                    + T + " GROUP BY id HAVING COUNT(*) > 1) t");
            out.println("  重复组数 = " + dupGroups);
            out.println("  涉及行数 = " + dupRows);
            out.println("  多出来的行（会被唯一键吃掉）= " + (dupRows - dupGroups));

            out.println("--- 4. 重复样例（最多 6 组）---");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);
                st.setMaxRows(12);
                try (ResultSet rs = st.executeQuery("SELECT id, patient_id, name,"
                        + " start_time, del_flag FROM " + SRC + "." + T
                        + " WHERE id IN (SELECT z.id FROM (SELECT id FROM " + SRC + "." + T
                        + " GROUP BY id HAVING COUNT(*) > 1 LIMIT 6) z) ORDER BY id")) {
                    while (rs.next()) {
                        out.println("    id=" + rs.getString(1)
                                + " patient=" + rs.getString(2)
                                + " del=" + rs.getString(5)
                                + " start=" + rs.getString(4)
                                + " name=" + trunc(rs.getString(3), 30));
                    }
                }
            }

            out.println("--- 5. 重复是否只在 del_flag=0 内（决定能否靠过滤解决）---");
            long dupInDl0 = count(c, "SELECT SUM(n) - COUNT(*) FROM (SELECT COUNT(*) AS n"
                    + " FROM " + SRC + "." + T + " WHERE del_flag = 0 GROUP BY id HAVING COUNT(*) > 1) t");
            out.println("  del_flag=0 内的多余行数 = " + dupInDl0);
        }
        System.out.println("已写入 advice-gap.txt");
    }

    private static String trunc(String s, int n) {
        if (s == null) {
            return "null";
        }
        return s.length() <= n ? s : s.substring(0, n) + "...";
    }

    private static long count(Connection c, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(900);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (Exception e) {
            System.out.println("  [SQL 失败] " + one(e.getMessage()));
            return -1;
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
