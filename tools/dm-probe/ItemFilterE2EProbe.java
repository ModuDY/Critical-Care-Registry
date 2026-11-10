import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.cohort.CohortFilterSql;

/**
 * 只读探针：把<b>真实的前端 filter_json</b> 喂给真实解析器与编译器，
 * 在真实库上数一遍，确认这套「观察项 / 检验」条件真的能筛出人。
 *
 * <p><b>为什么单元测试不够，必须再跑一遍这个：</b>单元测试断言的是
 * <b>SQL 文本长什么样</b>（例如「ALL 必须编出两个 EXISTS」「编码不得出现在
 * SQL 字面量里」）。文本对而结果错，仍然会发生——列名拼错、别名绑错、
 * 时间函数在 MySQL 上返回 NULL，这几种错法：语法错会被数据库拒绝；
 * 但「谓词恒假」不会报错，只返回 0 行。而 0 行正是本功能最可能的
 * 正常结果之一，于是「筛不出来」与「筛出来是 0」在页面上完全一样。
 * 只有拿真库数一遍，才能把两者分开。
 *
 * <p><b>项目编码不写死</b>：编码由字典现状决定（{@code oi_cvp} / {@code lab_creatinine}
 * 这类命名不能假设）。这里先按「有数据的停留数」挑出覆盖率最高的那一项，
 * 再用它构造条件——否则一个拼错的编码会返回 0，而 0 正好也是「合法结果」，
 * 探针自己就会把失败读成成功。
 *
 * <p>只发 SELECT。
 */
public class ItemFilterE2EProbe {

    private static final String DB = "zing_ccr_db_prod";

    /** 与 ResearchQueryService.cohort 同一套 from */
    private static final String FROM = " FROM " + DB + ".dim_stay s"
            + " LEFT JOIN " + DB + ".dim_patient p ON p.id = s.patient_id"
            + " WHERE s.del_flag = '0'";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=120000");

        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            System.out.println("== 基线 ==");
            long base = count(c, "SELECT COUNT(*)" + FROM, List.of());
            System.out.println("全部停留：" + base);

            String[] obs = bestItem(c, "observe");
            String[] lab = bestItem(c, "lab");
            System.out.println("\n== 选用的项目（按有数据的停留数取最高）==");
            System.out.println("observe: " + obs[0] + " / " + obs[1] + " / " + obs[2] + " 停留");
            System.out.println("lab    : " + lab[0] + " / " + lab[1] + " / " + lab[2] + " 停留");

            // 数值边界取该项目真实中位数，而不是我猜的 10 —— 猜的数若落在
            // 全部取值之外，结果必然 0，又把「谓词恒假」和「确实没人超过」混在一起
            double obsMid = median(c, "fact_observation", "stay_id", obs[0]);
            double labMid = median(c, "fact_lab", "encounter_id", lab[0]);
            System.out.println("中位数：observe=" + obsMid + "  lab=" + labMid);

            String[][] cases = {
                {"无任何条件", "{}"},
                {"做过该观察项", obs0(obs, null, null, null)},
                {"该观察项 >= 中位数", obs0(obs, String.valueOf(obsMid), null, null)},
                {"该观察项 >= 中位数 且入科 24h 内", obs0(obs, String.valueOf(obsMid), null, "24")},
                {"同项 >= 中位数 且 <=（中位数-1e9）→ 应为 0",
                    "{\"observations\":[{\"itemCode\":\"" + obs[0] + "\",\"min\":" + obsMid
                        + "},{\"itemCode\":\"" + obs[0] + "\",\"max\":" + (obsMid - 1e9)
                        + "}],\"observationMatch\":\"ALL\"}"},
                {"同上两条改成「或」→ 应等于单项", "{\"observations\":[{\"itemCode\":\""
                    + obs[0] + "\",\"min\":" + obsMid + "},{\"itemCode\":\"" + obs[0]
                    + "\",\"max\":" + (obsMid - 1e9) + "}],\"observationMatch\":\"ANY\"}"},
                {"做过该检验", "{\"labs\":[{\"itemCode\":\"" + lab[0] + "\"}]}"},
                {"该检验 >= 中位数", "{\"labs\":[{\"itemCode\":\"" + lab[0] + "\",\"min\":"
                    + labMid + "}]}"},
                {"该检验 >= 中位数 且入科 24h 内", "{\"labs\":[{\"itemCode\":\"" + lab[0]
                    + "\",\"min\":" + labMid + ",\"withinHours\":24}]}"},
                {"不存在的编码 → 应 0，且不得报错", "{\"labs\":[{\"itemCode\":\"__nope__\"}]}"},
                {"维度错（withinHours=0）→ 应报错", "{\"labs\":[{\"itemCode\":\"" + lab[0]
                    + "\",\"withinHours\":0}]}"},
                {"维度错（min>max）→ 应报错", "{\"labs\":[{\"itemCode\":\"" + lab[0]
                    + "\",\"min\":5,\"max\":1}]}"}
            };

            System.out.println("\n== 条件 → 命中停留数 ==");
            for (String[] cs : cases) {
                run(c, cs[0], cs[1]);
            }
        }
    }

    private static String obs0(String[] obs, String min, String max, String hours) {
        StringBuilder sb = new StringBuilder("{\"observations\":[{\"itemCode\":\"")
                .append(obs[0]).append('"').append(",\"itemName\":\"").append(obs[1]).append('"');
        if (min != null) sb.append(",\"min\":").append(min);
        if (max != null) sb.append(",\"max\":").append(max);
        if (hours != null) sb.append(",\"withinHours\":").append(hours);
        return sb.append("}]}").toString();
    }

    private static void run(Connection c, String label, String json) {
        CohortFilter f;
        List<CohortFilterSql.Condition> conds;
        try {
            f = CohortFilterParser.parse(json);
            conds = CohortFilterSql.compileSteps(f, DB, true, null);
        } catch (RuntimeException e) {
            System.out.println("[解析/编译拒绝] " + label + "\n      → " + e.getMessage());
            return;
        }
        List<String> frag = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (CohortFilterSql.Condition cond : conds) {
            frag.addAll(cond.fragments());
            params.addAll(cond.params());
        }
        String where = frag.isEmpty() ? "" : " AND (" + String.join(" AND ", frag) + ")";
        long n;
        try {
            n = count(c, "SELECT COUNT(*)" + FROM + where, params);
        } catch (Exception e) {
            System.out.println("[SQL 执行失败] " + label + "\n      → " + e.getMessage());
            return;
        }
        System.out.println(n + "\t" + label);
        System.out.println("      回显：" + f.describe());
        for (CohortFilterSql.Condition cond : conds) {
            System.out.println("      步：" + cond.label());
        }
    }

    /** 返回 {item_code, item_name, 覆盖停留数}，按覆盖降序取第一 */
    private static String[] bestItem(Connection c, String module) throws Exception {
        String fact = "lab".equals(module) ? "fact_lab" : "fact_observation";
        String key = "lab".equals(module) ? "encounter_id" : "stay_id";
        String sql = "SELECT di.item_code, di.item_name, COUNT(DISTINCT f." + key + ") AS n"
                + " FROM " + DB + ".dim_item di"
                + " JOIN " + DB + "." + fact + " f ON f.item_id = di.id AND f.del_flag = '0'"
                + " WHERE di.del_flag = '0' AND di.source_module = ?"
                + " GROUP BY di.item_code, di.item_name"
                + " ORDER BY n DESC, di.item_code ASC LIMIT 1";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, module);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("字典里没有任何有数据的 " + module + " 项目");
                }
                return new String[]{rs.getString(1), rs.getString(2), rs.getString(3)};
            }
        }
    }

    private static double median(Connection c, String fact, String key, String code)
            throws Exception {
        String base = " FROM " + DB + "." + fact + " f"
                + " JOIN " + DB + ".dim_item di ON di.id = f.item_id"
                + " WHERE di.item_code = ? AND f.del_flag = '0' AND f.item_value IS NOT NULL";
        // LIMIT 的偏移量必须先算成字面量：MySQL / MariaDB 都不接受
        // LIMIT 里带子查询（会报 1064），而这条探针只能走 LIMIT。
        long total;
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*)" + base)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                total = rs.next() ? rs.getLong(1) : 0L;
            }
        }
        if (total == 0) {
            return 0d;
        }
        long offset = total / 2;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT f.item_value" + base + " ORDER BY f.item_value LIMIT 1 OFFSET " + offset)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getDouble(1) : 0d;
            }
        }
    }

    private static long count(Connection c, String sql, List<Object> params) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        }
    }
}
