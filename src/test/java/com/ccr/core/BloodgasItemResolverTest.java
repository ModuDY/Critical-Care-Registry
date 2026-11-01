package com.ccr.core;

import com.ccr.core.BloodgasItemResolver.ItemRef;
import com.ccr.core.BloodgasItemResolver.Resolution;
import com.ccr.core.BloodgasItemResolver.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 血气面板角色解析：解决两院字典编码体系不同导致的静默失配。
 *
 * <p><b>本测试的数据全部来自实测，不是编的：</b>
 * <pre>
 *   A 院 config_abs_item（15 项）：
 *     502842 PO2ct(mmHg) / 11010272 FiO2(%) / 505845 LA(mmol/L)
 *   B 院 config_abs_item（8 项）：
 *     101 PH / 102 pC02 / 103 p02 / 104 Na+ / 105 K+ / 106 Ca++ / 107 Glu / 108 Lac
 * </pre>
 * 硬编码 A 院编码在 B 院命中 0 行——这是本轮修复的直接起因。
 */
class BloodgasItemResolverTest {

    /** A 院真实字典（按 item_code 排序，与实测顺序一致） */
    private static final List<ItemRef> SITE_A = List.of(
            new ItemRef("11010272", "FiO2", 11),
            new ItemRef("502842", "PO2ct", 12),
            new ItemRef("502844", "PH", 14),
            new ItemRef("505845", "LA", 19),
            new ItemRef("505848", "HCO3-", 20));

    /** B 院真实字典（达梦，8 项全量） */
    private static final List<ItemRef> SITE_B = List.of(
            new ItemRef("101", "PH", 1),
            new ItemRef("102", "pC02", 2),
            new ItemRef("103", "p02", 3),
            new ItemRef("104", "Na+", 4),
            new ItemRef("105", "K+", 5),
            new ItemRef("106", "Ca++", 6),
            new ItemRef("107", "G1u", 7),
            new ItemRef("108", "Lac", 8));

    @Test
    @DisplayName("A 院：按已知编码命中三项，与修复前结果一致")
    void siteAUsesKnownCodes() {
        Resolution r = BloodgasItemResolver.resolve(SITE_A);

        assertEquals("502842", r.codeByRole().get(Role.PAO2));
        assertEquals("11010272", r.codeByRole().get(Role.FIO2));
        assertEquals("505845", r.codeByRole().get(Role.LACTATE));
        assertTrue(r.complete());
        assertTrue(r.fio2Available());
        assertEquals(3, r.panelCodes().size());
    }

    @Test
    @DisplayName("B 院：p02=103 靠名称兜底命中，不再整段失配")
    void siteBFallsBackToName() {
        Resolution r = BloodgasItemResolver.resolve(SITE_B);

        assertEquals("103", r.codeByRole().get(Role.PAO2),
                "B 院 p02 必须被解析为 PaO2，否则血气整段为空且不报错");
        assertEquals("108", r.codeByRole().get(Role.LACTATE),
                "B 院 Lac 必须被解析为乳酸");
        // 修复前 PAO2 会取到 A 院硬编码 502842，在 B 院命中 0 行
        assertFalse(r.panelCodes().contains("502842"), "B 院不应出现 A 院编码");
        assertTrue(r.complete(), "B 院有 p02 与 Lac，必需项齐备");
        assertFalse(r.fio2Available(), "B 院字典确实没有 FiO2 项");
        assertTrue(r.missingOptional().contains(Role.FIO2));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("FiO2")),
                "缺 FiO2 必须留下可审计说明，不能静默当作呼吸项正常");
    }

    @Test
    @DisplayName("归一化把字母 O 折成数字 0，并去掉括号单位与符号")
    void normalizesOToZero() {
        // A 院写法 PO2ct（字母 O）与 B 院写法 p02（数字 0）归一化后指向同一项
        assertEquals("P02CT", BloodgasItemResolver.normalize("PO2ct"));
        assertEquals("P02", BloodgasItemResolver.normalize("p02"));
        assertEquals("FI02", BloodgasItemResolver.normalize("FiO2(%)"),
                "括号内的单位必须被去掉，否则带单位的写法无法匹配");
        assertEquals("LA", BloodgasItemResolver.normalize("LA(mmol/L)"));
        // 两种写法都必须出现在别名集合里，否则折叠了也匹配不上
        assertTrue(BloodgasItemResolver.aliasesOf(Role.PAO2).containsAll(
                List.of("P02CT", "P02")));
    }

    @Test
    @DisplayName("缺必需项时 complete() 为 false，且点名缺哪个角色")
    void missingRequiredIsNamed() {
        // 只有 Lac，没有 PaO2
        Resolution r = BloodgasItemResolver.resolve(List.of(new ItemRef("108", "Lac", 8)));

        assertFalse(r.complete());
        assertEquals(List.of(Role.PAO2), r.missingRequired());
        assertTrue(r.codeByRole().containsKey(Role.LACTATE));
    }

    @Test
    @DisplayName("已知编码优先于名称兜底，不会被同名项抢走")
    void knownCodeWinsOverName() {
        // 字典里既有 A 院已知编码，又有一个名称像是 PaO2 的干扰项
        Resolution r = BloodgasItemResolver.resolve(List.of(
                new ItemRef("502842", "PO2ct", 12),
                new ItemRef("999", "p02", 99)));

        assertEquals("502842", r.codeByRole().get(Role.PAO2),
                "已确认编码必须优先，名称兜底不能覆盖它");
        assertFalse(r.panelCodes().contains("999"));
    }

    @Test
    @DisplayName("空字典不猜测：complete() 为 false 且不产生任何编码")
    void emptyDictionaryProducesNothing() {
        Resolution r = BloodgasItemResolver.resolve(List.of());

        assertTrue(r.panelCodes().isEmpty());
        assertFalse(r.complete());
        assertTrue(r.missingRequired().containsAll(List.of(Role.PAO2, Role.LACTATE)));
        assertTrue(r.missingOptional().contains(Role.FIO2));
    }

    @Test
    @DisplayName("名称无法识别时不乱猜：编码不会凭空归到某角色")
    void unknownNameIsNotGuessed() {
        Resolution r = BloodgasItemResolver.resolve(List.of(
                new ItemRef("200", "自定义指标", 20)));

        assertTrue(r.roleByCode().isEmpty(),
                "识别不了的项目不得被归入血气角色，否则会把无关指标算进 SOFA");
        assertTrue(r.panelCodes().isEmpty());
    }
}
