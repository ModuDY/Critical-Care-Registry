package com.ccr.etl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 表级水位线（增量抽取的起点）的契约。
 *
 * <p><b>为什么需要这个测试：</b>增量抽取一旦出错，不会报错，只会<b>慢慢少数据</b>。
 * 水位线推得太快→中间的行被永久跳过；推得太慢→反复重搬。
 * 两种错误都很安静，只能靠单元测试钉住边界判断。
 */
class EtlWatermarkTest {

    @Test
    @DisplayName("id 类型按【数值】比较，不能按字符串——'9' > '10' 为真但 9 < 10")
    void idComparedNumerically() throws Exception {
        // 这是最容易写错的一处：字符串比较会让 '9' 被认为大于 '10'，
        // 于是水位线从 9 退回 10 时不会前进，或从 10 跳到 9 时误判为"前进"。
        assertEquals(-1, EtlWatermark.compare(EtlWatermark.TYPE_ID, "9", "10"),
                "9 必须小于 10（按数值），字符串比较会得出相反结论");
        assertEquals(1, EtlWatermark.compare(EtlWatermark.TYPE_ID, "10", "9"));
        assertEquals(0, EtlWatermark.compare(EtlWatermark.TYPE_ID, " 10 ", "10"),
                "两侧空白应被忽略");
        // 大数（BIGINT 级 id）不能溢出
        assertEquals(1, EtlWatermark.compare(EtlWatermark.TYPE_ID,
                "2118197996038979585", "1849028068067295234"));
    }

    @Test
    @DisplayName("check_time 类型按【时间】比较，不能按字符串")
    void timeComparedChronologically() throws Exception {
        // 典型陷阱：'2026-11-5 9:00' 与 '2026-11-05 09:00:00'
        // 字典序上前者更大（因为 '5' > '0'），但时间上它们有先后。
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_TIME,
                "2026-11-05 09:00:00", "2026-11-05 10:00:00") < 0);
        assertEquals(0, EtlWatermark.compare(EtlWatermark.TYPE_TIME,
                "2026-11-05 09:00:00", "2026-11-05 09:00"), "秒级省略应等价");
        assertEquals(0, EtlWatermark.compare(EtlWatermark.TYPE_TIME,
                "2026-11-05 09:00:00", "2026-11-5 9:00"),
                "不补零的写法必须与标准写法等价，否则驱动返回的格式差异会造成误判");
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_TIME,
                "2026-11-05 09:00:00", "2026-11-06 00:00:00") < 0,
                "跨天必须正确");
        // 日期相差一位不能按字典序（'2026-11-5' vs '2026-11-05' 的月份日补零）
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_TIME,
                "2026-1-5 09:00:00", "2026-10-05 09:00:00") < 0,
                "1 月必须早于 10 月，字典序会得出相反结论");
    }

    @Test
    @DisplayName("带毫秒的时间戳必须能解析——JDBC 常见返回形态")
    void timestampWithFractionParsed() throws Exception {
        assertEquals(0, EtlWatermark.compare(EtlWatermark.TYPE_TIME,
                "2026-11-05 09:00:00.0", "2026-11-05 09:00:00"));
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_TIME,
                "2026-11-05 09:00:00.500", "2026-11-05 09:00:01") < 0);
    }

    @Test
    @DisplayName("无法解析的【时间】必须抛异常；id 的非数值游标不再抛——它要退回字符串比较")
    void unparsableValueThrows() throws Exception {
        // 时间类型必须抛：静默当作 0 会让水位线归零 → 下次从表头重搬全部数据。
        // 这个错误在日志里看起来和"正常运行"一样，只能靠抛异常暴露。
        assertThrows(SQLException.class,
                () -> EtlWatermark.compare(EtlWatermark.TYPE_TIME, "not-a-date", "2026-01-01"));
        // 【决策反转，理由见 EtlWatermark.compare 的注释】
        // id 类型遇到非数值不再抛异常：stg_diagnosis / stg_advice_execute 的源主键
        // 是 varchar(32) 的 UUID，无条件 Long.parseLong 会让它们的
        // 「水位线推进失败」每轮必现，于是每天从 0 重搬全表 69,973 行。
        // 那是比「翻页边界略偏」严重得多的失效形态，故改为与 SQL 侧一致的字符串比较。
        assertDoesNotThrow(() -> EtlWatermark.compare(EtlWatermark.TYPE_ID, "abc", "100"),
                "非数值 id 游标不得再抛异常，否则 UUID 主键的表水位线永远推不动");
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID, "abc", "100") > 0,
                "'abc' 与 '100' 按字典序比（'a' > '1'）");
        // 空值仍然拒绝：null 进 String.compareTo 会 NPE，进 Long 解析会抛非 SQL 异常
        assertThrows(SQLException.class,
                () -> EtlWatermark.compare(EtlWatermark.TYPE_ID, null, "100"));
    }

    @Test
    @DisplayName("UUID 主键的 id 游标按【字典序】比较——与抽取侧 SQL 的 varchar 比较口径一致")
    void uuidIdComparedLexicographically() throws Exception {
        // 真实现场：stg_diagnosis 全量抽取结束后 WARN
        //   SQLException: 水位线值无法按 id 解析：ffffdf5f9d7d4164b2d3f127e829136d / 0
        // 抽取侧 SQL 是 WHERE id > 'ffff...' ORDER BY id，数据库对 varchar 列
        // 做的是字符串比较；Java 侧若坚持数值解析，两边口径就不一致。
        // 十六进制 UUID 定长，字典序与 SQL 的比较结果一致。
        String min = "0000a1b2c3d4e5f60718293a4b5c6d7e";
        String mid = "8f14e45fceea167a5a36dedd4bea2543";
        String max = "ffffdf5f9d7d4164b2d3f127e829136d";

        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID, min, mid) < 0);
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID, mid, max) < 0);
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID, min, max) < 0);
        assertEquals(0, EtlWatermark.compare(EtlWatermark.TYPE_ID, max, max));
        assertEquals(0, EtlWatermark.compare(EtlWatermark.TYPE_ID, " " + max + " ", max),
                "空白仍应被忽略");
        // 只差最后一位的字典序：'d' < 'e'
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID,
                "ffffdf5f9d7d4164b2d3f127e829136d", "ffffdf5f9d7d4164b2d3f127e829136e") < 0,
                "同一前缀下末位大小必须判得出，否则水位线永远判为「未前进」");
        // 反向也必须能比（advance 判断的是「不高于现值就跳过」）
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID, max, min) > 0);
    }

    @Test
    @DisplayName("一边数值一边 UUID 不抛异常、退回字符串比较——抛异常会让通道永久卡在旧起点")
    void mixedNumericAndUuidFallsBackToText() throws Exception {
        // 抛异常的真实代价在 advance()：比较处失败 → 数据已落库但水位线不动
        // → 下一轮从旧起点重搬全表，而日志里只有一行 WARN。
        assertDoesNotThrow(() -> EtlWatermark.compare(EtlWatermark.TYPE_ID, "100", "abc"));
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID, "100", "abc") < 0,
                "'1' < 'a'，按字典序 100 在前");
        assertTrue(EtlWatermark.compare(EtlWatermark.TYPE_ID, "abc", "100") > 0);
    }

    @Test
    @DisplayName("空库名必须拒绝——拼 SQL 时会变成 .job_etl_watermark")
    void blankDbRejected() {
        assertThrows(IllegalArgumentException.class, () -> new EtlWatermark(""));
        assertThrows(IllegalArgumentException.class, () -> new EtlWatermark(null));
    }
}
