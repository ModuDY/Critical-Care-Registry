package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.cohort.MetricRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 宽表 SELECT 的拼接守护（P2）。
 *
 * <p><b>为什么这段字符串必须被钉在断言里：</b>列与列之间的逗号边界
 * 只有真库会报错。改造宽表为「按注册表拼接」时，我把
 * {@code p.is_deceased,} 的尾逗号留在原处，又让 {@code metricColumns}
 * 自带前置逗号，生成的是「, , (SELECT ...)」。全部单元测试通过，
 * 只在真实 MariaDB 上执行时抛 {@code 1064 语法错误}。
 *
 * <p>这类错误无法靠「逻辑看着对」避免：它既不是空指针也不会让断言失败，
 * 而是两个都对的分支拼在一起才错。唯一可靠的手段是把最终产物钉住。
 *
 * <p>同时守住「新指标自动进宽表」这条通用化承诺——
 * 若哪天有人在宽表里重新手写列名，这里会立刻发现缺列。
 */
class WideSelectColumnsTest {

    private static DatasetBuilderService service() {
        DataSourceProperties props = new DataSourceProperties();
        // 库名取自配置，与生产一致，便于对照真实表名
        props.getResearch().getSchemas().setResearch("zing_ccr_db_prod");
        // manifest 传 null：本用例只测 SELECT 字符串拼接，不走取证路径。
        // 构造上允许 null 是为了让这类纯字符串测试不必起库
        return new DatasetBuilderService(new DataSourceRegistry(props), props, null);
    }

    private static String select(String filterJson) {
        CohortFilter f = com.ccr.web.cohort.CohortFilterParser.parse(filterJson);
        CohortFilterSql.Compiled where = CohortFilterSql.compile(f, "zing_ccr_db_prod", true);
        return service().wideSelect(where, true);
    }

    @Test
    @DisplayName("列之间不得出现连续逗号")
    void noDoubleComma() {
        String sql = select("{\"sofaMin\":2}");
        // 连续逗号（允许中间有空格）是拼接边界的典型症状，
        // 它在 MySQL 上表现为 1064，而不是「少一列」
        assertFalse(sql.matches("(?s).*,\\s*,.*"),
                "出现连续逗号，SQL 会在真实库上语法报错：" + sql);
    }

    @Test
    @DisplayName("每个已注册指标都在宽表里出现，且读的是注册表指定的列")
    void everyMetricAppears() {
        String sql = select("{\"sofaMin\":2,\"apache2Min\":10,\"kdigoMin\":1}");
        for (MetricRegistry.Metric m : MetricRegistry.all()) {
            assertTrue(sql.contains(m.table() + " d "),
                    "宽表应读取 " + m.table() + "：" + sql);
            assertTrue(sql.contains("AS " + m.column()),
                    "宽表缺少指标列 " + m.column() + "，新增指标应自动进入宽表");
        }
    }

    @Test
    @DisplayName("SOFA 的质量伴随列必须保留")
    void sofaMissingColumnKept() {
        String sql = select("{}");
        // 没有这一列，使用者无法区分「SOFA=2」与「只测了 1 项所以 SOFA=2」
        assertTrue(sql.contains("AS sofa_missing"), "缺少 missing_item_count 伴随列：" + sql);
    }

    @Test
    @DisplayName("筛选条件被拼进 WHERE，且不带 WHERE 时不产生空条件")
    void whereClauseHandling() {
        String withFilter = select("{\"sofaMin\":2}");
        assertTrue(withFilter.contains(" AND ("), "有筛选条件时应拼入 WHERE：" + withFilter);

        String noFilter = select("{}");
        assertFalse(noFilter.contains(" AND ()"),
                "无条件时不应出现空括号，MySQL 会报语法错：" + noFilter);
        assertFalse(noFilter.contains(" AND ("),
                "无条件时不应拼入 AND 子句：" + noFilter);
    }

    @Test
    @DisplayName("主查询的 FROM 与 WHERE 各只出现一次（子查询内的不计）")
    void singleFromClause() {
        String sql = select("{\"sofaMin\":2}");
        // 子查询里也会出现 FROM / WHERE，因此不能直接数字符串总数。
        // 主查询的标志是它从 dim_stay 起步、紧跟 LEFT JOIN dim_patient。
        String mainFrom = " FROM zing_ccr_db_prod.dim_stay s"
                + " LEFT JOIN zing_ccr_db_prod.dim_patient p ON p.id = s.patient_id";
        assertEquals(1, countOccurrences(sql, mainFrom),
                "主查询 FROM 应只出现一次，实际：" + sql);

        // 主 WHERE 是紧跟 joined 之后的那一个
        String mainWhere = "WHERE s.del_flag = '0' AND (";
        assertEquals(1, countOccurrences(sql, mainWhere),
                "主查询 WHERE 应只出现一次，实际：" + sql);
    }

    private static int countOccurrences(String s, String sub) {
        int n = 0;
        int i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }
}
