import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：把「按观察项筛人」「按检验项目/结果筛人」接进队列检索之前，
 * 先测清四件决定设计的事实。
 *
 * <p><b>为什么不能照抄诊断/用药的接法：</b>诊断与用药的事实表里存的是
 * <b>名称</b>（{@code diag_name} / {@code drug_name}），所以可以 LIKE 名称。
 * 而 {@code fact_observation} / {@code fact_lab} 只有 {@code item_id}
 * ——那是 {@code dim_item} 的自增代理键，名称与单位都在字典里。
 * 于是「项目怎么被选中」「名称怎么进 SQL」这两个问题必须重新回答。
 *
 * <p><b>本探针要回答的四件事：</b>
 * <ol>
 *   <li><b>行粒度</b>：两张表各有多少行、覆盖多少个实体。
 *       若 {@code fact_observation} 只是 1,800 万行计划里的一小部分，
 *       那么「按观察项筛出一批人」这件事今天能不能用，得如实说。</li>
 *   <li><b>时间窗归属</b>：{@code fact_observation} 有 {@code stay_id}，
 *       {@code fact_lab} <b>没有</b>（只有 {@code encounter_id}）。
 *       若观察项大多落在 ICU 停留窗内，用 {@code stay_id} 关联就是对的；
 *       若大多在窗外，用 {@code stay_id} 会像诊断那样丢掉大半数据。</li>
 *   <li><b>字典规模</b>：{@code dim_item} 里 observe / lab 各有多少项、
 *       单位是否固定、有没有参考区间。这决定前端该做选择器还是输入框。</li>
 *   <li><b>结果形态</b>：{@code fact_lab.parse_status} 的分布。
 *       「检验结果是什么」若只能做数值区间，那阳性/阴性这类文本结果
 *       就查不了——而「血培养阳性」恰恰是临床上最常问的一类。</li>
 * </ol>
 *
 * <p>只发 SELECT。任何 DDL/DML 都不得出现在本文件里。
 */
public class ItemFilterFeasibilityProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=120000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            c.setCatalog(DB);
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(180);

                section("① fact_observation 规模与粒度");
                one(st, "总行数", "SELECT COUNT(*) FROM " + DB + ".fact_observation"
                        + " WHERE del_flag='0'");
                one(st, "distinct stay_id", "SELECT COUNT(DISTINCT stay_id) FROM "
                        + DB + ".fact_observation WHERE del_flag='0'");
                one(st, "distinct encounter_id", "SELECT COUNT(DISTINCT encounter_id) FROM "
                        + DB + ".fact_observation WHERE del_flag='0'");
                one(st, "distinct item_id", "SELECT COUNT(DISTINCT item_id) FROM "
                        + DB + ".fact_observation WHERE del_flag='0'");
                one(st, "item_value 为 NULL 的行", "SELECT COUNT(*) FROM " + DB
                        + ".fact_observation WHERE del_flag='0' AND item_value IS NULL");
                one(st, "在库停留总数（分母）", "SELECT COUNT(*) FROM " + DB
                        + ".dim_stay WHERE del_flag='0'");
                one(st, "有任意观察项的停留数", "SELECT COUNT(*) FROM " + DB
                        + ".dim_stay s WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM " + DB
                        + ".fact_observation o WHERE o.stay_id = s.id AND o.del_flag='0')");

                section("② 观察项的时间窗：落在 ICU 停留窗内的比例");
                // 设计要点：stay_id 关联 = 「ICU 期间」；encounter_id 关联 = 「该次住院期间」。
                // 若窗内比例高，stay_id 是对的；若低，就是第二个诊断式的错误。
                one(st, "item_time 落在 [in_depart, out_depart] 内的行", "SELECT COUNT(*) FROM "
                        + DB + ".fact_observation o JOIN " + DB + ".dim_stay s ON s.id = o.stay_id"
                        + " WHERE o.del_flag='0' AND s.del_flag='0'"
                        + "   AND o.item_time >= s.in_depart_time"
                        + "   AND (s.out_depart_time IS NULL OR o.item_time <= s.out_depart_time)");
                one(st, "按 stay_id 关联能取到的行（对照）", "SELECT COUNT(*) FROM " + DB
                        + ".fact_observation o JOIN " + DB + ".dim_stay s ON s.id = o.stay_id"
                        + " WHERE o.del_flag='0' AND s.del_flag='0'");
                one(st, "out_depart_time 为空的停留（未结算，窗无右界）", "SELECT COUNT(*) FROM "
                        + DB + ".dim_stay WHERE del_flag='0' AND out_depart_time IS NULL");

                section("③ fact_lab 规模与粒度");
                one(st, "总行数", "SELECT COUNT(*) FROM " + DB + ".fact_lab WHERE del_flag='0'");
                one(st, "distinct encounter_id", "SELECT COUNT(DISTINCT encounter_id) FROM "
                        + DB + ".fact_lab WHERE del_flag='0'");
                one(st, "distinct item_id", "SELECT COUNT(DISTINCT item_id) FROM "
                        + DB + ".fact_lab WHERE del_flag='0'");
                one(st, "有任意检验的住院数", "SELECT COUNT(*) FROM " + DB
                        + ".dim_encounter e WHERE e.del_flag='0' AND EXISTS (SELECT 1 FROM " + DB
                        + ".fact_lab l WHERE l.encounter_id = e.id AND l.del_flag='0')");
                one(st, "住院总数（分母）", "SELECT COUNT(*) FROM " + DB
                        + ".dim_encounter WHERE del_flag='0'");

                section("④ 「检验结果是什么」能不能支持文本结果");
                rows(st, "parse_status 分布",
                        "SELECT parse_status, COUNT(*) c FROM " + DB + ".fact_lab"
                                + " WHERE del_flag='0' GROUP BY parse_status ORDER BY c DESC");
                one(st, "item_json_value 非空的行（文本结果）", "SELECT COUNT(*) FROM " + DB
                        + ".fact_lab WHERE del_flag='0' AND item_json_value IS NOT NULL"
                        + " AND item_json_value <> ''");
                one(st, "comparator 非空的行（<0.01 这类边界值）", "SELECT COUNT(*) FROM " + DB
                        + ".fact_lab WHERE del_flag='0' AND comparator IS NOT NULL");
                rows(st, "文本结果样本（最多 8 条）",
                        "SELECT l.item_json_value, d.item_name, l.raw_value FROM " + DB
                                + ".fact_lab l JOIN " + DB + ".dim_item d ON d.id = l.item_id"
                                + " WHERE l.del_flag='0' AND l.item_json_value IS NOT NULL"
                                + "   AND l.item_json_value <> '' LIMIT 8");

                section("⑤ 字典：前端该做选择器还是输入框");
                rows(st, "dim_item 各模块条目数",
                        "SELECT source_module, COUNT(*) c FROM " + DB + ".dim_item"
                                + " WHERE del_flag='0' GROUP BY source_module ORDER BY c DESC");
                rows(st, "observe 模块全部项目（含单位与参考区间）",
                        "SELECT item_code, item_name, item_unit, is_number, val_min, val_max"
                                + " FROM " + DB + ".dim_item"
                                + " WHERE del_flag='0' AND source_module='observe'"
                                + " ORDER BY item_code");
                rows(st, "lab 模块全部项目（含单位与参考区间）",
                        "SELECT item_code, item_name, item_unit, is_number, val_min, val_max"
                                + " FROM " + DB + ".dim_item"
                                + " WHERE del_flag='0' AND source_module='lab'"
                                + " ORDER BY item_code");

                section("⑥ 真正能筛人的项目：observe 项目按停留数排序");
                // 只有「有多少个停留有这个项目」才知道哪些项目能筛出人群。
                // 行数多不等于覆盖广：一个项目可能只在少数病人身上反复测。
                rows(st, "observe 前 20 项（按覆盖停留数）",
                        "SELECT d.item_code, d.item_name, d.item_unit,"
                                + " COUNT(DISTINCT o.stay_id) stays, COUNT(*) rows_"
                                + " FROM " + DB + ".fact_observation o"
                                + " JOIN " + DB + ".dim_item d ON d.id = o.item_id"
                                + " WHERE o.del_flag='0' AND d.source_module='observe'"
                                + " GROUP BY d.item_code, d.item_name, d.item_unit"
                                + " ORDER BY stays DESC LIMIT 20");
                rows(st, "lab 前 20 项（按覆盖住院数）",
                        "SELECT d.item_code, d.item_name, d.item_unit,"
                                + " COUNT(DISTINCT l.encounter_id) encs, COUNT(*) rows_"
                                + " FROM " + DB + ".fact_lab l"
                                + " JOIN " + DB + ".dim_item d ON d.id = l.item_id"
                                + " WHERE l.del_flag='0' AND d.source_module='lab'"
                                + " GROUP BY d.item_code, d.item_name, d.item_unit"
                                + " ORDER BY encs DESC LIMIT 20");

                section("⑦ item_id 稳定性：字典重装会不会换号");
                // 若字典是 DELETE+INSERT 重装，item_id 会变。筛选条件里存 item_id
                // 就会在字典重建后静默指向另一个项目——存 item_code 才安全。
                one(st, "dim_item 最大 id 与行数之差（判断自增是否被大量消耗）",
                        "SELECT (MAX(id) - COUNT(*)) FROM " + DB + ".dim_item"
                                + " WHERE del_flag='0'");
            }
        }
    }

    private static void section(String title) {
        System.out.println("\n========== " + title + " ==========");
    }

    private static void one(Statement st, String label, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            System.out.println("  " + label + "： " + (rs.next() ? rs.getObject(1) : "—"));
        } catch (Exception e) {
            System.out.println("  " + label + "： [失败] " + e.getMessage());
        }
    }

    private static void rows(Statement st, String title, String sql) {
        System.out.println("  -- " + title);
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("     ");
                for (int i = 1; i <= n; i++) {
                    sb.append(rs.getObject(i)).append(i < n ? " | " : "");
                }
                System.out.println(sb);
            }
        } catch (Exception e) {
            System.out.println("     [失败] " + e.getMessage());
        }
    }
}
