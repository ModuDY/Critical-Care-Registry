package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 变量字典的模块 → 事实表映射与覆盖率口径。
 *
 * <p><b>为什么这块必须单测：</b>映射写错不会报 SQL 错误，
 * 只会让覆盖率的数字偏大或偏小。页面上看不出任何异常 ——
 * 一个「覆盖率 0%」的变量和一个「真的没数据」的变量长得一模一样。
 * 而研究者据此判断「这个变量不能用」，结论就错了。
 */
class VariableCatalogTest {

    @Test
    @DisplayName("lab 的分母必须是 dim_encounter —— fact_lab 没有 stay_id")
    void labUsesEncounterGrain() {
        VariableCatalog.Grain g = VariableCatalog.grain("lab", null);
        assertNotNull(g);
        assertEquals("fact_lab", g.factTable());
        // 这是最关键的一条：fact_lab 只有 encounter_id。
        // 若误用 stay_id，覆盖率比值可能 > 1（一个住院对应多次 ICU 停留），
        // 而页面没有任何提示
        assertEquals("encounter_id", g.grainColumn());
        assertEquals("dim_encounter", g.baseTable());
    }

    @Test
    @DisplayName("其余模块都按 stay_id 统计")
    void otherModulesUseStayGrain() {
        for (String module : new String[]{"observe", "abs", "drug"}) {
            VariableCatalog.Grain g = VariableCatalog.grain(module, null);
            assertNotNull(g, "模块 " + module + " 应有口径");
            assertEquals("stay_id", g.grainColumn(), module);
            assertEquals("dim_stay", g.baseTable(), module);
        }
    }

    @Test
    @DisplayName("io 按方向分流到两张不同的表，不能混")
    void ioDirectionMapsToDifferentTables() {
        VariableCatalog.Grain in = VariableCatalog.grain("io", "i");
        VariableCatalog.Grain out = VariableCatalog.grain("io", "o");
        assertNotNull(in);
        assertNotNull(out);
        assertEquals("fact_input", in.factTable());
        assertEquals("fact_output", out.factTable());
        // 不分方向会把入量项算到出量表上，覆盖率直接为 0 且不报错
        assertNotEquals(in.factTable(), out.factTable());
    }

    @Test
    @DisplayName("io 无方向时不应返回任何口径——宁可报不支持，也不猜")
    void ioWithoutDirectionIsNull() {
        assertNull(VariableCatalog.grain("io", null),
                "io 缺 io_type 时不该猜方向，否则会把入量算到出量表");
        assertNull(VariableCatalog.grain("io", "d"),
                "描述项 d 不产事实，不该有口径");
    }

    @Test
    @DisplayName("未落事实表的模块如实返回不支持")
    void unsupportedModules() {
        // measure / doc / crrt / ecmo 目前没有装载器写对应事实表
        for (String module : new String[]{"measure", "crrt", "ecmo", "unknown"}) {
            assertNull(VariableCatalog.grain(module, null), "模块 " + module);
            assertFalse(VariableCatalog.supported(module), "模块 " + module);
        }
        assertFalse(VariableCatalog.supported(null));
    }

    @Test
    @DisplayName("覆盖率 SQL 必须带 del_flag 条件，软删行不算覆盖")
    void coverageSqlExcludesDeleted() {
        VariableCatalog.Grain g = VariableCatalog.grain("observe", null);
        String sql = VariableCatalog.coverageSql("db", g, true, "1,2,3");
        assertTrue(sql.contains("del_flag = '0'"), "软删行不该计入覆盖: " + sql);
        assertTrue(sql.contains("COUNT(DISTINCT stay_id)"),
                "覆盖数必须按实体去重，不是数行: " + sql);
        assertTrue(sql.contains("GROUP BY item_id"),
                "必须按 item 分组，而不是逐变量查: " + sql);
    }

    @Test
    @DisplayName("覆盖率 SQL 必须限定 item_id 范围——不能整表 GROUP BY")
    void coverageSqlRestrictsItemId() {
        String sql = VariableCatalog.coverageSql("db",
                VariableCatalog.grain("observe", null), true, "1,2,3");
        // fact_observation 1812 万行、索引不含 stay_id；整表聚合 = 1812 万次回表。
        // 限定 item_id IN (...) 才能走 (item_id, item_time) 索引的等值前缀
        assertTrue(sql.contains("item_id IN (1,2,3)"),
                "必须限定 item_id 范围，否则在千万行表上是全范围回表: " + sql);
    }

    @Test
    @DisplayName("lab 的覆盖 SQL 用 encounter_id，不是 stay_id")
    void labCoverageSqlUsesEncounter() {
        String sql = VariableCatalog.coverageSql("db",
                VariableCatalog.grain("lab", null), true, "7");
        assertTrue(sql.contains("COUNT(DISTINCT encounter_id)"), sql);
        assertFalse(sql.contains("stay_id"), "lab 不该出现 stay_id: " + sql);
    }

    @Test
    @DisplayName("所有事实表的数值列统一是 item_value")
    void valueExprIsItemValueEverywhere() {
        // 【这条断言原先写反了】原版是：
        //   assert"lab 用 value_num"
        // 它把「lab 的数值列叫 value_num」当成正确契约钉住，
        // 而事实是所有事实表都叫 item_value —— 该断言守护的正是 bug。
        //
        // 后果：源码里 lab/io/drug 三个模块拼出 value_num，
        // MySQL 报 1054 Unknown column，这三个模块的详情页与质量页全部打不开；
        // 而单测因为断言写反，始终是绿的。
        //
        // 现在改成对每张事实表都断言统一列名，
        // 并用 VariableCatalog.NUMERIC_COLUMN 取期望值，
        // 避免测试里再出现一份"独立猜测的列名"。
        for (String m : new String[]{"observe", "lab", "abs", "io", "drug"}) {
            assertEquals(VariableCatalog.NUMERIC_COLUMN,
                    VariableCatalog.grain(m, "o").valueExpr(),
                    "模块 " + m + " 的数值列应为 " + VariableCatalog.NUMERIC_COLUMN);
        }
        assertEquals("item_value", VariableCatalog.NUMERIC_COLUMN,
                "事实表数值列实测为 item_value；若 DDL 改了请同步改此处与 SqlColumnMatchesDdlTest");
    }

    @Test
    @DisplayName("参考区间：两段之间加分号，缺一段不影响另一段")
    void referenceRange() {
        assertEquals("正常 4 ~ 10",
                VariableCatalog.referenceRange("4", "10", null, null));
        assertEquals("危急 2 ~ 20",
                VariableCatalog.referenceRange(null, null, "2", "20"));
        assertEquals("正常 4 ~ 10；危急 2 ~ 20",
                VariableCatalog.referenceRange("4", "10", "2", "20"));
        // 全无时应返回 null，让前端显示「—」而不是空字符串
        assertNull(VariableCatalog.referenceRange(null, null, null, null));
    }

    @Test
    @DisplayName("参考区间缺一侧时用 -∞/+∞ 表示开区间")
    void referenceRangeOpenEnded() {
        assertEquals("正常 -∞ ~ 10",
                VariableCatalog.referenceRange(null, "10", null, null));
        assertEquals("正常 4 ~ +∞",
                VariableCatalog.referenceRange("4", null, null, null));
    }

    @Test
    @DisplayName("类型判定必须区分「明确文本」与「字典未声明」")
    void valueType() {
        assertEquals("数值（带单位）", VariableCatalog.valueType("1", true));
        assertEquals("数值", VariableCatalog.valueType("1", false));
        assertEquals("文本", VariableCatalog.valueType("0", true));
        assertEquals("文本", VariableCatalog.valueType("0", false));

        // 【本轮修复的核心】NULL 不等于 '0'。
        // 实测 dim_item 里只有 observe 写了 is_number（7 项为 1、168 项为 0），
        // lab/drug/io/abs 全是 NULL。旧实现把 NULL 压成 false，
        // 于是 10662 项（含 8745 项药品剂量）被谎报成「文本型」。
        assertEquals("未声明", VariableCatalog.valueType(null, true));
        assertEquals("未声明", VariableCatalog.valueType(null, false));
        assertEquals("未声明", VariableCatalog.valueType("", true),
                "空串与 NULL 同义：字典没声明");
        assertEquals("未声明", VariableCatalog.valueType("  ", true),
                "空白也按未声明处理，不是文本");
    }

    @Test
    @DisplayName("模块中文名：observe 与 observation 归一")
    void labels() {
        assertEquals("实验室", VariableCatalog.label("lab"));
        assertEquals("血气", VariableCatalog.label("abs"));
        assertEquals("观测", VariableCatalog.label("observe"));
        assertEquals("观测", VariableCatalog.label("observation"));
        assertEquals("出入量", VariableCatalog.label("io"));
        assertEquals("药品", VariableCatalog.label("drug"));
        assertEquals("未分类", VariableCatalog.label(null));
    }

    @Test
    @DisplayName("映射表规模：6 条口径（io 占两条）")
    void mapShape() {
        Map<String, VariableCatalog.Grain> m = VariableCatalog.asMap();
        assertEquals(6, m.size(), "实际: " + m.keySet());
        assertTrue(m.containsKey("io:i"));
        assertTrue(m.containsKey("io:o"));
    }
}
