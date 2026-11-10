import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 只读探针：多诊断「且」到底该编译成几个子查询。
 *
 * <p><b>为什么要动真库问这一句：</b>{@code CohortFilterSql.diagnosisStep} 在
 * ALL（且）模式下为每个诊断各生成一个独立 EXISTS。这条口径在单元测试里只能
 * 断言「SQL 文本里出现几次 fact_diagnosis」——而<b>文本对不代表语义对</b>，
 * 反过来「文本里只有一个 EXISTS」也不一定就查不出人（若两个病名有包含关系，
 * 一行就能同时命中两个 LIKE）。只有真跑一遍，才知道这两种写法在真实数据上
 * 差在哪里、差多少。
 *
 * <p><b>两种写法：</b>
 * <ol>
 *   <li><b>错的（合成一个 EXISTS）</b>：
 *       {@code EXISTS (… AND diag_name LIKE '%A%' AND diag_name LIKE '%B%')}
 *       一行诊断只有一个 {@code diag_name}，两个不同病名不可能同时出现在
 *       同一行 → 恒假。危险之处在于它<b>不报错</b>：页面显示「共 0 条」，
 *       研究者会理解成「我们院没有这种合并症的病人」。</li>
 *   <li><b>对的（N 个独立 EXISTS）</b>：每个病名各自命中一行，
 *       两行可以属于同一次住院 → 这才是「这次住院诊断过这两个病」。</li>
 * </ol>
 *
 * <p><b>判据：</b>若写法 1 在任何一对病名上都为 0、而写法 2 为正，
 * 则「必须生成 N 个子查询」这条设计被真实数据证实；若写法 1 出现非 0，
 * 说明该样本里两个病名存在包含关系（如「高血压」与「高血压病」），
 * 本探针会显式排除这种配对，避免得出「合成写法也行」的错误结论。
 *
 * <p>只发 SELECT。任何 DDL/DML 都不得出现在本文件里。
 */
public class DiagAndModeProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=120000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            c.setCatalog(DB);
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);

                List<String> names = topNames(st, 40);
                System.out.println("源侧前 " + names.size() + " 个高频诊断名：");
                for (String n : names) {
                    System.out.println("    " + n);
                }

                String[] pair = pickPair(names);
                if (pair == null) {
                    System.out.println("\n【无法取样】前 40 个高频诊断名里找不到两个互不包含的词，"
                            + "无法构造「一行不可能同时命中两个」的样本。");
                    return;
                }
                String a = pair[0];
                String b = pair[1];
                System.out.println("\n取样配对（互不为子串，故一行诊断不可能同时命中两个）：");
                System.out.println("    A = " + a);
                System.out.println("    B = " + b);

                long aloneA = count(st, sqlAlone(a));
                long aloneB = count(st, sqlAlone(b));
                long wrong = count(st, sqlWrong(a, b));
                long all = count(st, sqlAll(a, b));
                long any = count(st, sqlAny(a, b));

                System.out.println("\n停留在库总数（del_flag='0'）：" + count(st, "SELECT COUNT(*) FROM "
                        + DB + ".dim_stay s WHERE s.del_flag='0'"));
                System.out.println("只筛「" + a + "」：" + aloneA);
                System.out.println("只筛「" + b + "」：" + aloneB);
                System.out.println("且 —— 错的写法（一个 EXISTS 里两个 LIKE 相 AND）：" + wrong
                        + "   ← 若为 0，正是「恒假」的实证");
                System.out.println("且 —— 对的写法（两个独立 EXISTS）：" + all);
                System.out.println("或 —— 一个 EXISTS 里 OR：" + any);

                verdict(aloneA, aloneB, wrong, all, any);
            }
        }
    }

    private static void verdict(long aloneA, long aloneB, long wrong, long all, long any) {
        System.out.println("\n=== 判据 ===");
        boolean allNonZero = all > 0;
        boolean wrongZero = wrong == 0;
        boolean anyIsUnion = any >= Math.max(aloneA, aloneB);
        boolean allIsSubset = all <= Math.min(aloneA, aloneB);

        line(wrongZero, "合成写法实测为 0 —— 「一行诊断只有一个 diag_name」在真实数据上成立");
        line(allNonZero, "N 个独立 EXISTS 实测为正 —— 「且」真的查得到合并症病人，不是空实现");
        line(allIsSubset, "「且」人数不超过任一单项人数 —— 加条件只会更窄，符合研究人员预期");
        line(anyIsUnion, "「或」人数不少于任一单项人数 —— 加条件会变宽，这是「且」必须做默认值的理由");

        if (allNonZero && wrongZero) {
            System.out.println("\n结论：两种写法在真实数据上相差 " + all + " 例，"
                    + "而错的写法一句错都不会报。必须每个诊断一个独立 EXISTS。");
        } else if (!wrongZero) {
            System.out.println("\n【注意】合成写法在本样本上非 0（" + wrong + "），"
                    + "说明这对病名存在包含关系，本次不能用来证明「恒假」。需换一对再测。");
        }
    }

    private static void line(boolean ok, String text) {
        System.out.println((ok ? "  [成立] " : "  [不成立] ") + text);
    }

    /**
     * 取前 N 个高频诊断名。
     *
     * <p>按出现次数降序取，是为了让样本有意义：罕见病名凑出的交集可能本来就是 0，
     * 那样「两种写法都是 0」，整个对照失去分辨力。
     */
    private static List<String> topNames(Statement st, int limit) throws Exception {
        List<String> out = new ArrayList<>();
        String sql = "SELECT diag_name, COUNT(*) c FROM " + DB + ".fact_diagnosis"
                + " WHERE del_flag='0' AND diag_name IS NOT NULL AND diag_name <> ''"
                + " GROUP BY diag_name ORDER BY c DESC LIMIT " + limit;
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                String n = rs.getString(1);
                if (n != null && !n.trim().isEmpty()) {
                    out.add(n.trim());
                }
            }
        }
        return out;
    }

    /**
     * 挑一对「互不为子串」的病名。
     *
     * <p><b>为什么必须排除包含关系：</b>若 A 是 B 的子串（「高血压」⊂「高血压病」），
     * 那么一行 {@code diag_name = '高血压病'} 就能让两个 LIKE 同时为真，
     * 合成写法<b>会</b>查出人来。用它做样本会得出「合成写法没问题」的结论——
     * 而那只在那一个特例上成立。
     */
    private static String[] pickPair(List<String> names) {
        for (int i = 0; i < names.size(); i++) {
            for (int j = i + 1; j < names.size(); j++) {
                String a = names.get(i);
                String b = names.get(j);
                if (a.contains(b) || b.contains(a)) {
                    continue;
                }
                return new String[]{a, b};
            }
        }
        return null;
    }

    /** 前置条件：诊断是住院级概念，故一律按 encounter_id 关联 */
    private static String from() {
        return " FROM " + DB + ".dim_stay s WHERE s.del_flag='0' AND ";
    }

    private static String existsOne(String kw) {
        return "EXISTS (SELECT 1 FROM " + DB + ".fact_diagnosis dg"
                + "  WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'"
                + "    AND dg.diag_name LIKE '%" + kw + "%')";
    }

    private static String sqlAlone(String kw) {
        return "SELECT COUNT(*)" + from() + existsOne(kw);
    }

    /** 错的：一个 EXISTS 里两个 LIKE 相 AND —— 恒假 */
    private static String sqlWrong(String a, String b) {
        return "SELECT COUNT(*)" + from()
                + "EXISTS (SELECT 1 FROM " + DB + ".fact_diagnosis dg"
                + "  WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'"
                + "    AND dg.diag_name LIKE '%" + a + "%' AND dg.diag_name LIKE '%" + b + "%')";
    }

    /** 对的：每个病名一个独立 EXISTS */
    private static String sqlAll(String a, String b) {
        return "SELECT COUNT(*)" + from() + "(" + existsOne(a) + " AND " + existsOne(b) + ")";
    }

    /** 或：一个 EXISTS 里 OR */
    private static String sqlAny(String a, String b) {
        return "SELECT COUNT(*)" + from()
                + "EXISTS (SELECT 1 FROM " + DB + ".fact_diagnosis dg"
                + "  WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'"
                + "    AND (dg.diag_name LIKE '%" + a + "%' OR dg.diag_name LIKE '%" + b + "%'))";
    }

    private static long count(Statement st, String sql) throws Exception {
        try (PreparedStatement ps = st.getConnection().prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }
}
