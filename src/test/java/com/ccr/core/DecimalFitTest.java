package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DECIMAL(p,s)} 可存性判据。
 *
 * <p>这里的每一条都对应一次真实故障或一次几乎发生的故障：判宽了会放过脏值
 * （入库报 Error 1264、整批回滚），判严了会把正常值挡在门外（数据静默变少）。
 * 所以边界必须逐个钉住，而不是只验一个"超大的被挡住"。
 */
class DecimalFitTest {

    /** 事实表 item_value / score_value 的列宽 */
    private static final int P = 12;
    private static final int S = 4;

    @Nested
    @DisplayName("整数位边界（DECIMAL(12,4)：整数位最多 8 位）")
    class IntegerBoundary {

        @Test
        @DisplayName("上界 99999999.9999 可存，再多一位就装不下")
        void maxStorable() {
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("99999999.9999"), P, S));
            assertEquals(DecimalFit.Verdict.OVERFLOW_RANGE,
                    DecimalFit.check(new BigDecimal("100000000"), P, S));
            assertEquals(DecimalFit.Verdict.OVERFLOW_RANGE,
                    DecimalFit.check(new BigDecimal("123456789"), P, S));
        }

        @Test
        @DisplayName("负号不影响判据：范围按绝对值算")
        void negativeSameMagnitude() {
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("-99999999.9999"), P, S));
            assertEquals(DecimalFit.Verdict.OVERFLOW_RANGE,
                    DecimalFit.check(new BigDecimal("-100000000"), P, S));
        }

        @Test
        @DisplayName("实测脏值必须被挡住（补数就是被这两行拖死的）")
        void realDirtyValues() {
            // oi_cvp = 22222222222222222（17 位）
            assertEquals(DecimalFit.Verdict.OVERFLOW_RANGE,
                    DecimalFit.check(new BigDecimal("22222222222222222"), P, S));
            // oi_ylll = 300 多位数字串
            String huge = "9".repeat(320);
            assertEquals(DecimalFit.Verdict.OVERFLOW_RANGE,
                    DecimalFit.check(new BigDecimal(huge), P, S));
        }

        @Test
        @DisplayName("科学计数法按真实量级判，不能因为字面短就放过")
        void scientificNotation() {
            // 1E+8 == 100000000，整数 9 位，同样装不下
            assertEquals(DecimalFit.Verdict.OVERFLOW_RANGE,
                    DecimalFit.check(new BigDecimal("1E+8"), P, S));
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("1E+7"), P, S));
        }

        @Test
        @DisplayName("DECIMAL(14,4) 比 (12,4) 宽两位：出入量/用药用得着")
        void widerColumn() {
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("9999999999.9999"), 14, S));
            assertEquals(DecimalFit.Verdict.OVERFLOW_RANGE,
                    DecimalFit.check(new BigDecimal("10000000000"), 14, S));
        }
    }

    @Nested
    @DisplayName("小数位边界（DECIMAL(12,4)：小数最多 4 位）")
    class ScaleBoundary {

        @Test
        @DisplayName("尾随零不算小数位：LIS 把 5 补成 5.0000 是常态")
        void trailingZerosIgnored() {
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("5.0000"), P, S));
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("12.5000000000"), P, S));
        }

        @Test
        @DisplayName("真的超过 4 位小数才算超精度")
        void realExtraDigits() {
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("0.1234"), P, S));
            assertEquals(DecimalFit.Verdict.OVERFLOW_SCALE,
                    DecimalFit.check(new BigDecimal("0.12345"), P, S));
        }

        @Test
        @DisplayName("小数位优先于整数位报：先改对哪个问题更靠近原因")
        void scaleReportedFirst() {
            assertEquals(DecimalFit.Verdict.OVERFLOW_SCALE,
                    DecimalFit.check(new BigDecimal("123456789.12345"), P, S));
        }
    }

    @Nested
    @DisplayName("不判的情形")
    class NotJudged {

        @Test
        @DisplayName("null 不算越界：空值不需要宽度")
        void nullOk() {
            assertEquals(DecimalFit.Verdict.OK, DecimalFit.check(null, P, S));
        }

        @Test
        @DisplayName("0 可存，且不会被尾随零逻辑判成超精度")
        void zero() {
            assertEquals(DecimalFit.Verdict.OK, DecimalFit.check(BigDecimal.ZERO, P, S));
            assertEquals(DecimalFit.Verdict.OK,
                    DecimalFit.check(new BigDecimal("0.0000"), P, S));
        }
    }

    @Nested
    @DisplayName("说明文本")
    class Describe {

        @Test
        @DisplayName("报文里带上列名、实际值与列宽上限，能直接定位")
        void carriesFacts() {
            String r = DecimalFit.describe("item_value", new BigDecimal("22222222222222222"),
                    P, S, DecimalFit.Verdict.OVERFLOW_RANGE, DecimalFit.KEEP_RAW);
            assertTrue(r.contains("item_value=22222222222222222"), r);
            assertTrue(r.contains("DECIMAL(12,4)"), r);
            assertTrue(r.contains("整数位最多 8 位"), r);
            assertTrue(r.contains("整批回滚"), r);
        }

        @Test
        @DisplayName("处置由调用方给：同一判据在不同表上的结局不同")
        void dispositionComesFromCaller() {
            // 修订层选隔离、不开文本回退（那张表没有 item_json_value）。
            // 若处置句写死在判据里，隔离的报文会告诉读者「原文在文本列」——
            // 而那一列根本不存在，照着找的人只会浪费时间。
            String isolated = DecimalFit.describe("item_value",
                    new BigDecimal("22222222222222222"), P, S,
                    DecimalFit.Verdict.OVERFLOW_RANGE, "整行隔离");
            assertTrue(isolated.contains("整行隔离"), isolated);
            assertFalse(isolated.contains("item_json_value"),
                    "隔离的报文不能提文本列: " + isolated);

            String kept = DecimalFit.describe("item_value",
                    new BigDecimal("22222222222222222"), P, S,
                    DecimalFit.Verdict.OVERFLOW_RANGE, DecimalFit.KEEP_RAW);
            assertTrue(kept.contains("item_json_value"), kept);
            assertFalse(kept.contains("整行隔离"), kept);
        }

        @Test
        @DisplayName("超长数字串截短显示：脏值可以有 300 多位，原样拼进日志会刷屏")
        void abbreviatesLongValues() {
            String huge = "9".repeat(320);
            String r = DecimalFit.describe("item_value", new BigDecimal(huge),
                    P, S, DecimalFit.Verdict.OVERFLOW_RANGE, DecimalFit.KEEP_RAW);
            assertTrue(r.length() < 400, "报文长度 " + r.length());
            assertTrue(r.contains("320 字符"), r);
            assertFalse(r.contains(huge), "不得把 320 位原样拼进去");
        }

        @Test
        @DisplayName("OK 不该生成说明（调用方据此判断有没有东西要记）")
        void okHasNoText() {
            assertEquals("", DecimalFit.describe("item_value", BigDecimal.ONE,
                    P, S, DecimalFit.Verdict.OK, DecimalFit.KEEP_RAW));
        }

        @Test
        @DisplayName("短值不截断：缩略是为了长串，不该动正常值")
        void shortValueKept() {
            assertEquals("12.5", DecimalFit.abbreviate("12.5"));
        }
    }
}
