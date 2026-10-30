package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 检验值解析（方案 §4.4 规则 2/3）。
 * <p>
 * 这些用例围绕一件事：<b>解析器不得静默改变数值、也不得静默丢弃结果</b>。
 * 方案记录过的失效模式是「报表看起来正常，实际数据被悄悄改了」，
 * 所以每条断言都针对一种"看起来过了、其实错了"的情形。
 */
class LabValueTest {

    @Test
    @DisplayName("纯数值：整数、负数、正号、省略整数部分的小数")
    void parsesPlainDecimals() {
        assertEquals(new BigDecimal("12"), LabValue.parse("12").itemValue());
        assertEquals(new BigDecimal("-1.5"), LabValue.parse("-1.5").itemValue());
        assertEquals(new BigDecimal("+12"), LabValue.parse("+12").itemValue());
        // ".5" 是合法十进制写法，LIS 偶有输出；不能因形式少见就判成文本
        assertEquals(new BigDecimal("0.5"), LabValue.parse(".5").itemValue());
        assertEquals(new BigDecimal("-0.5"), LabValue.parse("-.5").itemValue());
    }

    @Test
    @DisplayName("纯数值的关系符为 null，状态为 NUMERIC 且可参与精确计算")
    void plainValuesAreExact() {
        LabValue v = LabValue.parse("1.23");

        assertNull(v.comparator(), "无符号时 comparator 必须为 null，不能填默认值");
        assertEquals(LabParseStatus.NUMERIC, v.parseStatus());
        assertTrue(v.exact());
        assertTrue(v.storable());
    }

    @Test
    @DisplayName("<0.01 必须同时保留方向与数值——只留数值等于宣称精确测到 0.01")
    void keepsComparatorAndValue() {
        LabValue v = LabValue.parse("<0.01");

        assertEquals(LabComparator.LT, v.comparator());
        assertEquals(new BigDecimal("0.01"), v.itemValue());
        assertEquals(LabParseStatus.BELOW_LIMIT, v.parseStatus());
        // 数值可入库，但绝不能被当作精确测量
        assertTrue(v.storable());
        assertFalse(v.exact(), "有界值不是精确测量，用它做精确比较会引入系统性偏差");
    }

    @Test
    @DisplayName(">=100 与 <=5 的方向各自正确——<= 不能被误拆成 < 加 =5")
    void comparatorDirectionIsCorrect() {
        assertEquals(LabComparator.GTE, LabValue.parse(">=100").comparator());
        assertEquals(new BigDecimal("100"), LabValue.parse(">=100").itemValue());
        assertEquals(LabParseStatus.ABOVE_LIMIT, LabValue.parse(">=100").parseStatus());

        // 两字符的关系符若匹配顺序写反，会得到 LT 且 body="=5"→ 解析失败
        LabValue le = LabValue.parse("<=5");
        assertEquals(LabComparator.LTE, le.comparator());
        assertEquals(new BigDecimal("5"), le.itemValue(), "<= 被误拆成 < 加 =5 了");
        assertEquals(LabParseStatus.BELOW_LIMIT, le.parseStatus());

        assertEquals(LabComparator.GT, LabValue.parse(">100").comparator());
        assertEquals(LabParseStatus.ABOVE_LIMIT, LabValue.parse(">100").parseStatus());
    }

    @Test
    @DisplayName("全角 ≤ ≥ 与半角等价——LIS 界面会输出全角符号")
    void acceptsFullWidthComparators() {
        assertEquals(LabComparator.LTE, LabValue.parse("≤5").comparator());
        assertEquals(LabComparator.GTE, LabValue.parse("≥100").comparator());
        assertEquals(new BigDecimal("5"), LabValue.parse("≤5").itemValue());
    }

    @Test
    @DisplayName("1.2.3 绝不能被宽松正则吞成 1.2——那是把数值改了还不留痕")
    void rejectsMultipleDecimalPoints() {
        LabValue v = LabValue.parse("1.2.3");

        assertNull(v.itemValue(), "1.2.3 不可解析；若给出 1.2，等于静默改写数值");
        assertEquals(LabParseStatus.TEXT, v.parseStatus());
        assertEquals("1.2.3", v.textValue(), "原值必须完整保留供人工复核");
    }

    @Test
    @DisplayName("正则必须自身严格，不能靠 BigDecimal 抛异常兜底")
    void patternIsStrictByItself() {
        // 上一条对 1.2.3 的保护其实来自 BigDecimal("1.2.3") 抛异常，
        // 而不是正则本身。正则若写成 [\d.]+ ，形态不合法的 "1."、".." 会先被放行，
        // 只是恰好又被 BigDecimal 拒掉——换个宽松解析后端（如 Double.parseDouble
        // 会接受 "1."）就会静默出错。这里直接对正则行为断言，堵住这个盲点。
        // 必须引用主代码的同一份 Pattern，不能在此重建一个字面量副本，
        // 否则主代码改宽后本测试依然通过，等于没测。
        java.util.regex.Pattern p = LabValue.DECIMAL;

        for (String bad : new String[]{"1.", ".", "..", "1..2", "1.2.3", "-", "+", "+.", "-."}) {
            assertFalse(p.matcher(bad).matches(), "严格正则不应接受: " + bad);
        }
        for (String good : new String[]{"1", "-1", "+1", "1.5", "-1.5", ".5", "-.5"}) {
            assertTrue(p.matcher(good).matches(), "严格正则应接受: " + good);
        }
    }

    @Test
    @DisplayName("千分位逗号、科学计数法、尾随小数点一律判文本，不猜")
    void rejectsAmbiguousFormats() {
        for (String raw : new String[]{"1,234.5", "1.2E3", "1.2e3", "1."}) {
            LabValue v = LabValue.parse(raw);
            assertEquals(LabParseStatus.TEXT, v.parseStatus(), raw + " 不应被当作数值");
            assertNull(v.itemValue(), raw + " 给出了数值，说明用了宽松规则");
            assertEquals(raw, v.textValue());
        }
    }

    @Test
    @DisplayName("文本结果（阳性/阴性）保留原文，数值为空")
    void keepsTextResults() {
        LabValue v = LabValue.parse("阳性");

        assertEquals(LabParseStatus.TEXT, v.parseStatus());
        assertNull(v.itemValue());
        assertEquals("阳性", v.textValue(), "文本型检验必须原样保留，否则在库里等于不存在");
        assertFalse(v.storable(), "没有数值可写，storable 必须为 false");
    }

    @Test
    @DisplayName("只有符号没有数字（如单个 '<'）判文本，不猜方向")
    void loneSymbolIsText() {
        assertEquals(LabParseStatus.TEXT, LabValue.parse("<").parseStatus());
        assertEquals(LabParseStatus.TEXT, LabValue.parse(">").parseStatus());
    }

    @Test
    @DisplayName("null 与空白：状态区分 EMPTY，原值分别保留 null 与原文")
    void handlesNullAndBlank() {
        assertEquals(LabParseStatus.EMPTY, LabValue.parse(null).parseStatus());
        assertEquals(LabParseStatus.EMPTY, LabValue.parse("").parseStatus());
        assertEquals(LabParseStatus.EMPTY, LabValue.parse("   ").parseStatus());

        // 空白值的原值也要原样留着：审计要看源里究竟写了什么
        assertEquals("   ", LabValue.parse("   ").rawValue());
    }

    @Test
    @DisplayName("前后空格不影响解析，但原值照原样保留")
    void trimsForParsingOnly() {
        LabValue v = LabValue.parse("  1.23  ");

        assertEquals(new BigDecimal("1.23"), v.itemValue());
        assertEquals(LabParseStatus.NUMERIC, v.parseStatus());
        assertEquals("  1.23  ", v.rawValue(), "原值不能因为解析而被修剪");
    }

    @Test
    @DisplayName("5.0000 这类补零值必须判 NUMERIC——按字面小数位判会把大量正常值误标溢出")
    void trailingZerosAreNormalized() {
        // LIS 常把 5 输出成 "5.0000"；字面 4 位小数恰好等于上限，
        // 但 "5.00000" 是 5 位，若不先去零会被误判 OVERFLOW_SCALE
        LabValue v = LabValue.parse("5.00000");

        assertEquals(LabParseStatus.NUMERIC, v.parseStatus(),
                "补零不代表精度溢出，必须先 stripTrailingZeros");
        assertTrue(v.storable());
        // 数值不变（0.00000 之外的部分），只是可存性判断用了归一化后的形式
        assertEquals(0, new BigDecimal("5.00000").compareTo(v.itemValue()));
    }

    @Test
    @DisplayName("小数超 4 位判 OVERFLOW_SCALE：不能无损入库，必须标记而不是截断")
    void detectsScaleOverflow() {
        LabValue v = LabValue.parse("0.123456");

        assertEquals(LabParseStatus.OVERFLOW_SCALE, v.parseStatus());
        assertFalse(v.storable(),
                "DECIMAL(12,4) 装不下 6 位小数。若标 NUMERIC，入库时会被静默截断成 0.1235");
        assertEquals(new BigDecimal("0.123456"), v.itemValue(),
                "原数值仍要保留供追溯，不能提前截断");
    }

    @Test
    @DisplayName("整数位超 8 位判 OVERFLOW_RANGE")
    void detectsRangeOverflow() {
        LabValue v = LabValue.parse("123456789");

        assertEquals(LabParseStatus.OVERFLOW_RANGE, v.parseStatus());
        assertFalse(v.storable());
    }

    @Test
    @DisplayName("边界：99999999.9999 恰好装满 DECIMAL(12,4)，必须可存")
    void boundaryValuesAreStorable() {
        LabValue v = LabValue.parse("99999999.9999");

        assertEquals(LabParseStatus.NUMERIC, v.parseStatus(),
                "8 位整数 + 4 位小数正好是 DECIMAL(12,4) 的上界，不该判溢出");
        assertTrue(v.storable());

        // 再进一位就装不下了
        assertFalse(LabValue.parse("999999999.9999").storable());
    }

    @Test
    @DisplayName("有界值同样要过溢出检查——<0.123456 的小数位超限也不能标可存")
    void boundedValueStillChecksScale() {
        LabValue v = LabValue.parse("<0.123456");

        assertEquals(LabComparator.LT, v.comparator());
        assertFalse(v.storable(), "关系符不改变精度是否可存");
    }

    @Test
    @DisplayName("永不抛异常：任意畸形输入都返回可判定的结果")
    void neverThrows() {
        String[] inputs = {null, "", " ", "-", ".", "..", "1..2", "abc", "<", "<<",
                "1.2.3.4", "0x10", "١٢٣", "1e", "NaN", "Infinity", "\u0000",
                "1234567890123456789012345678901234567890"};

        for (String in : inputs) {
            LabValue v = assertDoesNotThrow(() -> LabValue.parse(in), "解析抛异常了: " + in);
            assertNotNull(v.parseStatus(), "状态不得为 null: " + in);
        }
    }

    @Test
    @DisplayName("入库只有 storableValue 一个出口——itemValue 在溢出时仍保留原值，直接写会被静默截断")
    void onlyStorableValueMayBeWritten() {
        // 溢出：原始数值保留供追溯，但入库出口必须为 null
        LabValue over = LabValue.parse("0.123456");
        assertEquals(new BigDecimal("0.123456"), over.itemValue(), "原始数值要留下供诊断");
        assertNull(over.storableValue(),
                "溢出值若从 storableValue 出去，说明入口没拦住，数据库会静默截断成 0.1235");

        // 超范围同理
        assertNull(LabValue.parse("123456789").storableValue());

        // 可存时两个出口一致
        LabValue ok = LabValue.parse("<0.01");
        assertEquals(new BigDecimal("0.01"), ok.storableValue());

        // 文本没有数值出口
        assertNull(LabValue.parse("阳性").storableValue());
    }

    @Test
    @DisplayName("凡 storableValue 非空，必满足 DECIMAL(12,4) 的精度与范围")
    void storableValueAlwaysFitsTargetColumn() {
        String[] inputs = {"1", "-1", "0.1234", "99999999.9999", "<0.01", ">100",
                "5.00000", "0.123456", "123456789", "999999999.9999", "1.2.3", "abc"};

        for (String in : inputs) {
            BigDecimal v = LabValue.parse(in).storableValue();
            if (v == null) {
                continue;
            }
            BigDecimal normalized = v.stripTrailingZeros();
            int frac = Math.max(0, normalized.scale());
            int integerDigits = normalized.precision() - normalized.scale();

            assertTrue(frac <= 4, in + " 的小数位 " + frac + " 超过 4，入库会被截断");
            assertTrue(integerDigits <= 8, in + " 的整数位 " + integerDigits + " 超过 8，装不下");
        }
    }

    @Test
    @DisplayName("超长数字串必须判 TEXT/溢出而非抛异常或给出错误精度")
    void veryLongNumberDoesNotBreak() {
        LabValue v = LabValue.parse("1234567890123456789012345678901234567890");

        // 它是合法的十进制字面量，解析成功但必然装不进 DM/MY 的 DECIMAL(12,4)
        assertTrue(v.itemValue() != null);
        assertFalse(v.storable(), "40 位整数不可能存进 DECIMAL(12,4)");
        assertEquals(LabParseStatus.OVERFLOW_RANGE, v.parseStatus());
    }

    @Test
    @DisplayName("textValue 只对 TEXT 返回内容，数值型返回 null——避免同一信息写两处")
    void textValueOnlyForText() {
        assertNull(LabValue.parse("1.23").textValue());
        assertNull(LabValue.parse("<0.01").textValue());
        assertEquals("阳性", LabValue.parse("阳性").textValue());
    }
}
