package com.ccr.web.cohort;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link CohortFilter} → 参数化 SQL 片段（T5.2）。
 *
 * <p><b>只拼列名与占位符，绝不拼值。</b>
 * 这是本类唯一的安全边界，也是最容易被「顺手优化」破坏的地方：
 * 一旦某处写成 {@code "age >= " + filter.ageMin()}，注入面就出现了。
 * 列名之所以能拼，是因为它们全部来自代码内的常量；
 * 凡是来自 {@code filter} 的值，一律进 {@code params}。
 *
 * <p><b>为什么每个条件都写成固定表达式，而不是按字段动态生成：</b>
 * 动态列名最容易在重构时被改成「从参数取列名」。这里 {@code filter}
 * 只决定「要不要这个条件」「绑什么值」。想加一个可筛字段，
 * 就必须在本类里显式写一条新表达式——那正是希望的门槛。
 *
 * <p><b>评分的取值口径：</b>派生表每个停留可能有多行（不同
 * {@code algorithm_version} / {@code score_time}）。这里取「该停留最重的一次」，
 * 与「用最差状态判断是否入组」的临床口径一致。若取平均或首条，
 * 按阈值筛选会系统性少筛，而且少得没有规律。
 */
public final class CohortFilterSql {

    /** SQL 片段 + 按出现顺序排列的参数 */
    public record Compiled(String whereClause, List<Object> params) {
        public Compiled {
            whereClause = whereClause == null ? "" : whereClause;
            params = params == null ? List.of() : List.copyOf(params);
        }

        public boolean hasWhere() {
            return !whereClause.isEmpty();
        }
    }

    private CohortFilterSql() {
    }

    /**
     * 编译 WHERE 条件（不含 {@code WHERE} 关键字）。
     *
     * @param f       筛选条件
     * @param db      目标库名，用于子查询里的库名限定
     * @param mysql   目标库是否 MySQL 系。<b>必须由连接元数据判定</b>，
     *                不能用库名判断——研究库名 {@code zing_ccr_db_prod} 里
     *                既没有 mysql 也没有 dm 字样，按名字猜必然猜错。
     */
    public static Compiled compile(CohortFilter f, String db, boolean mysql) {
        List<String> parts = new ArrayList<>();
        List<Object> params = new ArrayList<>();

        if (f.keyword() != null) {
            parts.add("(CAST(s.patient_id AS CHAR) LIKE ? OR CAST(s.encounter_id AS CHAR) LIKE ?)");
            String like = "%" + f.keyword() + "%";
            params.add(like);
            params.add(like);
        }

        // 年龄：dim_patient 只有 birth_year，按入科年相减，误差 ≤1 岁。
        // 口径必须与页面显示的「年龄(估算)」一致，否则会出现
        // 「列表显示 64 岁但按 65 岁筛不到」的矛盾。
        // YEAR() 两侧都支持；注意 birth_year 可能为 NULL，比较结果会变成
        // NULL（被 WHERE 当作不匹配），这正是想要的：缺出生年的人无法按年龄筛。
        if (f.ageMin() != null) {
            parts.add(ageExpr() + " >= ?");
            params.add(f.ageMin());
        }
        if (f.ageMax() != null) {
            parts.add(ageExpr() + " <= ?");
            params.add(f.ageMax());
        }

        if (!f.genders().isEmpty()) {
            // dim_patient.gender 未归一化（源侧有 1/2 与 M/F 两种写法），
            // 因此按归一化后的集合反推所有可能的原始值。
            // 这些是固定常量而非用户输入，可以安全内联；换成占位符只会
            // 让参数个数随性别数变化，反而更难核对。
            List<String> raws = new ArrayList<>();
            for (String g : f.genders()) {
                if ("男".equals(g)) {
                    raws.add("'1'");
                    raws.add("'M'");
                    raws.add("'m'");
                    raws.add("'男'");
                } else {
                    raws.add("'2'");
                    raws.add("'F'");
                    raws.add("'f'");
                    raws.add("'女'");
                }
            }
            parts.add("p.gender IN (" + String.join(", ", raws) + ")");
        }

        // 派生表都是「每个停留多行」。用相关子查询取最值，
        // 而不是 JOIN —— 直接 JOIN 会让一个停留按评分条数扇出成多行，
        // 队列总数凭空变大且不会报错。
        addScoreRange(parts, params, db, "derived_sofa", "sofa_total",
                f.sofaMin(), f.sofaMax());
        addScoreRange(parts, params, db, "derived_apache2", "total_score",
                f.apache2Min(), f.apache2Max());
        addScoreRange(parts, params, db, "derived_kdigo", "stage",
                f.kdigoMin(), f.kdigoMax());

        if (f.inDepartFrom() != null) {
            parts.add("s.in_depart_time >= ?");
            params.add(f.inDepartFrom() + " 00:00:00");
        }
        if (f.inDepartTo() != null) {
            // 结束日含当天：用 < 次日 00:00 而不是 <= 当日 23:59:59，
            // 后者会漏掉 23:59:59.5 这类带毫秒的记录。
            parts.add("s.in_depart_time < " + nextDay(mysql));
            params.add(f.inDepartTo() + " 00:00:00");
        }
        if (f.losDaysMin() != null) {
            parts.add(losDaysExpr(mysql) + " >= ?");
            params.add(f.losDaysMin());
        }
        if (f.losDaysMax() != null) {
            parts.add(losDaysExpr(mysql) + " <= ?");
            params.add(f.losDaysMax());
        }

        if (f.onlyDeceased()) {
            parts.add("p.is_deceased = '1'");
        }

        return new Compiled(String.join(" AND ", parts), params);
    }

    /** 年龄表达式：入科年 − 出生年。别名 s / p 由调用方的 FROM 子句固定 */
    static String ageExpr() {
        return "(YEAR(s.in_depart_time) - p.birth_year)";
    }

    /** 停留天数：优先用已算好的 los_hours，缺失时退回按出入科时间差折算 */
    static String losDaysExpr(boolean mysql) {
        String hours = mysql
                ? "TIMESTAMPDIFF(HOUR, s.in_depart_time, s.out_depart_time)"
                : "DATEDIFF(HOUR, s.in_depart_time, s.out_depart_time)";
        return "COALESCE(s.los_hours, " + hours + ") / 24.0";
    }

    /**
     * 「给定日期的次日 00:00」的函数形态，参数由调用方以占位符绑定。
     *
     * <p>MySQL 系用 {@code DATE_ADD(?, INTERVAL 1 DAY)}；
     * DM8 用 {@code DATEADD(DAY, 1, ?)}（DM8 不支持 MySQL 的 DATE_ADD 写法）。
     * <b>两个分支都用 {@code ?}</b>——日期值仍走参数绑定，
     * 与「本类不拼任何值」的承诺一致；虽然日期已过格式校验，
     * 但一旦允许「这个是安全的所以可以拼」，边界就会逐步失守。
     */
    static String nextDay(boolean mysql) {
        return mysql ? "DATE_ADD(?, INTERVAL 1 DAY)" : "DATEADD(DAY, 1, ?)";
    }

    /**
     * 评分区间：相关子查询取该停留的最值。
     *
     * <p>写成 {@code (SELECT MAX(x) FROM derived WHERE stay_id = s.id) >= ?}：
     * 每行一次索引查找（走 {@code idx_derived_*_stay}），6,600 个停留量级下
     * 代价可接受；换成 JOIN + GROUP BY 则要物化整张派生表。
     */
    private static void addScoreRange(List<String> parts, List<Object> params, String db,
                                      String table, String column,
                                      Number min, Number max) {
        if (min == null && max == null) {
            return;
        }
        String sub = "(SELECT MAX(d." + column + ") FROM " + db + "." + table
                + " d WHERE d.stay_id = s.id AND d.del_flag = '0')";
        if (min != null) {
            parts.add(sub + " >= ?");
            params.add(min);
        }
        if (max != null) {
            parts.add(sub + " <= ?");
            params.add(max);
        }
    }

    /**
     * 排序子句。
     *
     * <p>列名同样只来自白名单常量（见 {@link CohortFilter#SORTABLE}），
     * 不接收外部输入；{@code filter.sortBy()} 已由 Parser 校验过。
     * 每个分支都带确定性 tie-breaker（{@code s.id}）——按评分排序时
     * 大量患者同分，没有 tie-breaker 会让分页结果在两次查询间漂移。
     */
    public static String orderBy(CohortFilter f, String db, boolean mysql) {
        String col = switch (f.sortBy()) {
            case "losDays" -> losDaysExpr(mysql);
            case "age" -> ageExpr();
            case "sofa" -> scoreSub(db, "derived_sofa", "sofa_total");
            case "apache2" -> scoreSub(db, "derived_apache2", "total_score");
            case "kdigo" -> scoreSub(db, "derived_kdigo", "stage");
            default -> "s.in_depart_time";
        };
        return " ORDER BY " + col + (f.sortDesc() ? " DESC" : " ASC") + ", s.id ASC";
    }

    private static String scoreSub(String db, String table, String column) {
        return "(SELECT MAX(d." + column + ") FROM " + db + "." + table
                + " d WHERE d.stay_id = s.id AND d.del_flag = '0')";
    }
}
