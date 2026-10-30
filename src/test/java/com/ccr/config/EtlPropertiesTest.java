package com.ccr.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ETL 参数校验与窗口判定。
 * <p>
 * 重点在<b>跨零点窗口</b>：写错的时候任务会永远不跑，且日志里没有任何异常，
 * 是运维最难发现的一类配置事故。
 */
class EtlPropertiesTest {

    @Test
    @DisplayName("默认值符合方案：并发 1、夜间 01:00–06:00")
    void defaults() {
        EtlProperties p = new EtlProperties();

        assertEquals(1, p.getConcurrency());
        assertEquals(50_000, p.getBatchSize());
        assertTrue(p.validate().isEmpty(), "默认配置必须通过校验");
    }

    @Test
    @DisplayName("普通窗口 01:00–06:00：起点含、终点不含")
    void normalWindow() {
        EtlProperties.Window w = window("01:00", "06:00");

        assertTrue(w.contains(LocalTime.of(1, 0)), "起点应包含");
        assertTrue(w.contains(LocalTime.of(2, 30)));
        assertFalse(w.contains(LocalTime.of(6, 0)), "终点不应包含，否则与下一窗口重叠");
        assertFalse(w.contains(LocalTime.of(0, 59)));
        assertFalse(w.contains(LocalTime.of(7, 0)));
    }

    @Test
    @DisplayName("跨零点窗口 23:00–02:00：两侧都要命中")
    void windowAcrossMidnight() {
        EtlProperties.Window w = window("23:00", "02:00");

        assertTrue(w.contains(LocalTime.of(23, 30)), "零点前应命中");
        assertTrue(w.contains(LocalTime.of(0, 30)), "零点后应命中");
        assertFalse(w.contains(LocalTime.of(12, 0)));
        assertFalse(w.contains(LocalTime.of(22, 59)));
    }

    @Test
    @DisplayName("起止相同视为全天，避免配成 00:00–00:00 后彻底停摆")
    void equalStartEndMeansAllDay() {
        EtlProperties.Window w = window("00:00", "00:00");

        assertTrue(w.contains(LocalTime.of(3, 0)));
        assertTrue(w.contains(LocalTime.of(15, 0)));
    }

    @Test
    @DisplayName("并发不为 1 时拒绝——单容器下 ETL 会拖垮页面")
    void rejectsConcurrencyAboveOne() {
        EtlProperties p = new EtlProperties();
        p.setConcurrency(4);

        List<String> errors = p.validate();
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).contains("concurrency"), errors.get(0));
    }

    @Test
    @DisplayName("批大小为 0 时拒绝")
    void rejectsNonPositiveBatchSize() {
        EtlProperties p = new EtlProperties();
        p.setBatchSize(0);

        assertFalse(p.validate().isEmpty());
    }

    @Test
    @DisplayName("非法时刻写法被拦住，且报错点明是哪一项配置")
    void rejectsMalformedTime() {
        for (String bad : new String[]{"1点", "01-00", "1:00", ""}) {
            EtlProperties p = new EtlProperties();
            p.getWindow().setStart(bad);

            List<String> errors = p.validate();
            assertFalse(errors.isEmpty(), "应拒绝非法时刻: " + bad);
            assertTrue(errors.get(0).contains("etl.window.start"),
                    "报错应点明键名，实际: " + errors.get(0));
        }
    }

    private EtlProperties.Window window(String start, String end) {
        EtlProperties.Window w = new EtlProperties.Window();
        w.setStart(start);
        w.setEnd(end);
        return w;
    }
}
