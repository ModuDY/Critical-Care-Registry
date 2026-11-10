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

    // ================================================================
    // 队列口径下的 SQL（本轮联动修复）
    // ================================================================

    @org.junit.jupiter.api.Nested
    @DisplayName("覆盖率 SQL 加队列范围")
    class CohortScopedSql {

        private static final VariableCatalog.Grain OBS =
                VariableCatalog.grain("observe", null);
        private static final VariableCatalog.Grain LAB =
                VariableCatalog.grain("lab", null);

        @Test
        @DisplayName("全库口径必须与改动前逐字相同——新路径不得偷偷改老口径")
        void emptyPredicateIsIdenticalToBefore() {
            String before = VariableCatalog.coverageSql("db", OBS, true, "1,2,3");
            String after = VariableCatalog.coverageSql("db", OBS, true, "1,2,3", "");
            assertEquals(before, after,
                    "空队列时必须与老路径一字不差；多一个空格都会让执行计划与"
                            + "历史记录对不上，而数字看起来一样，没人会去查");

            // 分母同理：全库时不允许多出任何谓词
            assertEquals(OBS.baseCountSql("db"), OBS.baseCountSql("db", ""));
            assertFalse(OBS.baseCountSql("db").contains("IN ("),
                    "全库分母是纯 COUNT(*)，不带任何集合条件");
        }

        @Test
        @DisplayName("队列谓词必须接在 item_id 之后：访问路径不许被改变")
        void cohortPredicateGoesAfterItemId() {
            String sql = VariableCatalog.coverageSql("db", OBS, true, "1,2,3",
                    " AND stay_id IN (SELECT s.id FROM db.dim_stay s)");

            int itemIdAt = sql.indexOf("item_id IN (");
            int cohortAt = sql.indexOf("stay_id IN (");
            assertTrue(itemIdAt > 0 && cohortAt > 0, sql);
            assertTrue(cohortAt > itemIdAt,
                    "队列条件必须排在 item_id 之后。若让它去驱动查询，一次就要把"
                            + "1,812 万行按 stay_id 过滤一遍，而这是每 50 个变量扫一次：" + sql);

            // GROUP BY 必须是最后一个子句，否则语法都不对
            assertTrue(sql.indexOf("GROUP BY") > cohortAt, sql);
        }

        @Test
        @DisplayName("分母的队列条件落在维表主键上，不是落在事实表粒度上")
        void basePredicateUsesBasePk() {
            String sql = OBS.baseCountSql("db",
                    " AND id IN (SELECT s.id FROM db.dim_stay s)");
            assertTrue(sql.startsWith("SELECT COUNT(*) FROM db.dim_stay"), sql);
            assertTrue(sql.contains(" AND id IN ("), sql);
            assertTrue(sql.contains("del_flag = '0'"), "软删守卫不能因为加了条件就丢：" + sql);
        }

        @Test
        @DisplayName("lab 按 encounter 粒度、其余按 stay 粒度——这一个字之差决定比值会不会 >1")
        void grainColumnIsRespected() {
            assertEquals("encounter_id", LAB.grainColumn());
            assertEquals("stay_id", OBS.grainColumn());
        }

        @Test
        @DisplayName("null 谓词与空串等价：调用方漏传不该拼出 \"AND null\"")
        void nullPredicateIsSafe() {
            String withNull = VariableCatalog.coverageSql("db", OBS, true, "1", null);
            String withEmpty = VariableCatalog.coverageSql("db", OBS, true, "1", "");
            assertEquals(withEmpty, withNull);
            assertFalse(withNull.contains("null"), withNull);
        }

        @Test
        @DisplayName("单变量详情也要跟着队列：否则范围与覆盖率并排显示时互相矛盾")
        void valueStatsFollowsCohort() {
            // 全库：与改动前逐字相同
            assertEquals(VariableCatalog.valueStatsSql("db", OBS, 42L),
                    VariableCatalog.valueStatsSql("db", OBS, 42L, ""));

            String sql = VariableCatalog.valueStatsSql("db", OBS, 42L,
                    " AND stay_id IN (SELECT s.id FROM db.dim_stay s)");
            // 值域的 MIN/MAX 若来自不在队列里的病人，页面会给出一个
            // 「覆盖 82% 却范围 0.5–38.2」的组合，两项都算得通、并排看才矛盾
            assertTrue(sql.indexOf("item_id = 42") < sql.indexOf("stay_id IN ("), sql);
            assertTrue(sql.contains("MIN(") && sql.contains("MAX("), sql);
        }
    }
}
