import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 stg_doc_record_score 的对账口径。
 *
 * <p><b>要回答的问题：</b>B 院真机曾报
 * {@code source=621379 loaded=621379 filtered=10754}，
 * 即「作废」的 10,754 行既被入仓、又被计入过滤。修法是把
 * {@code d.del_flag = 0} 写进 JOIN 条件。本探针按修后的口径逐项数一遍，
 * 确认 {@code 源总 = 可入仓 + 作废 + 孤儿} 能闭合——
 * 若不闭合，说明还有第三类去向没被声明。
 *
 * <p>只发 SELECT，不改任何数据。
 */
public class ScoreReconcileProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("score-reconcile.txt"), StandardCharsets.UTF_8)) {

            out.println("########## A 院 MariaDB ##########");
            run(out, DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
            out.println();
            out.println("########## B 院 达梦 ##########");
            run(out, DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
        }
        System.out.println("已写入 score-reconcile.txt");
    }

    private static void run(PrintWriter out, String url, String user, String pwd, boolean mysql) {
        try (Connection c = DriverManager.getConnection(url, user, pwd)) {
            String src = "zing_icu_db_prod";

            long total = one(c, "SELECT COUNT(*) FROM " + src + ".patient_doc_record_score");
            long notDeleted = one(c, "SELECT COUNT(*) FROM " + src
                    + ".patient_doc_record_score WHERE del_flag = 0");

            // 修后的口径：JOIN 带 d.del_flag = 0，作废明细进不了结果集
            long joinValid = one(c, "SELECT COUNT(*) FROM " + src + ".patient_doc_record_score s"
                    + " JOIN " + src + ".patient_doc_record d"
                    + "   ON d.id = s.doc_record_id AND d.del_flag = 0"
                    + " WHERE s.del_flag = 0");

            long cancelled = one(c, "SELECT COUNT(*) FROM " + src + ".patient_doc_record_score s"
                    + " WHERE s.del_flag = 0"
                    + "   AND EXISTS (SELECT 1 FROM " + src + ".patient_doc_record x"
                    + "                WHERE x.id = s.doc_record_id AND x.del_flag <> 0)"
                    + "   AND NOT EXISTS (SELECT 1 FROM " + src + ".patient_doc_record z"
                    + "                    WHERE z.id = s.doc_record_id AND z.del_flag = 0)");

            long orphan = one(c, "SELECT COUNT(*) FROM " + src + ".patient_doc_record_score s"
                    + " WHERE s.del_flag = 0"
                    + "   AND NOT EXISTS (SELECT 1 FROM " + src + ".patient_doc_record y"
                    + "                    WHERE y.id = s.doc_record_id)");

            long filterLoss = total - notDeleted;

            out.println("  源总行数            = " + total);
            out.println("  del_flag 过滤       = " + filterLoss);
            out.println("  上级有效可入仓      = " + joinValid);
            out.println("  上级已作废（过滤）  = " + cancelled);
            out.println("  上级不存在（隔离）  = " + orphan);
            out.println("  ---- 校验（左侧取源总行数）----");
            long sum = joinValid + cancelled + orphan + filterLoss;
            out.println("  " + total + " =? " + joinValid + " + " + cancelled
                    + " + " + orphan + " + " + filterLoss + " = " + sum
                    + "   " + (total == sum ? "✅ 闭合" : "❌ 差 " + (total - sum)));
            out.println();
        } catch (Exception e) {
            out.println("  【失败】" + e);
        }
    }

    private static long one(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }
}
