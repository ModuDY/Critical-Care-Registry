package com.ccr.web.stats.visualize;

import com.ccr.web.VariableCatalog;
import com.ccr.web.VariableService;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.stats.visualize.VisualizeService.PairSample;
import com.ccr.web.stats.visualize.VisualizeService.ValueRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自助可视化取数的纯逻辑与 SQL 契约测试。
 *
 * <p>风格与 {@code VariableCatalogTest} 一致：不连真库，断言 SQL 字符串与
 * 三态判定。列名拼错在真库上才报 1054，源码级断言是这里能做到的最强守护。
 */
class VisualizeServiceTest {

    @Test
    @DisplayName("空 filter = 全库口径，scope 文案与 VariableService.detail 一致")
    void emptyFilterMeansGlobal() {
        CohortFilter f = CohortFilterParser.parse("");
        assertTrue(f.isEmpty());
        VariableService.Scope scope = VisualizeService.scopeRef(null, f, "ccr", null);
        assertTrue(scope.global(), "不传 filter 必须是全库，不是筛出 0 条");
        assertEquals("全库（未按队列筛选）", scope.label());

        // 空对象同样等于不筛选，与 ChartController#parse 的语义保持一致
        VariableService.Scope fromObject =
                VisualizeService.scopeRef(null, CohortFilterParser.parse("{}"), "ccr", null);
        assertTrue(fromObject.global());
        assertEquals("全库（未按队列筛选）", fromObject.label());
    }

    @Test
    @DisplayName("非法 filter 必须 400，不能静默按全院算")
    void invalidFilterReturnsBadRequest() {
        ResponseStatusException bad = assertThrows(ResponseStatusException.class,
                () -> VisualizeController.parse("{not-json"));
        assertEquals(HttpStatus.BAD_REQUEST, bad.getStatusCode());
        assertTrue(bad.getReason().contains("筛选条件不合法"));

        ResponseStatusException unknownField = assertThrows(ResponseStatusException.class,
                () -> VisualizeController.parse("{\"notARealField\":1}"));
        assertEquals(HttpStatus.BAD_REQUEST, unknownField.getStatusCode());
    }

    @Test
    @DisplayName("lab 走 fact_lab / encounter_id，数值列是 item_value 而非 value_num")
    void labUsesFactLabItemValue() {
        VariableCatalog.Grain g = VisualizeService.grainOf("lab", null);
        assertNotNull(g);
        assertEquals("fact_lab", g.factTable());
        assertEquals("encounter_id", g.grainColumn());
        assertEquals("dim_encounter", g.baseTable());
        assertEquals("item_value", g.valueExpr());

        String meta = VisualizeService.metaSql("ccr", g, 42L, "", null, null);
        assertTrue(meta.contains("FROM ccr.fact_lab"), meta);
        assertTrue(meta.contains("item_value"), meta);
        assertFalse(meta.contains("value_num"), "事实表没有 value_num 这一列: " + meta);

        String base = VisualizeService.baseCountSql("ccr", g, " AND id IN (...)");
        assertTrue(base.contains("ccr.dim_encounter"), base);
        assertTrue(base.contains("del_flag = '0'"), base);

        String rows = VisualizeService.valueRowsSql("ccr", g, 42L,
                " AND encounter_id IN (...)", true, 100);
        assertTrue(rows.contains("encounter_id AS gid"), rows);
        assertFalse(rows.contains("stay_id"), "lab 没有 stay_id: " + rows);
    }

    @Test
    @DisplayName("io 按 io_type 分流两张事实表，跨表不能当同一粒度作图")
    void ioUsesTwoFactTables() {
        VariableCatalog.Grain in = VisualizeService.grainOf("io", "i");
        VariableCatalog.Grain out = VisualizeService.grainOf("io", "o");
        assertNotNull(in);
        assertNotNull(out);
        assertEquals("fact_input", in.factTable());
        assertEquals("fact_output", out.factTable());
        assertEquals("i", in.ioType());
        assertEquals("o", out.ioType());

        assertTrue(VisualizeService.valueRowsSql("ccr", in, 1L, "", true, 10)
                .contains("ccr.fact_input"));
        assertTrue(VisualizeService.valueRowsSql("ccr", out, 2L, "", true, 10)
                .contains("ccr.fact_output"));
        assertNull(VisualizeService.grainOf("io", null),
                "io 缺 io_type 时不能猜方向，否则会把入量算到出量表");
    }

    @Test
    @DisplayName("pairs 跨 grain 直接 400：不同事实表 / 不同 io 方向都拒绝")
    void pairsRejectDifferentGrain() {
        VariableCatalog.Grain lab = VisualizeService.grainOf("lab", null);
        VariableCatalog.Grain observe = VisualizeService.grainOf("observe", null);
        VariableCatalog.Grain ioIn = VisualizeService.grainOf("io", "i");
        VariableCatalog.Grain ioOut = VisualizeService.grainOf("io", "o");

        ResponseStatusException differentTable = assertThrows(ResponseStatusException.class,
                () -> VisualizeService.requireSameGrain(lab, observe));
        assertEquals(HttpStatus.BAD_REQUEST, differentTable.getStatusCode());
        assertTrue(differentTable.getReason().contains("散点要求两个变量来自同一事实表"));

        ResponseStatusException differentDirection = assertThrows(ResponseStatusException.class,
                () -> VisualizeService.requireSameGrain(ioIn, ioOut));
        assertEquals(HttpStatus.BAD_REQUEST, differentDirection.getStatusCode());

        // 同 grain 必须放行
        VisualizeService.requireSameGrain(lab, VisualizeService.grainOf("lab", null));
        VisualizeService.requireSameGrain(ioIn, VisualizeService.grainOf("io", "i"));
    }

    @Test
    @DisplayName("sampled：超过 limit 时标记抽样，未超过时明确写未抽样")
    void sampledFlag() {
        List<ValueRow> xs = new ArrayList<>();
        List<ValueRow> ys = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            String gid = "stay-" + i;
            xs.add(new ValueRow(gid, "1.0", BigDecimal.ONE));
            ys.add(new ValueRow(gid, "2.0", BigDecimal.TEN));
        }

        PairSample clipped = VisualizeService.pairSample(xs, ys, 3);
        assertTrue(clipped.sampled(), "5 对只画 3 点必须标 sampled");
        assertEquals(3, clipped.points().size());
        assertEquals(5, clipped.candidatePairs());
        assertEquals(BigDecimal.ONE, clipped.points().get(0).get(0));
        assertEquals(BigDecimal.TEN, clipped.points().get(0).get(1));

        PairSample full = VisualizeService.pairSample(xs, ys, 5);
        assertFalse(full.sampled());
        assertEquals(5, full.points().size());

        PairSample noPairs = VisualizeService.pairSample(xs, List.of(), 5);
        assertFalse(noPairs.sampled());
        assertTrue(noPairs.points().isEmpty());
    }

    @Test
    @DisplayName("limit 默认 5000、上限 20000，非正值回退默认")
    void limitClamp() {
        assertEquals(VisualizeService.DEFAULT_LIMIT, VisualizeService.clampLimit(0));
        assertEquals(VisualizeService.DEFAULT_LIMIT, VisualizeService.clampLimit(-10));
        assertEquals(5000, VisualizeService.clampLimit(5000));
        assertEquals(VisualizeService.MAX_LIMIT, VisualizeService.clampLimit(999999));
    }

    @Test
    @DisplayName("is_number 三态：1=number / 0=category / NULL 空串=unknown")
    void typeTriState() {
        assertEquals("number", VisualizeService.typeOf("1"));
        assertEquals("category", VisualizeService.typeOf("0"));
        assertEquals("unknown", VisualizeService.typeOf(null));
        assertEquals("unknown", VisualizeService.typeOf(""));
        assertEquals("unknown", VisualizeService.typeOf("  "));
        assertEquals("unknown", VisualizeService.typeOf("yes"));

        // unknown 允许画图，但必须如实带提示；不能借 valueType 把它压成文本
        assertEquals("字典未声明 is_number,按事实表数值列处理",
                VisualizeService.UNKNOWN_TYPE_HINT);
        assertNull(VisualizeService.bound("not-a-number"));
        assertEquals(new BigDecimal("3.5"), VisualizeService.bound("3.5"));
    }

    @Test
    @DisplayName("数值分档：等宽 10 档，边界写进 key，末档闭区间")
    void equalWidthBuckets() {
        List<String> keys = VisualizeService.bucketKeys(BigDecimal.ZERO,
                BigDecimal.TEN, VisualizeService.DEFAULT_BUCKETS);
        assertEquals(10, keys.size(), "10 档产生 10 个带边界的 key，不是 11 个");
        assertEquals("[0, 1)", keys.get(0));
        assertEquals("[9, 10]", keys.get(9));

        assertEquals(0, VisualizeService.bucketIndex(BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.TEN, 10));
        assertEquals(9, VisualizeService.bucketIndex(BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.TEN, 10));

        List<String> two = VisualizeService.bucketKeys(BigDecimal.ZERO,
                BigDecimal.TEN, 2);
        assertEquals("[0, 5)", two.get(0));
        assertEquals("[5, 10]", two.get(1));
    }

    @Test
    @DisplayName("分类变量即使 MIN/MAX 解析不出来，也不能被误判为无记录")
    void categoryEmptyCheckUsesRowCounts() {
        // 文本型 item_value（如「男」「女」）的 MIN/MAX 经 decimal() 会得到 null，
        // 但有效行明明有 5 行——用 min/max 判空会把整张饼图吞掉
        VisualizeService.Meta textWithRows =
                new VisualizeService.Meta(5L, 0L, 0L, 0L, null, null);
        assertTrue(VisualizeService.hasValidRows(textWithRows));

        VisualizeService.Meta allNull =
                new VisualizeService.Meta(5L, 5L, 0L, 0L, null, null);
        assertFalse(VisualizeService.hasValidRows(allNull));

        VisualizeService.Meta allOutOfRange =
                new VisualizeService.Meta(5L, 0L, 5L, 0L, null, null);
        assertFalse(VisualizeService.hasValidRows(allOutOfRange));
    }

    @Test
    @DisplayName("聚合 SQL：分档在库里做，越界/NULL 计入排除且 del_flag 常驻")
    void aggregateSqlContract() {
        VariableCatalog.Grain lab = VisualizeService.grainOf("lab", null);
        BigDecimal low = new BigDecimal("1");
        BigDecimal high = new BigDecimal("100");

        String meta = VisualizeService.metaSql("ccr", lab, 7L,
                " AND encounter_id IN (SELECT s.encounter_id FROM ccr.dim_stay s)", low, high);
        assertTrue(meta.contains("item_value < 1"), meta);
        assertTrue(meta.contains("item_value > 100"), meta);
        assertTrue(meta.contains("del_flag = '0'"), meta);
        assertTrue(meta.contains("item_id = 7"), meta);
        assertTrue(meta.indexOf("item_id = 7") < meta.indexOf("encounter_id IN"),
                "队列谓词必须接在 item_id 之后，不能改变索引访问路径: " + meta);

        String numeric = VisualizeService.numericBucketSql("ccr", lab, 7L, "", low, high,
                BigDecimal.ZERO, BigDecimal.TEN, 2);
        assertTrue(numeric.contains("FLOOR("), numeric);
        assertTrue(numeric.contains("GROUP BY CASE WHEN"), numeric);
        assertFalse(numeric.contains("value_num"), numeric);

        String category = VisualizeService.categoryBucketSql("ccr", lab, 7L, "", low, high);
        assertTrue(category.contains("GROUP BY item_value"), category);
        assertTrue(category.contains("ORDER BY n DESC, k"), category);
    }

    @Test
    @DisplayName("取行 SQL 两方言都有上限，且限定 item_id 走索引")
    void rowSqlDialects() {
        VariableCatalog.Grain obs = VisualizeService.grainOf("observe", null);
        String mysql = VisualizeService.valueRowsSql("ccr", obs, 9L, "", true, 5000);
        String dm = VisualizeService.valueRowsSql("ccr", obs, 9L, "", false, 5000);
        assertTrue(mysql.endsWith("LIMIT 5000"), mysql);
        assertTrue(dm.contains("ROWNUM <= 5000"), dm);
        assertTrue(mysql.contains("item_id = 9"), mysql);
        assertTrue(mysql.contains("del_flag = '0'"), mysql);
        assertTrue(mysql.contains("item_value IS NOT NULL"), mysql);
        assertTrue(mysql.indexOf("item_id = 9") < mysql.indexOf("ORDER BY"), mysql);
    }

    @Test
    @DisplayName("口径说明必须写明「不按参考区间过滤」，且不打印恒为 0 的越界计数")
    void noteDisclosesNoRangeFilter() {
        // 【这条断言守的是一个方法学决定，不是一个字符串】
        // 参考区间定义的是「正常」，不是「可信」。实测血小板计数按参考区间
        // [125, 350] 会剔掉 54071 行里的 37%，而被剔的正是 ICU 的低血小板；
        // 肌酐同理，AKI 的高值会被整段删掉。故改成只剔 NULL、全量进图。
        // 但「没过滤」必须写在口径说明里——否则读者会以为两端的收缩是数据本身，
        // 而那正是这类图最容易被误读的地方。
        VariableCatalog.Grain lab = VisualizeService.grainOf("lab", null);
        String note = VisualizeService.aggregateNote("全库（未按队列筛选）", true, lab,
                6483L, 34035L, 0L, 0L, false, false, false, 0L, "number");

        assertTrue(note.contains("不按 dim_item 参考区间过滤"), note);
        assertTrue(note.contains("34035"), "进图行数必须回显: " + note);
        assertFalse(note.contains("越界 0"),
                "没有越界行时不该打印一个恒为 0 的计数，那会让读者去追一个不存在的问题: " + note);

        // 有越界行时（分组路径仍可能带边界）要如实报出，不隐藏
        String withRange = VisualizeService.aggregateNote("全库（未按队列筛选）", true, lab,
                6483L, 34035L, 12L, 34L, false, false, false, 0L, "number");
        assertTrue(withRange.contains("NULL 12"), withRange);
        assertTrue(withRange.contains("越界 34"), withRange);
    }
}
