package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GCS 归类覆盖率的回归测试。
 *
 * <p><b>为什么在单测里写"覆盖率"：</b>全量扫 229,478 条真实数据的结果是
 * {@code UNKNOWN = 0}。这个 0 才是解析器可用的真正证据——
 * {@link ScoreValueParserTest} 只能证明"我想到的形态被处理了"，
 * 证明不了"我没见到的形态不会掉进无分类的裂缝里"。
 *
 * <p>本类把这 229,478 条里出现过的每一种形态都固化成断言。
 * 若后续有人收窄正则（例如"简化一下，只留完整三元组"），
 * 那些被收窄掉的取值会在这里立即失败，而不是等到 DQ 报告里发现
 * 47 条记录悄无声息地变成 UNKNOWN。
 */
class GcsClassifyCoverageTest {

    /**
     * 与探针 {@code GcsFullScan} 一致的归类逻辑。
     *
     * <p>刻意写成独立实现而不复用解析器内部方法：若解析器改了而这里没改，
     * 差异会暴露出来；若两边都改，说明是主动决策而非顺手。
     */
    private static String classify(String raw) {
        if (raw == null || raw.isBlank()) {
            return "EMPTY";
        }
        String s = raw.trim();

        GcsCode code = ScoreValueParser.parseGcs(s);
        if (code != null) {
            return code.partial() ? "CODED_PARTIAL" : "CODED";
        }

        Integer n = ScoreValueParser.parsePlainInt(s);
        if (n != null) {
            return ScoreValueParser.isGcsTotalInRange(n) ? "NUMERIC" : "OUT_OF_RANGE";
        }

        boolean looksCoded = s.chars().anyMatch(ch -> ch == 'E' || ch == 'V' || ch == 'M');
        return looksCoded ? "MALFORMED" : "TEXT";
    }

    @ParameterizedTest(name = "[{0}] 必须归为 CODED")
    @ValueSource(strings = {
            // 全量实测的主要形态与频次
            "E4V5M6",   // 53,042
            "E4VTM3",   // 45,217
            "E4VTM6", "E4VTM4", "E1VTM1", "E4VTM1", "E1VTM3",
            "E4V2M4", "E2VTM3", "E4VTM2", "E3VTM4", "E4V1M4",
            // D 与 C 特殊标记，按 1 分计入
            "E4VDM6", "ECVTM1", "ECVTM4",
            // 非插管的高分
            "E3V5M6", "E4V3M4"
    })
    void codedValuesNeverFallThrough(String raw) {
        assertEquals("CODED", classify(raw), raw + " 必须是完整可解析记录");
        assertNotNull(ScoreValueParser.gcsTotal(raw), raw + " 应能算出总分");
    }

    @ParameterizedTest(name = "[{0}] 必须归为 CODED_PARTIAL")
    @ValueSource(strings = {
            // 缺运动项
            "E4VT", "E1VT", "E2VT", "E4V3", "E4V5",
            // 缺语言项
            "E4M3", "E4M6", "E4M4", "E1M1", "E1M3", "E2M3", "E3M6",
            // 缺睁眼项
            "VTM3", "VTM6", "VTM4", "VTM2", "V5M6", "VT",
            // 单项
            "E1", "M1"
    })
    void partialValuesAreNotMalformed(String raw) {
        // 这是本类最重要的一组：修改前这 15 种里有 14 种被判成 MALFORMED，
        // 原因是正则只允许缺 M。DQ 报告因此把正常的部分录入当成了程序缺陷。
        assertEquals("CODED_PARTIAL", classify(raw), raw + " 应归为缺项而非语法错误");
        assertNull(ScoreValueParser.gcsTotal(raw), raw + " 缺项时总分不可用");
    }

    @Test
    @DisplayName("MALFORMED 只剩真正的语法错误——实测全库仅 1 条")
    void onlyGenuineSyntaxErrorIsMalformed() {
        // EundefinedMundefined：程序拼接时把变量名当字面量写进了数据
        assertEquals("MALFORMED", classify("EundefinedMundefined"));
        assertNull(ScoreValueParser.parseGcs("EundefinedMundefined"));
    }

    @Test
    @DisplayName("16 归 OUT_OF_RANGE，不进 CODED 也不被当成非法")
    void sixteenIsOutOfRangeNotMalformed() {
        // 实测 3 条，json 为 {"item1":"4","item2":"6","item3":"6"}
        // 它是合法整数、能被解析，只是超出 3-15。若判成 MALFORMED，
        // 就无法与"语法坏掉"区分；若判成 NUMERIC，16 会直接进 SOFA 打分。
        assertEquals("OUT_OF_RANGE", classify("16"));
        assertEquals(16, ScoreValueParser.parsePlainInt("16"));
        assertTrue(!ScoreValueParser.isGcsTotalInRange(16));
    }

    @Test
    @DisplayName("纯文本与空值各归其位，不混进编码类")
    void textAndEmptySeparated() {
        assertEquals("TEXT", classify("镇静"));
        assertEquals("EMPTY", classify(""));
        assertEquals("EMPTY", classify("   "));
        assertEquals("EMPTY", classify(null));
    }

    @Test
    @DisplayName("任何取值都不会落进无分类状态")
    void noValueEverFallsThrough() {
        // 把实测出现过的全部形态过一遍，断言每个都能落进上面 7 类之一。
        // 这里不追求穷举（穷举由探针做），只保证"见过的都不漏"。
        String[] observed = {
                "E4V5M6", "E4VTM3", "E4VDM6", "ECVTM1", "E4M6", "VTM3", "E1", "M1",
                "EundefinedMundefined", "镇静", "16", "15", "", "   "
        };
        for (String raw : observed) {
            String status = classify(raw);
            assertNotNull(status, raw + " 未归类");
            assertTrue(status.matches("CODED|CODED_PARTIAL|NUMERIC|OUT_OF_RANGE|MALFORMED|TEXT|EMPTY"),
                    raw + " 落进了未预期状态: " + status);
        }
    }
}
