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
    @DisplayName("无法解析的值必须抛异常，不能静默当作 0")
    void unparsableValueThrows() {
        // 静默当作 0 会让水位线归零 → 下次从表头重搬全部数据。
        // 这个错误在日志里看起来和"正常运行"一样，只能靠抛异常暴露。
        assertThrows(SQLException.class,
                () -> EtlWatermark.compare(EtlWatermark.TYPE_ID, "abc", "100"));
        assertThrows(SQLException.class,
                () -> EtlWatermark.compare(EtlWatermark.TYPE_TIME, "not-a-date", "2026-01-01"));
    }

    @Test
    @DisplayName("空库名必须拒绝——拼 SQL 时会变成 .job_etl_watermark")
    void blankDbRejected() {
        assertThrows(IllegalArgumentException.class, () -> new EtlWatermark(""));
        assertThrows(IllegalArgumentException.class, () -> new EtlWatermark(null));
    }
}
