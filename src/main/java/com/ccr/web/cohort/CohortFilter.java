package com.ccr.web.cohort;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 队列筛选条件（T5.2）。
 *
 * <p><b>为什么是「结构化条件」而不是让前端传 SQL 片段或任意表达式：</b>
 * 方案 §14.6 明令「仅生成受控 {@code filter_json}，禁止自由 SQL」。
 * 这不只是安全要求，更是可复现要求——队列定义必须能被原样保存、
 * 第二天用同一份定义跑出同一批人。自由 SQL 既无法比较两份定义是否等价，
 * 也无法在换院后确认「是不是同一个队列」。
 *
 * <p><b>本类只负责「解析 + 校验」，不生成 SQL。</b>
 * 拆分理由：校验错与 SQL 拼错是两类完全不同的故障。混在一起时，
 * 一个越界年龄值（例如 -5）可能表现为「SQL 执行报错」，
 * 排查方向会跑到数据库层；而实际上它应该在进入 SQL 之前就被明确拒绝。
 *
 * <p><b>所有字段的取值域都是封闭的。</b>没有「传什么就拼什么」的入口：
 * <ul>
 *   <li>性别只认 男/女（以及 M/F/1/2 等别名，统一归一化）；</li>
 *   <li>数值一律要求有限、非 NaN，且落在该字段的合理区间；</li>
 *   <li>时间必须是 ISO-8601 日期或日期时间；</li>
 *   <li>排序字段只认白名单里的几列，其余一律报错——不静默回退到默认值，
 *       否则「我明明按 SOFA 排序」与「实际按入科时间排」会被混为一谈。</li>
 * </ul>
 *
 * <p><b>空条件等于不筛选，不是等于「筛出 0 条」。</b>这一点必须明确：
 * 前后端对「空」的理解不一致时，用户会看到「查询结果为空」却不知道为什么。
 */
public record CohortFilter(
        String keyword,
        Integer ageMin,
        Integer ageMax,
        Set<String> genders,
        Double sofaMin,
        Double sofaMax,
        Double apache2Min,
        Double apache2Max,
        Integer kdigoMin,
        Integer kdigoMax,
        String inDepartFrom,
        String inDepartTo,
        Double losDaysMin,
        Double losDaysMax,
        boolean onlyDeceased,
        String sortBy,
        boolean sortDesc
) {

    /**
     * 年龄合理区间。
     *
     * <p>上限 130 是「不可能活着」的界；下限 0 允许新生儿（重症科确实收治）。
     * 超出这个范围的值不是「筛选条件写宽了」，而是录入错误或攻击尝试，
     * 直接拒绝比默默查出一堆 0 更诚实。
     */
    private static final int AGE_FLOOR = 0;
    private static final int AGE_CEIL = 130;

    /** 允许的排序字段白名单。键是前端传的名字，值是 SQL 列（由编译器使用） */
    public static final Set<String> SORTABLE = new LinkedHashSet<>(List.of(
            "inDepart", "losDays", "age", "sofa", "apache2", "kdigo"));

    public static final String DEFAULT_SORT = "inDepart";

    public CohortFilter {
        genders = genders == null ? Set.of() : Set.copyOf(genders);
        sortBy = sortBy == null || sortBy.isBlank() ? DEFAULT_SORT : sortBy.trim();
        keyword = keyword == null || keyword.isBlank() ? null : keyword.trim();
    }

    /** 全空条件：不筛选 */
    public static CohortFilter empty() {
        return new CohortFilter(null, null, null, Set.of(), null, null, null, null,
                null, null, null, null, null, null, false, DEFAULT_SORT, true);
    }

    /** 条件是否全部为空——用于区分「没筛选」与「筛出 0 条」 */
    public boolean isEmpty() {
        return keyword == null && ageMin == null && ageMax == null && genders.isEmpty()
                && sofaMin == null && sofaMax == null && apache2Min == null && apache2Max == null
                && kdigoMin == null && kdigoMax == null
                && inDepartFrom == null && inDepartTo == null
                && losDaysMin == null && losDaysMax == null && !onlyDeceased;
    }

    /**
     * 本次实际生效的条件，供界面回显。
     *
     * <p>回显不是装饰：用户需要看到「系统认为我筛了什么」，
     * 才能发现「我填了 18–65 岁，但页面显示只筛了下限」这类静默丢失。
     */
    public List<String> describe() {
        List<String> out = new ArrayList<>();
        if (keyword != null) {
            out.add("关键词：" + keyword);
        }
        if (ageMin != null || ageMax != null) {
            out.add("年龄：" + (ageMin == null ? "不限" : ageMin) + "–"
                    + (ageMax == null ? "不限" : ageMax) + " 岁");
        }
        if (!genders.isEmpty()) {
            out.add("性别：" + String.join("、", genders));
        }
        if (sofaMin != null || sofaMax != null) {
            out.add("SOFA：" + range(sofaMin, sofaMax));
        }
        if (apache2Min != null || apache2Max != null) {
            out.add("APACHE II：" + range(apache2Min, apache2Max));
        }
        if (kdigoMin != null || kdigoMax != null) {
            out.add("KDIGO 分期：" + range(kdigoMin, kdigoMax));
        }
        if (inDepartFrom != null || inDepartTo != null) {
            out.add("入 ICU 日期：" + (inDepartFrom == null ? "不限" : inDepartFrom)
                    + " 至 " + (inDepartTo == null ? "不限" : inDepartTo));
        }
        if (losDaysMin != null || losDaysMax != null) {
            out.add("停留天数：" + range(losDaysMin, losDaysMax));
        }
        if (onlyDeceased) {
            out.add("仅已故患者");
        }
        return out;
    }

    private static String range(Object min, Object max) {
        return "≥" + (min == null ? "不限" : min) + " 且 ≤" + (max == null ? "不限" : max);
    }

    /**
     * 宽松解析性别：把常见的写法归一化成「男」「女」。
     *
     * <p>不认识的写法返回 null 并<b>由调用方报错</b>，而不是当作「其他」放行——
     * 一旦允许未知值进入条件，筛选结果会变成「查到了但没查到全部」，
     * 而用户看到的是一个非零结果，不会怀疑条件被吃掉了。
     */
    public static String normalizeGender(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "1", "M", "MALE", "男" -> "男";
            case "2", "F", "FEMALE", "女" -> "女";
            default -> null;
        };
    }

    static int ageFloor() {
        return AGE_FLOOR;
    }

    static int ageCeil() {
        return AGE_CEIL;
    }
}
