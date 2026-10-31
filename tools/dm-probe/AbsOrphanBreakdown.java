import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：把血气明细的 JOIN 损失拆成「可解释的几类」。
 *
 * <p><b>为什么必须拆：</b>{@code StgMappings.abs()} 用 INNER JOIN 关联上级
 * {@code patient_abs_record}，实测 1,536,256 条有效明细里只有 1,534,541 条能关联上，
 * 损失 1,715 行。如果把这 1,715 行笼统记成「隔离」，会掩盖至少两种完全不同的原因：
 *
 * <ul>
 *   <li><b>上级单根本不存在</b> —— 源数据缺陷（明细有、单子丢了），需信息科核查；</li>
 *   <li><b>上级单存在但 del_flag=1</b> —— 单子被作废，明细理应跟着不采；
 *       这是我们主动执行的过滤规则，不是数据缺陷。</li>
 * </ul>
 *
 * 两者混为一谈的后果：把「作废单」也列进待核查清单，人工核对一批本来就有答案的行；
 * 或者反过来把真孤儿当成正常过滤，从此没人去追那批丢掉的检验。
 *
 * <p>只发 SELECT。
 */
public class AbsOrphanBreakdown {

    private static final String SRC = "zing_icu_db_prod";

    /** 与 StgMappings.abs() 完全一致的过滤与 JOIN 条件 */
    private static final String DETAIL_FILTER = "s.del_flag = 0";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-orphan-breakdown.txt"), StandardCharsets.UTF_8)) {

            out.println("########## A 院 MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                probe(out, c);
            }
            out.println();
            out.println("########## B 院 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                probe(out, c);
            }
        }
        System.out.println("已写入 abs-orphan-breakdown.txt");
    }

    private static void probe(PrintWriter out, Connection c) {
        String detail = SRC + ".patient_abs_record_item s";
        // 子查询里要独立起别名，不能复用带别名的 parent 字符串——
        // 第一版写成 "patient_abs_record p p2"，两种方言都报语法错误
        String parentTable = SRC + ".patient_abs_record";
        String parent = parentTable + " p";

        out.println("--- 1. 各口径的行数 ---");
        count(out, c, "明细总行数",
                "SELECT COUNT(*) FROM " + detail);
        count(out, c, "明细 del_flag=0（源有效数，当前对账用的分子）",
                "SELECT COUNT(*) FROM " + detail + " WHERE " + DETAIL_FILTER);
        count(out, c, "明细 del_flag<>0",
                "SELECT COUNT(*) FROM " + detail + " WHERE s.del_flag <> 0");

        // 与 abs() 完全相同的 JOIN：上级表按 record_no 分组去重后 INNER JOIN
        String joined = "SELECT COUNT(*) FROM " + detail
                + " JOIN (SELECT record_no FROM " + parent
                + "        WHERE del_flag = 0 GROUP BY record_no) p"
                + "   ON p.record_no = s.record_id"
                + " WHERE " + DETAIL_FILTER;
        count(out, c, "INNER JOIN 后能入仓（= 实际插入数）", joined);

        out.println("--- 2. 把损失拆成原因（互斥，合计应等于差额）---");
        // A. 上级表里 del_flag=0 且存在该 record_no
        String hasActive = "SELECT COUNT(*) FROM " + detail
                + " WHERE " + DETAIL_FILTER
                + "   AND EXISTS (SELECT 1 FROM " + parentTable + " p2"
                + "               WHERE p2.record_no = s.record_id AND p2.del_flag = 0)";
        count(out, c, "A 上级单有效且存在（应入仓）", hasActive);

        // B. 上级表有该 record_no，但全部是 del_flag<>0（单子作废）
        String onlyDeleted = "SELECT COUNT(*) FROM " + detail
                + " WHERE " + DETAIL_FILTER
                + "   AND EXISTS (SELECT 1 FROM " + parentTable + " p2"
                + "               WHERE p2.record_no = s.record_id AND p2.del_flag <> 0)"
                + "   AND NOT EXISTS (SELECT 1 FROM " + parentTable + " p3"
                + "                   WHERE p3.record_no = s.record_id AND p3.del_flag = 0)";
        count(out, c, "B 上级单已作废（del_flag<>0）→ 明确的过滤", onlyDeleted);

        // C. 上级表完全没有该 record_no
        String noParent = "SELECT COUNT(*) FROM " + detail
                + " WHERE " + DETAIL_FILTER
                + "   AND NOT EXISTS (SELECT 1 FROM " + parentTable + " p2"
                + "                   WHERE p2.record_no = s.record_id)";
        count(out, c, "C 上级单根本不存在 → 真孤儿，需隔离核查", noParent);

        out.println("--- 3. 空值与形态检查（NULL 会让 EXISTS 静默漏掉）---");
        count(out, c, "明细 record_id 为 NULL",
                "SELECT COUNT(*) FROM " + detail + " WHERE s.record_id IS NULL");
        count(out, c, "明细 record_id 为空串",
                "SELECT COUNT(*) FROM " + detail + " WHERE s.record_id = ''");
        count(out, c, "上级 record_no 为 NULL",
                "SELECT COUNT(*) FROM " + parent + " WHERE record_no IS NULL");
        count(out, c, "上级 record_no 为空串",
                "SELECT COUNT(*) FROM " + parent + " WHERE record_no = ''");

        out.println("--- 4. 真孤儿样例（最多 8 条，看是不是整单丢失）---");
        String sample = "SELECT s.record_id, s.item_code, s.item_value, s.depart_code,"
                + " s.create_time, s.del_flag"
                + " FROM " + detail + " WHERE " + DETAIL_FILTER
                + "   AND NOT EXISTS (SELECT 1 FROM " + parentTable + " p2"
                + "                   WHERE p2.record_no = s.record_id)"
                + " ORDER BY s.record_id";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            st.setMaxRows(8);
            try (ResultSet rs = st.executeQuery(sample)) {
                boolean any = false;
                while (rs.next()) {
                    out.println("    record_id=" + rs.getString(1)
                            + " item=" + rs.getString(2)
                            + " value=" + rs.getString(3)
                            + " depart=" + rs.getString(4)
                            + " create=" + rs.getString(5));
                    any = true;
                }
                if (!any) {
                    out.println("    （无真孤儿）");
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }

        out.println("--- 5. 真孤儿是否整单丢失（按 record_id 计数 vs 明细行数）---");
        String perRecord = "SELECT COUNT(DISTINCT s.record_id) AS records_, COUNT(*) AS rows_"
                + " FROM " + detail + " WHERE " + DETAIL_FILTER
                + "   AND NOT EXISTS (SELECT 1 FROM " + parentTable + " p2"
                + "                   WHERE p2.record_no = s.record_id)";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(perRecord)) {
                if (rs.next()) {
                    out.println("    涉及不同 record_id = " + rs.getLong(1)
                            + "，明细行数 = " + rs.getLong(2)
                            + "（平均每单 " + (rs.getLong(1) == 0 ? 0
                            : rs.getLong(2) / rs.getLong(1)) + " 行）");
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }
    }

    private static void count(PrintWriter out, Connection c, String label, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            try (ResultSet rs = st.executeQuery(sql)) {
                out.println("  " + String.format("%-46s", label) + " = "
                        + (rs.next() ? rs.getLong(1) : -1));
            }
        } catch (Exception e) {
            out.println("  " + label + " -> 失败: " + one(e.getMessage()));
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
