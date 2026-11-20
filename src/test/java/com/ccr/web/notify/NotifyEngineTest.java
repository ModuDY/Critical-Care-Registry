package com.ccr.web.notify;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 通知引擎里「不该依赖库」的那部分逻辑。
 *
 * <p><b>为什么只测纯函数</b>：{@link NotifyEngine#emit} 的整条链路要真库
 * （规则表、偏好表、消息表），那部分由现场 curl 断言覆盖（见交付说明）。
 * 而这里这三件事一旦写错，症状全是"看起来正常"：
 * <ul>
 *   <li>级别比较方向写反 → 用户把下限设成 URGENT，反而连 URGENT 都收不到；</li>
 *   <li>免打扰跨零点分支漏了 → 设了 22:00→07:00 却半夜照发；</li>
 *   <li>模板变量不铺开 → 正文里出现 {@code #datasetName#} 原文。</li>
 * </ul>
 * 三者都是纯函数，用固定输入直接断言比连库试快得多。
 */
class NotifyEngineTest {

    @Test
    @DisplayName("级别权重：INFO < WARN < URGENT，未知值按 INFO")
    void levelRank() {
        assertTrue(NotifyEngine.levelRank("INFO") < NotifyEngine.levelRank("WARN"));
        assertTrue(NotifyEngine.levelRank("WARN") < NotifyEngine.levelRank("URGENT"));
        assertEquals(NotifyEngine.levelRank("INFO"), NotifyEngine.levelRank("什么都不是"),
                "未知级别退化成 INFO —— 一条规则的笔误不该让整条事件线失效");
        assertEquals(NotifyEngine.levelRank("INFO"), NotifyEngine.levelRank(null));
        // 反方向断言：URGENT 不能"低于"下限判断里的 WARN
        assertFalse(NotifyEngine.levelRank("URGENT") < NotifyEngine.levelRank("WARN"));
    }

    @Test
    @DisplayName("免打扰：同日窗口 / 跨零点窗口 / 边界 / 未配置")
    void quietHours() {
        LocalDateTime at23 = LocalDateTime.of(2026, 11, 20, 23, 30);
        LocalDateTime at2 = LocalDateTime.of(2026, 11, 21, 2, 0);
        LocalDateTime at12 = LocalDateTime.of(2026, 11, 20, 12, 0);

        // 跨零点：22:00 → 07:00（最常见的一种配置）
        assertTrue(NotifyPrefService.inQuietHours("22:00", "07:00", at23), "23:30 应在窗口内");
        assertTrue(NotifyPrefService.inQuietHours("22:00", "07:00", at2), "02:00 应在窗口内");
        assertFalse(NotifyPrefService.inQuietHours("22:00", "07:00", at12), "12:00 不在窗口内");

        // 同日窗口：12:00 → 14:00
        assertTrue(NotifyPrefService.inQuietHours("12:00", "14:00", at12));
        assertFalse(NotifyPrefService.inQuietHours("12:00", "14:00", at23));

        // 边界：左闭右开
        assertTrue(NotifyPrefService.inQuietHours("12:00", "14:00",
                LocalDateTime.of(2026, 11, 20, 12, 0)));
        assertFalse(NotifyPrefService.inQuietHours("12:00", "14:00",
                LocalDateTime.of(2026, 11, 20, 14, 0)));

        // 未配置 / 坏数据：一律不静音（宁可多发一条，也不能让一条坏数据把通知全静音）
        assertFalse(NotifyPrefService.inQuietHours(null, null, at23));
        assertFalse(NotifyPrefService.inQuietHours("22:00", "", at23));
        assertFalse(NotifyPrefService.inQuietHours("9:5", "07:00", at23));
        assertFalse(NotifyPrefService.inQuietHours("22:00", "22:00", at23),
                "开始=结束等于全天静音，按不静音处理");
    }

    @Test
    @DisplayName("偏好默认：无记录 = 全开 + INFO；SITE 恒开")
    void prefDefaults() {
        NotifyPrefService.Pref def = NotifyPrefService.Pref.defaults("admin");
        assertTrue(def.smsEnabled());
        assertTrue(def.emailEnabled());
        assertEquals("INFO", def.minLevel());
        assertTrue(def.channelEnabled("SITE"), "站内是留痕底线，永不受偏好影响");
        assertTrue(def.channelEnabled("SMS"));
        assertTrue(def.channelEnabled("EMAIL"));

        NotifyPrefService.Pref off = new NotifyPrefService.Pref(
                "u", false, true, "WARN", "22:00", "07:00");
        assertFalse(off.channelEnabled("SMS"), "关掉短信渠道");
        assertTrue(off.channelEnabled("SITE"), "站内不受影响");
        assertTrue(off.channelEnabled("EMAIL"));
    }

    @Test
    @DisplayName("模板变量：ctx 标量直接可用、#time# 由引擎补、vars 覆盖同名键")
    void buildVars() {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("bizCode", "DS-001");
        ctx.put("projectCode", "P-001");
        ctx.put("actor", "admin");
        ctx.put("ignored", null);
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("rowCount", 6623);
        nested.put("bizCode", "覆盖后的值");
        ctx.put("vars", nested);

        Map<String, String> vars = NotifyEngine.buildVars(ctx);
        assertEquals("P-001", vars.get("projectCode"));
        assertEquals("6623", vars.get("rowCount"));
        assertEquals("覆盖后的值", vars.get("bizCode"), "vars 里的同名键优先");
        assertTrue(vars.containsKey("time"), "#time# 由引擎补，调用方不必传");
        assertFalse(vars.containsKey("ignored"), "null 值不铺进变量表，模板里保留占位符便于发现拼错");
    }

    @Test
    @DisplayName("短信手机号必须掩码——明细会进列表与导出")
    void maskMobile() {
        assertEquals("138****6688", SmsChannelSender.mask("13812346688"));
        assertEquals("***", SmsChannelSender.mask("1234567"));
    }
}
