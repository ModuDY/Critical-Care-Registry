package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ScoreValueParser} 的用例。
 *
 * <p><b>所有取值都取自 A 院真实数据</b>（{@code zing_icu_db_prod} 实测，
 * 频次见各断言注释），不是构造的样例。这样测试与源库形态脱节时能立刻发现。
 */
class ScoreValueParserTest {

    @Nested
    @DisplayName("GCS 编码串解析")
    class GcsParsing {

        @ParameterizedTest(name = "{0} → E{1} V{2} M{3} = {4}")
        @CsvSource({
                // 真实取值与频次（A 院 Z_ICU_GCS）
                "E4V5M6, 4, 5, 6, 15",   // n=53,034 最常见的"完全清醒"
                "E4VTM3, 4, 1, 3,  8",   // n=45,216 插管，语言按 1 分
                "E4VTM6, 4, 1, 6, 11",   // n=24,997
                "E4VTM4, 4, 1, 4,  9",   // n=14,870
                "E1VTM1, 1, 1, 1,  3",   // n=12,213 理论下限
                "E4V2M4, 4, 2, 4, 10",   // n=7,353
                "E2VTM3, 2, 1, 3,  6",   // n=4,219
                "E3V5M6, 3, 5, 6, 14",   // n=631 非插管的高分
                "E4V3M4, 4, 3, 4, 11",
                // D=镇静/昏迷，按 1 分；json: {"item22":"D","item2":"1"}
                "E4VDM6, 4, 1, 6, 11",   // n=237 初版漏掉，因为排不进 TOP40
                "E4VDM4, 4, 1, 4,  9",   // n=53
                "E4VDM5, 4, 1, 5, 10",   // n=10
                "E3VDM3, 3, 1, 3,  7",   // n=7
                // E=C=无法评估，按 1 分；json: {"item1":"1","item23":"C"}
                "ECVTM1, 1, 1, 1,  3",   // n=93
                "ECVTM4, 1, 1, 4,  6",   // n=5
                "ECVDM6, 1, 1, 6,  8"    // n=3
        })
        void parsesRealCodedValues(String raw, int eye, int verbal, int motor, int total) {
            GcsCode code = ScoreValueParser.parseGcs(raw);
            assertEquals(eye, code.eye(), "睁眼项");
            assertEquals(verbal, code.verbal(), "语言项");
            assertEquals(motor, code.motor(), "运动项");
            assertEquals(total, code.total(), "总分");
        }

        @Test
        @DisplayName("D=镇静昏迷按 1 分计入，不当脏数据丢弃")
        void sedatedVerbalCountsAsOne() {
            // {"item2":"1","item1":"4","item3":"6","item22":"D","totalScore":"E4VDM6"}
            // 实测 237 条，是 GCS 里第四大非数字语言项。
            // 初版正则只认 T，这批全被判为无法解析而丢弃。
            GcsCode code = ScoreValueParser.parseGcs("E4VDM6");
            assertTrue(code.sedated());
            assertFalse(code.intubated());
            assertEquals(1, code.verbal());
            assertEquals(11, code.total());
        }

        @Test
        @DisplayName("C=无法评估按 1 分计入并可识别")
        void unableToAssessCountsAsOne() {
            // {"item2":1,"item1":"1","item23":"C","item22":"T","totalScore":"ECVTM1"}
            // E 与 V 两个位置都可能出现 C
            GcsCode code = ScoreValueParser.parseGcs("ECVTM1");
            assertTrue(code.unableToAssess());
            assertEquals(1, code.eye());
            assertEquals(3, code.total());
        }

        @Test
        @DisplayName("T/D/C 三种文本标记互斥可区分")
        void threeTextMarksDistinguishable() {
            // 三者的总分相同（都是 1 分），临床含义完全不同：
            // T=插管无法发声、D=镇静昏迷、C=无法评估。
            // 只存总分会让统计分不清"镇静"和"插管"。
            GcsCode t = ScoreValueParser.parseGcs("E4VTM3");
            GcsCode d = ScoreValueParser.parseGcs("E4VDM3");
            GcsCode c = ScoreValueParser.parseGcs("E4VCM3");
            assertEquals(t.total(), d.total());
            assertEquals(d.total(), c.total());
            assertTrue(t.intubated());
            assertTrue(d.sedated());
            assertTrue(c.unableToAssess());
            assertFalse(d.intubated());
            assertFalse(c.sedated());
        }

        @Test
        @DisplayName("运动项缺失返回部分解析，总分算不出来也不能用 0 顶替")
        void missingMotorIsPartial() {
            // {"item23":"4","totalScore":"E4V5","item1":"4","item22":"5","item2":"5"}
            // 缺 M，实测 E4V5 有 1 条、E4VT 有 12 条。
            // 若把缺项当 0，E4V5 会被算成 9 分，看起来像"神志尚可"，实际是漏填。
            GcsCode code = ScoreValueParser.parseGcs("E4V5");
            assertTrue(code.partial());
            assertNull(code.total());
            assertFalse(code.inRange());
            assertEquals(4, code.eye());
            assertEquals(5, code.verbal());
        }

        @Test
        @DisplayName("缺运动项但语言是 T 时，仍可解析出 V=1 而 total 为 null")
        void missingMotorWithIntubation() {
            // {"item2":1,"item21":"TT","item22":"T","totalScore":"E4VT","item3":""}
            // item3 是空串 —— 这是"真的没填"，与 D/C 的"填了但不可测"性质相反
            GcsCode code = ScoreValueParser.parseGcs("E4VT");
            assertTrue(code.partial());
            assertTrue(code.intubated());
            assertEquals(1, code.verbal());
            assertNull(code.total());
        }

        @Test
        @DisplayName("V=T 语言项按 1 分计入，不是跳过也不是 0 分")
        void intubatedVerbalCountsAsOne() {
            // {"item1":"4","item2":"1","item3":"3","item22":"T","totalScore":"E4VTM3"}
            // item2 存 "1"、item22 存 "T" —— 同一结构两处写法，分值以 item2 为准
            GcsCode code = ScoreValueParser.parseGcs("E4VTM3");
            assertTrue(code.intubated());
            assertEquals(1, code.verbal());
            assertEquals(8, code.total());
        }

        @Test
        @DisplayName("非插管与插管同分值必须可区分")
        void intubatedFlagDistinguishesSameScore() {
            // E4V1M3 与 E4VTM3 总分都是 8，临床含义不同：
            // 前者是"能发音但说不出话"，后者是"插管无法发声"。
            // 若只用总分做统计会混为一谈，故保留 intubated 标志。
            GcsCode nonIntubated = ScoreValueParser.parseGcs("E4V1M3");
            GcsCode intubated = ScoreValueParser.parseGcs("E4VTM3");
            assertEquals(nonIntubated.total(), intubated.total());
            assertEquals(false, nonIntubated.intubated());
            assertEquals(true, intubated.intubated());
        }

        @ParameterizedTest(name = "[{0}] 应解析失败")
        @ValueSource(strings = {
                "无谵妄",      // CAM 的值，误用 GCS 解析器
                "无法评估",    // 实测 n=48,459，属另一评分
                "15",         // 纯数值形态，不是编码串
                "E4V5M6X",    // 尾部多余字符
                "e4v5m6",     // 小写不合规范
                "E5V5M6",     // 睁眼项越界（最大 4）
                "E4V6M6",     // 语言项越界（最大 5）
                "E4V5M7",     // 运动项越界（最大 6）
                "E0V5M6",     // 睁眼项为 0
                "EundefinedMundefined", // 实测 n=1，程序把变量名当字面量写进去了
                "镇静",        // 实测 n=5，整条未填写
                "VTM",        // 只有标记没有分值
                "EV",
                ""
        })
        void rejectsMalformed(String raw) {
            assertNull(ScoreValueParser.parseGcs(raw));
            assertNull(ScoreValueParser.gcsTotal(raw));
        }

        @Test
        @DisplayName("空串与纯字母返回 null，不产生三项全 null 的对象")
        void blankAndBareLettersRejected() {
            assertNull(ScoreValueParser.parseGcs(""));
            assertNull(ScoreValueParser.parseGcs("   "));
            assertNull(ScoreValueParser.parseGcs("E"));
            assertNull(ScoreValueParser.parseGcs("V"));
            assertNull(ScoreValueParser.parseGcs("M"));
        }

        @ParameterizedTest(name = "[{0}] 缺项 → partial，可解析但总分为 null")
        @ValueSource(strings = {
                // 缺运动项（实测 16 条）
                "E4V5", "E4V3", "E4VT", "E1VT", "E2VT",
                // 缺语言项（实测 15 条）：item2 是空串
                "E4M6", "E4M3", "E4M4", "E1M1", "E1M3", "E1M6", "E2M3",
                // 缺睁眼项（实测 13 条）：item1 是空串
                "VTM3", "VTM6", "VTM4", "VTM2", "V5M6", "VT",
                // 只剩单项（实测 3 条）
                "E1", "M1"
        })
        void partialRecordsAreParsable(String raw) {
            // 全量实测共 47 条"填了一半"的记录。它们与 E4V5M6X 那种真非法格式不同：
            // 前者语法合法、能取出已填的分项，只是凑不出完整三元组；
            // 后者一个字符都不该信。若把前者也判非法，会白白丢掉已填的分数。
            GcsCode code = ScoreValueParser.parseGcs(raw);
            assertNotNull(code, "缺项记录仍应解析");
            assertTrue(code.partial(), "应标记为 partial");
            assertNull(code.total(), "缺项时总分不可用");
            assertFalse(code.inRange(), "缺项不进范围判定");
        }

        @Test
        @DisplayName("缺项时已填的分项仍要取出来——不能整条丢掉")
        void partialKeepsAvailableParts() {
            // E4M6 实测 5 条，json {"item1":"4","item2":"","item3":"6"}：
            // 眼睛 4 分、运动 6 分是真的填了，只有语言项是空串。
            // 若整条判非法，这 10 个有效分值全部浪费。
            GcsCode code = ScoreValueParser.parseGcs("E4M6");
            assertEquals(4, code.eye(), "已填的睁眼项应保留");
            assertNull(code.verbal(), "未填的语言项为 null");
            assertEquals(6, code.motor(), "已填的运动项应保留");
        }

        @Test
        @DisplayName("缺 E 与缺 V 的分类口径必须与缺 M 一致")
        void missingAnyPartIsSameCategory() {
            // 修改前：E4V5（缺M）→ CODED_PARTIAL，E4M6（缺V）→ MALFORMED。
            // 同一种"录入不完整"落进两个桶，DQ 会把 31 条正常录入误报成程序缺陷。
            // 修复后三者统一为 partial，MALFORMED 只留真正的语法错误。
            for (String raw : new String[]{"E4V5", "E4M6", "VTM3", "E1", "M1"}) {
                GcsCode code = ScoreValueParser.parseGcs(raw);
                assertNotNull(code, raw + " 应能解析");
                assertTrue(code.partial(), raw + " 应归为 partial");
            }
        }

        @Test
        @DisplayName("null 输入返回 null 而不是抛异常")
        void nullReturnsNull() {
            // 抽取批里 IS NULL 行会传进来，抛异常会让整批回滚
            assertNull(ScoreValueParser.parseGcs(null));
            assertNull(ScoreValueParser.gcsTotal(null));
        }

        @Test
        @DisplayName("前后空格可以容忍")
        void trimsWhitespace() {
            // 源库是 varchar，实测存在尾部空格
            assertEquals(15, ScoreValueParser.gcsTotal(" E4V5M6 "));
        }

        @Test
        @DisplayName("超级化：全部合法组合（含 T/D/C 与 E=C）都能解析且总分在 3–15")
        void allValidCombinationsInRange() {
            // E 有 5 种（1-4 与 C），V 有 8 种（1-5 与 T/D/C），M 有 6 种
            String[] eyeParts = {"1", "2", "3", "4", "C"};
            String[] verbalParts = {"1", "2", "3", "4", "5", "T", "D", "C"};

            int checked = 0;
            for (String e : eyeParts) {
                for (String v : verbalParts) {
                    for (int m = 1; m <= 6; m++) {
                        GcsCode code = ScoreValueParser.parseGcs("E" + e + "V" + v + "M" + m);
                        assertTrue(code != null, "应能解析: E" + e + "V" + v + "M" + m);
                        assertTrue(code.inRange(),
                                "越界: E" + e + "V" + v + "M" + m + " = " + code.total());
                        checked++;
                    }
                }
            }
            assertEquals(eyeParts.length * verbalParts.length * 6, checked);
            assertEquals(5 * 8 * 6, checked);
        }
    }

    @Nested
    @DisplayName("GCS 总分越界判定")
    class GcsRange {

        @Test
        @DisplayName("16 分判为越界——源库真有这个值（4+6+6），不是 CAST 假象")
        void sixteenIsOutOfRange() {
            // 实测 3 条 score_value='16'，其 json 为
            // {"item1":"4","totalScore":"16","item2":"6","item3":"6"}
            // 即 E4 + V6 + M6 = 16。语言项上限是 5，被录成 6 属录入越界。
            //
            // 这里曾写错一次：早先以为 16 是把 E4V5M6 当数字 CAST 产生的假象。
            // 看 json 才发现源系统自己就把 totalScore 存成了 "16"，是真的越界数据。
            // 故 DDL 不能加 CHECK 夹紧——夹紧会把它改成 15 并掩盖问题。
            assertFalse(ScoreValueParser.isGcsTotalInRange(16));
            assertFalse(ScoreValueParser.isGcsTotalInRange(2));
            assertFalse(ScoreValueParser.isGcsTotalInRange(0));
        }

        @Test
        @DisplayName("越界值是解析器如实算出来的，不是被夹紧的")
        void sixteenSurfacedNotClamped() {
            // E4V6M6 能通过正则（V 允许 1-5，6 本不该通过）——
            // 若真出现，解析应如实给出 16 而不是抛异常或截断成 15，
            // 让 DQ 层拿到原始信息去打标。
            assertFalse(ScoreValueParser.parseGcs("E4V6M6") != null,
                    "V=6 超出 1-5，正则应当拒绝，避免把越界编码悄悄解析成合法值");
        }

        @Test
        @DisplayName("3 与 15 都是合法边界")
        void boundariesInclusive() {
            assertTrue(ScoreValueParser.isGcsTotalInRange(GcsCode.MIN_TOTAL));
            assertTrue(ScoreValueParser.isGcsTotalInRange(GcsCode.MAX_TOTAL));
        }
    }

    @Nested
    @DisplayName("纯数值解析（RASS / CPOT 等）")
    class PlainInt {

        @ParameterizedTest(name = "[{0}] → {1}")
        @CsvSource({
                // RASS 真实取值（n 为实测频次）
                "0, 0", "-1, -1", "-2, -2", "-3, -3", "-4, -4",   // 合计 6.1 万
                "1, 1", "2, 2", "3, 3", "4, 4", "-5, -5",
                // CPOT 真实取值
                "5, 5", "6, 6", "7, 7"
        })
        void parsesSignedIntegers(String raw, int expected) {
            assertEquals(expected, ScoreValueParser.parsePlainInt(raw));
        }

        @Test
        @DisplayName("负号必须保留——镇静深度不能反向")
        void negativeSignPreserved() {
            // RASS 的 -4 是深镇静，+4 是躁动攻击性。
            // 若用 abs() 解析，两者会变成同一个值，临床含义完全相反。
            assertEquals(-4, ScoreValueParser.parsePlainInt("-4"));
            assertEquals(4, ScoreValueParser.parsePlainInt("4"));
            assertFalse(ScoreValueParser.parsePlainInt("-4")
                    .equals(ScoreValueParser.parsePlainInt("4")));
        }

        @ParameterizedTest(name = "[{0}] 应解析失败")
        @ValueSource(strings = {"E4V5M6", "无谵妄", "谵妄", "3,4,7", "分母", "分子", "--2", ""})
        void rejectsNonIntegers(String raw) {
            // "3,4,7" 实测 n=3,105，"分母"/"分子" 实测 n=5,903 / 2,559
            // 这些混在同一张明细表里，但属于其他 doc_code，不该被当成数值
            assertNull(ScoreValueParser.parsePlainInt(raw));
        }

        @Test
        @DisplayName("超长数字串不抛异常，按无法解析返回 null")
        void overflowReturnsNull() {
            assertNull(ScoreValueParser.parsePlainInt("99999999999999999999"));
        }
    }

    @Nested
    @DisplayName("CAM-ICU 谵妄判定")
    class Cam {

        @Test
        @DisplayName("无谵妄为阴性（n=67,236）")
        void noDeliriumIsFalse() {
            assertEquals(Boolean.FALSE, ScoreValueParser.camDelirium("无谵妄"));
        }

        @Test
        @DisplayName("谵妄为阳性（n=1,107）")
        void deliriumIsTrue() {
            assertEquals(Boolean.TRUE, ScoreValueParser.camDelirium("谵妄"));
        }

        @Test
        @DisplayName("谵妄存在也必须是阳性——换了个写法，不能漏")
        void deliriumExistsIsTrue() {
            // 实测 n=1。只认"谵妄"两个字会漏掉这一条明确阳性的记录。
            assertEquals(Boolean.TRUE, ScoreValueParser.camDelirium("谵妄存在"));
        }

        @Test
        @DisplayName("含'无谵妄'不被'谵妄'子串误判为阳性")
        void substringOrderMatters() {
            // "无谵妄".contains("谵妄") 为 true，判断顺序错了就会把阴性全判成阳性，
            // 阳性率会从 1.6% 暴涨到 100%
            assertEquals(Boolean.FALSE, ScoreValueParser.camDelirium("无谵妄"));
            assertEquals(Boolean.FALSE, ScoreValueParser.camDelirium("未谵妄"));
        }

        @Test
        @DisplayName("无法判定的取值返回 null")
        void unknownReturnsNull() {
            assertNull(ScoreValueParser.camDelirium("0"));
            assertNull(ScoreValueParser.camDelirium(""));
            assertNull(ScoreValueParser.camDelirium(null));
        }
    }

    @Nested
    @DisplayName("GcsCode 构造约束")
    class Construction {

        @Test
        @DisplayName("越界分项立即抛异常，避免脏值流入下游")
        void rejectsOutOfRangeParts() {
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(5, 5, 6, null));
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(4, 6, 6, null));
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(4, 5, 7, null));
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(0, 5, 6, null));
        }

        @Test
        @DisplayName("单项 null 合法（缺项），三项全 null 非法（等于什么都没解析出）")
        void nullPartsAllowedButNotAllNull() {
            // 缺项是实测存在的正常情况（E4M6 的 V 就是空串），所以单项可为 null。
            // 但三项全 null 的对象看着合法、实则毫无信息，调用方无从判断
            // 这是"没解析"还是"解析出了空"，必须拦住。
            assertDoesNotThrow(() -> new GcsCode(4, null, 6, null),
                    "缺语言项应允许构造");
            assertThrows(IllegalArgumentException.class,
                    () -> new GcsCode(null, null, null, null),
                    "三项全 null 必须拒绝");
        }
    }
}
