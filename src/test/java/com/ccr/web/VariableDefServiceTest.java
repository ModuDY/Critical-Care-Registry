package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 变量字典覆盖层的纯逻辑约束。
 *
 * <p><b>本类要守住的第一条是「什么都没配时，行为与改动前完全一致」。</b>
 * 这不是一句客套：038 未执行的现场必须能把变量字典照常打开，
 * 而这条约束最容易被后续改动破坏 —— 只要有人在 {@code list()} 里
 * 顺手加一个字段，或者让 {@code applyDef} 在 {@code def == null} 时也写点什么，
 * 「升级前 / 升级后」的输出就分叉了，而分叉的方向是「页面上多了一个空字段」，
 * 不会报错、不会被任何人发现。
 *
 * <p>第二条是<b>白名单必须在写入侧拦</b>。填错一个事实表名的后果不是异常，
 * 而是一张空表上算出的「覆盖 0」—— 看起来像「这个指标一条数据都没有」。
 * 所以拒绝时的提示必须带上可选值，让人当场改对。
 */
class VariableDefServiceTest {

    // ---------------------------------------------------------------
    // 覆盖层：def == null 时一行不改
    // ---------------------------------------------------------------

    private static Map<String, Object> sampleRow() {
        // 与 VariableService.variableRow 的产物同形（键与顺序都照抄）
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("code", "502227");
        row.put("name", "PLT");
        row.put("unit", "×10^9/L");
        row.put("type", "数值（带单位）");
        row.put("referenceRange", "正常 135.00 ~ 148.00");
        row.put("ioType", null);
        return row;
    }

    private static VariableDefService.Def def(boolean enabled, String displayName, String unit,
                                              String group, Integer sortNo) {
        return new VariableDefService.Def(1L, "lab", "502227", displayName, unit, group,
                enabled, sortNo, "fact_lab", "item_value", null, null, "admin", null);
    }

    @Test
    @DisplayName("没有配置时（def == null）行内容逐字段不变 —— 这就是「代码兜底」")
    void nullDefLeavesRowUntouched() {
        Map<String, Object> row = sampleRow();
        Map<String, Object> before = new LinkedHashMap<>(row);
        VariableDefService.applyDef(row, null);
        assertEquals(before, row, "def 为 null 时不允许写入任何字段，"
                + "否则「清空配置后输出与改动前一致」就不成立了");
    }

    @Test
    @DisplayName("停用的配置同样不改行（停用靠 list() 跳过，不靠这里改值）")
    void disabledDefLeavesRowUntouched() {
        Map<String, Object> row = sampleRow();
        Map<String, Object> before = new LinkedHashMap<>(row);
        VariableDefService.applyDef(row, def(false, "血小板计数", "10^9/L", "血常规", 5));
        assertEquals(before, row);
    }

    @Test
    @DisplayName("启用后显示名/单位/分组/排序被覆盖，但类型与参考区间不动")
    void enabledDefOverridesDisplayOnly() {
        Map<String, Object> row = sampleRow();
        VariableDefService.applyDef(row, def(true, "血小板计数", "10^9/L", "血常规", 5));

        assertEquals("血小板计数", row.get("name"));
        assertEquals("10^9/L", row.get("unit"));
        assertEquals("血常规", row.get("group"));
        assertEquals(5, row.get("sortNo"));
        assertEquals("DEF", row.get("varSource"));
        // 类型仍由 dim_item.is_number 决定，不由覆盖层改写：
        // 让「改了单位就顺手改类型」会让两个字段互相污染
        assertEquals("数值（带单位）", row.get("type"));
        assertEquals("正常 135.00 ~ 148.00", row.get("referenceRange"));
        assertEquals("502227", row.get("code"));
    }

    @Test
    @DisplayName("空串等于不覆盖：留空的名/单位/分组别把原值抹掉")
    void blankFieldsDoNotOverride() {
        Map<String, Object> row = sampleRow();
        VariableDefService.applyDef(row, def(true, "  ", "", null, null));
        assertEquals("PLT", row.get("name"), "显示名为空白时保留字典原名");
        assertEquals("×10^9/L", row.get("unit"), "单位留空时保留字典原单位");
        assertFalse(row.containsKey("group"));
        assertFalse(row.containsKey("sortNo"));
    }

    // ---------------------------------------------------------------
    // 白名单
    // ---------------------------------------------------------------

    @Test
    @DisplayName("模块白名单与 VariableCatalog 的映射同源（不是另抄一份）")
    void moduleWhitelistComesFromCatalog() {
        List<String> modules = VariableDefService.modules();
        assertEquals(List.of("observe", "lab", "abs", "io", "drug"), modules,
                "白名单必须由 VariableCatalog.asMap() 推导，且 io 只出现一次");
        for (String m : modules) {
            assertTrue(VariableCatalog.supported(m), m + " 必须在 VariableCatalog 里有事实表");
        }
    }

    @Test
    @DisplayName("io 的两个方向各一张事实表，其余模块各一张")
    void factTablesFollowCatalog() {
        assertEquals(List.of("fact_input", "fact_output"), VariableDefService.factTables("io"));
        assertEquals(List.of("fact_lab"), VariableDefService.factTables("lab"));
        assertEquals(List.of("fact_observation"), VariableDefService.factTables("observe"));
        assertEquals(List.of(), VariableDefService.factTables("measure"),
                "measure 没有事实表 —— 它压根不在白名单里");
    }

    @Test
    @DisplayName("配置一个不存在的模块：拒绝，并列出可选值")
    void unknownModuleIsRejectedWithOptions() {
        VariableDefService.Draft d = VariableDefService.validate(Map.of(
                "module", "measure", "code", "X1", "displayName", "测量项"));
        assertNotNull(d.error(), "不在白名单的模块必须被拒绝");
        assertTrue(d.error().contains("measure"));
        assertNotNull(d.hint());
        for (String m : VariableDefService.modules()) {
            assertTrue(d.hint().contains(m), "提示里要列出可选模块，缺了 " + m);
        }
    }

    @Test
    @DisplayName("配置一个不属于该模块的事实表：拒绝，并列出该模块的可选事实表")
    void foreignFactTableIsRejectedWithOptions() {
        VariableDefService.Draft d = VariableDefService.validate(Map.of(
                "module", "lab", "code", "502227", "displayName", "血小板计数",
                "factTable", "fact_observation"));
        assertNotNull(d.error());
        assertTrue(d.error().contains("fact_observation"));
        assertTrue(d.hint().contains("fact_lab"), "提示里要给出可选事实表");
        // 关键：不允许写到「运行期去查一张与本模块不符的表」那一步
        assertNull(d.factTable());
    }

    @Test
    @DisplayName("取值列只允许 item_value —— 别的列名一律拒绝")
    void valueColumnWhitelist() {
        VariableDefService.Draft bad = VariableDefService.validate(Map.of(
                "module", "lab", "code", "1", "displayName", "x", "valueColumn", "value_num"));
        assertNotNull(bad.error(), "value_num 是不存在的列，必须拒绝");
        assertTrue(bad.hint().contains("item_value"));

        VariableDefService.Draft ok = VariableDefService.validate(Map.of(
                "module", "lab", "code", "1", "displayName", "x", "valueColumn", "item_value"));
        assertNull(ok.error());
        assertEquals("item_value", ok.valueColumn());
    }

    // ---------------------------------------------------------------
    // 参数补全与校验
    // ---------------------------------------------------------------

    @Test
    @DisplayName("合法输入补全默认事实表与取值列，默认启用")
    void validDraftGetsDefaults() {
        VariableDefService.Draft d = VariableDefService.validate(Map.of(
                "module", "LAB", "code", " 502227 ", "displayName", " 血小板计数 "));
        assertNull(d.error(), "模块名大小写、首尾空格都要能容忍");
        assertEquals("lab", d.module());
        assertEquals("502227", d.code());
        assertEquals("血小板计数", d.displayName());
        assertEquals("fact_lab", d.factTable(), "事实表留空时按模块默认补全");
        assertEquals("item_value", d.valueColumn());
        assertTrue(d.enabled(), "新建默认启用：默认停用会让「保存成功却看不到变化」");
        assertNull(d.ioType());
    }

    @Test
    @DisplayName("io 模块必须给方向，否则拒绝并列出 i / o")
    void ioRequiresDirection() {
        VariableDefService.Draft bad = VariableDefService.validate(Map.of(
                "module", "io", "code", "3001", "displayName", "去甲肾上腺素"));
        assertNotNull(bad.error());
        assertTrue(bad.hint().contains("i") && bad.hint().contains("o"));

        VariableDefService.Draft ok = VariableDefService.validate(Map.of(
                "module", "io", "code", "3001", "displayName", "去甲肾上腺素", "ioType", "i"));
        assertNull(ok.error());
        assertEquals("fact_input", ok.factTable());
        assertEquals("i", ok.ioType());
    }

    @Test
    @DisplayName("必填项缺失、排序号非整数：都要有明确原因")
    void requiredFieldsAndSortNo() {
        assertNotNull(VariableDefService.validate(Map.of("module", "lab", "code", "1"))
                .error());
        assertTrue(VariableDefService.validate(Map.of("module", "lab", "code", "1"))
                .error().contains("显示名"));

        VariableDefService.Draft badSort = VariableDefService.validate(Map.of(
                "module", "lab", "code", "1", "displayName", "x", "sortNo", "abc"));
        assertNotNull(badSort.error());
        assertTrue(badSort.error().contains("整数"));

        VariableDefService.Draft okSort = VariableDefService.validate(Map.of(
                "module", "lab", "code", "1", "displayName", "x", "sortNo", "12"));
        assertNull(okSort.error());
        assertEquals(Integer.valueOf(12), okSort.sortNo());
    }

    @Test
    @DisplayName("enabled 传 false / '0' / 'false' 都算停用，省略则默认启用")
    void enabledParsing() {
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("module", "lab");
        base.put("code", "1");
        base.put("displayName", "x");

        Map<String, Object> off = new LinkedHashMap<>(base);
        off.put("enabled", false);
        assertFalse(VariableDefService.validate(off).enabled());

        Map<String, Object> off2 = new LinkedHashMap<>(base);
        off2.put("enabled", "0");
        assertFalse(VariableDefService.validate(off2).enabled());

        assertTrue(VariableDefService.validate(base).enabled(), "省略 enabled 时默认启用");
    }

    // ---------------------------------------------------------------
    // 配置值与代码口径不一致要被看见，而不是悄悄生效
    // ---------------------------------------------------------------

    @Test
    @DisplayName("配置的事实表与代码口径不一致时标 mismatch（不改运行期行为，但要说出来）")
    void mismatchIsSurfaced() {
        VariableDefService.Def aligned = new VariableDefService.Def(1L, "io", "3001",
                "去甲肾上腺素", "mg", null, true, null, "fact_input", "item_value", "i",
                null, "admin", null);
        assertFalse(aligned.mismatch());

        VariableDefService.Def crossed = new VariableDefService.Def(2L, "io", "3001",
                "去甲肾上腺素", "mg", null, true, null, "fact_output", "item_value", "i",
                null, "admin", null);
        assertTrue(crossed.mismatch(),
                "配了出量表而 io_type=i：必须标出来，否则两个说法并存、谁也不知道哪个生效");
    }

    @Test
    @DisplayName("管理页下发的模块选项里，io 标了 needsIoType，其余没有")
    void moduleOptionsFlagIo() {
        // moduleOptions 只读常量，不碰数据库（故是 static）
        List<Map<String, Object>> opts = new ArrayList<>(VariableDefService.moduleOptions());
        assertEquals(5, opts.size());
        for (Map<String, Object> o : opts) {
            boolean io = "io".equals(o.get("module"));
            assertEquals(io, o.get("needsIoType"), "只有 io 需要填方向");
            assertEquals(VariableCatalog.label(String.valueOf(o.get("module"))), o.get("label"));
        }
    }
}
