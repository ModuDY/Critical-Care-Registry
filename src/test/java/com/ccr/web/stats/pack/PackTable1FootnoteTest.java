package com.ccr.web.stats.pack;

import com.ccr.web.stats.ChartService;
import com.ccr.web.stats.Table1Service;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 包内 {@code table1.csv} / {@code table1.md} 的脚注与 n 列守卫。
 *
 * <p><b>守的是一个「页面对、包里漏」的缺陷。</b>单页面接口的脚注早就写了
 * 「SOFA 按完整度 ≥5/6 过滤、APACHE II 不列」，但那句话在
 * {@code PackTextWriter} 里没有对应实现。于是包里出现的是：
 * <pre>
 * SOFA 评分 | 分 | 6.6 ± 1.3 | ...
 * </pre>
 * 接收方看到这个数，无从知道它只基于 21 例；而研究包是要被贴进论文的表 1，
 * 「这个均值基于几个人」不是可选信息。
 *
 * <p><b>为什么断言「两件产物含同一段话」而不是各断各的：</b>两边各写一份
 * 措辞时，只要有一处漏改，就变成「页面说缺项 ≤1 才计入、包里的表却列了全部」。
 * 故断言取的是 {@link Table1Service#scoreCaliberNote} 这个唯一来源的输出。
 */
class PackTable1FootnoteTest {

    private static final String CALIBER_START = "SOFA 与 APACHE II 的总分均为「已知项之和」";

    @Test
    @DisplayName("table1.md 含评分口径脚注，例数取自本批结果")
    void mdCarriesScoreCaliberNote() {
        String md = text(PackTextWriter.table1Md(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));

        assertTrue(md.contains(CALIBER_START),
                "table1.md 的注释里必须有评分口径——包里只有数字时，接收方会以为取数漏了：\n" + md);
        assertTrue(md.contains("本批 100 例中 7 例达标（缺失率 93.0%）"),
                "脚注的例数必须来自本批 table1（total=100、sofa.overall.n=7），"
                        + "缺失率是「没达标的占比」而不是达标率：\n" + md);
        assertTrue(md.contains("APACHE II 因 14 项中多数无事实层来源"),
                "APACHE II 不列的理由必须随包外发：\n" + md);
        assertFalse(md.contains("6,623"),
                "不得出现历史批次的例数（full-20261101 的 6,623）：\n" + md);
        assertFalse(md.contains("97.8"),
                "不得出现历史批次的缺失率：\n" + md);
    }

    @Test
    @DisplayName("table1.csv 含同一条评分口径（与 md 同源，不是各写一份）")
    void csvCarriesSameCaliberNote() {
        String csv = text(PackTextWriter.table1Csv(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));

        assertTrue(csv.startsWith("\uFEFF"), "table1.csv 必须带 BOM（Excel 双击不乱码）");
        assertTrue(csv.contains("# 评分口径,"),
                "csv 的说明行必须带评分口径：\n" + csv);
        assertTrue(csv.contains(CALIBER_START), "口径正文必须与 md 完全一致：\n" + csv);
        assertTrue(csv.contains("本批 100 例中 7 例达标（缺失率 93.0%）"),
                "csv 的例数同样取自本批结果：\n" + csv);
    }

    @Test
    @DisplayName("新增临床变量口径随包外发：诊断文本的「否」不等于临床排除")
    void mdAndCsvCarryClinicalVariableNote() {
        String md = text(PackTextWriter.table1Md(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));
        String csv = text(PackTextWriter.table1Csv(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));

        String note = Table1Service.clinicalVariableNote();
        assertTrue(md.contains(note), "table1.md 必须带新增变量的识别口径：\n" + md);
        assertTrue(csv.contains("# 临床变量口径,"), "table1.csv 必须有对应说明行：\n" + csv);
        assertTrue(csv.contains("无诊断记录计为缺失"),
                "csv 与 md 必须同源，不能各写一份：\n" + csv);
    }

    @Test
    @DisplayName("连续变量行有 n 列：6.6 ± 1.3 必须能看出基于几例")
    void continuousRowsExposeN() {
        String md = text(PackTextWriter.table1Md(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));
        String csv = text(PackTextWriter.table1Csv(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));

        assertTrue(md.contains("| 变量 | 单位 | n | 总体 (n=100) |"),
                "md 表头必须声明 n 列：\n" + md);
        assertTrue(md.contains("| SOFA 评分 | 分 | 7 | 9.0 ± 2.0 |"),
                "SOFA 行的 n 必须是 7（不是总体 100）：\n" + md);
        assertTrue(csv.contains("变量,单位,n,总体(n=100)"),
                "csv 表头必须声明 n 列：\n" + csv);
        assertTrue(csv.contains("SOFA 评分,分,7,9.0 ± 2.0"),
                "csv 的 SOFA 行同样要给出 n=7：\n" + csv);
    }

    @Test
    @DisplayName("分类变量的 n 是百分比的分母（非缺失数），不是总体 N，且不得为负")
    void categoricalRowsExposeDenominator() {
        String md = text(PackTextWriter.table1Md(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));

        // 【曾经算成负数】n 列原先是 total − missing，而分类行的 total 本身
        // 就已经是非缺失数，于是真实库里「入科病区」那行输出 1255 − 2594 = −1339。
        // 本 fixture 刻意保留 missing > 0（10 例缺失），因为开发自测用的
        // 性别、出科结局两行恰好无缺失，恰好让这个错误看不见。
        assertTrue(md.contains("| KDIGO 分期 | 期 | 90 | 90 |"),
                "分类行 n 应为百分比的分母（非缺失 90），不能做 total − missing：\n" + md);
        assertFalse(md.contains("| KDIGO 分期 | 期 | -"),
                "n 列出现负数是算术错误（分母不含缺失，再减一次必然为负）：\n" + md);
        assertTrue(md.contains("n 列是该行实际参与计算的例数"),
                "n 列的含义必须在注释里写明，否则接收方会把它当成分母或总数：\n" + md);
    }

    @Test
    @DisplayName("缺失越多，n 越不能变成负数——这正是原实现的失效方向")
    void nNeverGoesNegativeWhenMissingIsLarge() {
        // 用一个「缺失远大于非缺失」的分类行复现原缺陷：
        // 非缺失 30、缺失 70，旧写法给出 30 − 70 = −40。
        Map<String, Object> overall = new LinkedHashMap<>();
        overall.put("n", 30);
        overall.put("total", 30);
        overall.put("missing", 70);
        overall.put("categories", List.of(Map.of("label", "有", "display", "30 (100.0%)")));

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", "ward");
        row.put("label", "入科病区");
        row.put("unit", "");
        row.put("kind", "categorical");
        row.put("overall", overall);
        row.put("byGroup", new LinkedHashMap<>());
        row.put("test", Map.of());
        row.put("smd", Map.of());

        Map<String, Object> t1 = new LinkedHashMap<>();
        t1.put("total", 100L);
        t1.put("groupKey", "deceased");
        t1.put("groupLabel", "住院死亡");
        t1.put("groupValues", List.of());
        t1.put("rows", List.of(row));

        String md = text(PackTextWriter.table1Md(t1, "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));
        assertTrue(md.contains("| 入科病区 |  | 30 | 30 |"),
                "缺失 70、非缺失 30 的行，n 必须是 30：\n" + md);

        String csv = text(PackTextWriter.table1Csv(t1, "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));
        assertTrue(csv.contains("入科病区,,30,30"),
                "csv 的同一行也必须是 30，两件产物不能各算一套：\n" + csv);
    }

    @Test
    @DisplayName("md 表头与分隔行列数一致（原先少一格，表格渲染是歪的）")
    void mdSeparatorMatchesHeader() {
        String md = text(PackTextWriter.table1Md(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));
        String header = null;
        String separator = null;
        for (String line : md.split("\n")) {
            if (line.startsWith("| 变量 |")) {
                header = line;
                continue;
            }
            if (header != null && separator == null && line.startsWith("|---|")) {
                separator = line;
            }
        }
        assertTrue(header != null && separator != null, "找不到表头或分隔行：\n" + md);
        long headerCells = header.chars().filter(c -> c == '|').count();
        long sepCells = separator.chars().filter(c -> c == '|').count();
        assertTrue(headerCells == sepCells,
                "表头有 " + headerCells + " 条竖线、分隔行有 " + sepCells + " 条，"
                        + "列数不一致时多数渲染器补一个空列而不报错：\n" + header + "\n" + separator);
    }

    @Test
    @DisplayName("阈值取常量：脚注里的「缺项 ≤1」与 ChartService 同值")
    void thresholdComesFromConstant() {
        String md = text(PackTextWriter.table1Md(table1(), "DS-T", "0123456789abcdef",
                "deceased", "未加任何筛选条件"));
        assertTrue(md.contains("取缺项 ≤" + ChartService.SOFA_USABLE_MISSING),
                "脚注的阈值必须来自 ChartService.SOFA_USABLE_MISSING，"
                        + "与页面和取数同源：\n" + md);
    }

    // ---------- fixture ----------

    /**
     * 最小可用的 {@code Table1Service.build()} 结果。
     *
     * <p>刻意让 SOFA 的 n（7）远小于 total（100）：这正是缺陷的形态——
     * 只看 {@code 9.0 ± 2.0} 无法区分「100 例」与「7 例」。
     */
    private static Map<String, Object> table1() {
        Map<String, Object> sofaOverall = new LinkedHashMap<>();
        sofaOverall.put("n", 7);
        sofaOverall.put("missing", 93);
        sofaOverall.put("display", "9.0 ± 2.0");
        sofaOverall.put("missingRate", 93.0);

        Map<String, Object> sofaByGroup = new LinkedHashMap<>();
        sofaByGroup.put("存活", displayOnly("9.1 ± 2.1"));
        sofaByGroup.put("死亡", displayOnly("8.5 ± 1.9"));

        Map<String, Object> sofa = new LinkedHashMap<>();
        sofa.put("key", "sofa");
        sofa.put("label", "SOFA 评分");
        sofa.put("unit", "分");
        sofa.put("kind", "continuous");
        sofa.put("overall", sofaOverall);
        sofa.put("byGroup", sofaByGroup);
        sofa.put("test", Map.of());
        sofa.put("smd", Map.of());

        // 分类行的 total 是「非缺失例数」，不是总体 N（总体 N 在 table1.total 上）：
        // 100 例中 10 例缺失 → 这一行的百分比分母是 90。
        // 早期 fixture 把 total 写成 100，恰好让 total − missing 的错误算法
        // 也算出 90，于是测试替这个 bug 做了掩护。
        Map<String, Object> catOverall = new LinkedHashMap<>();
        catOverall.put("n", 90);
        catOverall.put("total", 90);
        catOverall.put("missing", 10);
        catOverall.put("categories", List.of(Map.of(
                "label", "0 期", "display", "45 (50.0%)")));

        Map<String, Object> kdigoByGroup = new LinkedHashMap<>();
        kdigoByGroup.put("存活", Map.of("total", 54, "missing", 6,
                "categories", List.of(Map.of("label", "0 期", "display", "28 (51.9%)"))));
        kdigoByGroup.put("死亡", Map.of("total", 36, "missing", 4,
                "categories", List.of(Map.of("label", "0 期", "display", "17 (47.2%)"))));

        Map<String, Object> kdigo = new LinkedHashMap<>();
        kdigo.put("key", "kdigo");
        kdigo.put("label", "KDIGO 分期");
        kdigo.put("unit", "期");
        kdigo.put("kind", "categorical");
        kdigo.put("overall", catOverall);
        kdigo.put("byGroup", kdigoByGroup);
        kdigo.put("test", Map.of());
        kdigo.put("smd", Map.of());

        Map<String, Object> table1 = new LinkedHashMap<>();
        table1.put("total", 100L);
        table1.put("groupKey", "deceased");
        table1.put("groupLabel", "住院死亡");
        table1.put("groupValues", List.of("存活", "死亡"));
        table1.put("rows", List.of(sofa, kdigo));
        return table1;
    }

    private static Map<String, Object> displayOnly(String display) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("display", display);
        return m;
    }

    private static String text(byte[] bytes) {
        // 不剥 BOM：csv 的 BOM 本身是被断言的属性，剥掉就测不出来了
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
