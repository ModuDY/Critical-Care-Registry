package com.ccr.web.notify;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 通道保存时「缺字段保留原值」的断言。
 *
 * <p><b>这条为什么必须钉死</b>：接口原来对每个字段都写了默认值
 * （{@code coalesce(channelType,"SMS")}、{@code provider="HTTP"}、
 * {@code timeoutMs=5000}、{@code dryRun=true}、{@code enabled=true}）。
 * 一个只改 `endpoint` 的 PUT 会把 EMAIL 通道改写成 SMS + HTTP + 演练开 + 启用，
 * 而接口返回 {@code {ok:true}} —— 页面上只是「邮件通道的说明变成了短信的」，
 * 几天后才有人发现，且很难相信是那次改端点造成的。
 *
 * <p>反过来的错法同样要防：把「没传」和「传了空串」混为一谈。空串是用户
 * 要把这一项<strong>清掉</strong>，必须生效。
 */
class ChannelPatchTest {

    /** 库里 EMAIL 行的真实形态（种子值 + 现场改过的端点）。 */
    private static Map<String, Object> emailRow() {
        Map<String, Object> cur = new LinkedHashMap<>();
        cur.put("channel_type", "EMAIL");
        cur.put("provider", "SMTP");
        cur.put("endpoint", "smtps://mail.hospital.example:465");
        cur.put("http_method", null);
        cur.put("content_type", "text/plain;charset=utf-8");
        cur.put("envelope_template", null);
        cur.put("header_template", null);
        cur.put("body_template", null);
        cur.put("success_key", null);
        cur.put("credential", "hip****0000");
        cur.put("timeout_ms", 10000);
        cur.put("dry_run", "1");
        cur.put("enabled", "0");
        cur.put("remark", "院内 SMTP 中继");
        return cur;
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    @Test
    @DisplayName("只传 endpoint：通道类型/驱动/超时/演练/启用全部保留原值")
    void partialUpdateKeepsEverythingElse() {
        NotifyService.ChannelPatch p = NotifyService.mergeChannel(
                body("endpoint", "smtp://127.0.0.1:2525"), emailRow(), null);
        assertEquals("EMAIL", p.channelType(), "通道类型被覆写 = 页面按短信渲染邮件通道");
        assertEquals("SMTP", p.provider());
        assertEquals("smtp://127.0.0.1:2525", p.endpoint());
        assertEquals(10000, p.timeoutMs(), "超时被改回默认 5000 会让长邮件被提前掐断");
        assertEquals("1", p.dryRun(), "dry_run 被改成 0 = 悄悄开始真发");
        assertEquals("0", p.enabled(), "enabled 被改成 1 = 悄悄启用了没人确认过的通道");
        assertEquals("hip****0000", p.credential());
        assertEquals("院内 SMTP 中继", p.remark());
        assertEquals("text/plain;charset=utf-8", p.contentType());
    }

    @Test
    @DisplayName("显式传了的字段照常覆盖（含把 dry_run 关掉）")
    void explicitFieldsWin() {
        NotifyService.ChannelPatch p = NotifyService.mergeChannel(
                body("channelType", "email", "provider", "SMTP", "timeoutMs", 3000,
                        "dryRun", false, "enabled", true, "remark", "改过的备注"),
                emailRow(), null);
        assertEquals("EMAIL", p.channelType(), "小写入参要归一化成大写");
        assertEquals(3000, p.timeoutMs());
        assertEquals("0", p.dryRun());
        assertEquals("1", p.enabled());
        assertEquals("改过的备注", p.remark());
    }

    @Test
    @DisplayName("传空串是要清掉这一项，不能被当成没传")
    void emptyStringClears() {
        NotifyService.ChannelPatch p = NotifyService.mergeChannel(
                body("endpoint", "", "remark", ""), emailRow(), null);
        // 清空存成 '' 而不是 null：种子里 endpoint 就是 ''，两者都表示"没配"，
        // 但保持同一种形态，页面上才不会一会儿显示「未配置」一会儿显示 null。
        assertEquals("", p.endpoint(), "空串应清空，而不是回落到库里的旧端点");
        assertEquals("", p.remark());
    }

    @Test
    @DisplayName("凭证不传时保留库里的掩码；传了就用传的")
    void credentialHandling() {
        assertEquals("hip****0000",
                NotifyService.mergeChannel(body("endpoint", "smtp://x"), emailRow(), null).credential());
        assertEquals("new****abcd",
                NotifyService.mergeChannel(body("credential", "new****abcd"), emailRow(),
                        "new****abcd").credential());
    }

    @Test
    @DisplayName("报文模板不 trim：首尾空白属于原文，悄悄改掉最难查")
    void templatesAreNotTrimmed() {
        String tpl = "  <msgBody>\n  <mobile>#mobile#</mobile>\n</msgBody>\n";
        NotifyService.ChannelPatch p = NotifyService.mergeChannel(
                body("bodyTemplate", tpl, "endpoint", "  smtp://x  "), emailRow(), null);
        assertEquals(tpl, p.bodyTemplate());
        // 普通字段照常 trim：端点两边的空格不会有人想要
        assertEquals("smtp://x", p.endpoint());
    }

    @Test
    @DisplayName("库里 dry_run/enabled 为 null 时按假处理，不会因为 null 变成启用+真发")
    void nullFlagsAreFalse() {
        Map<String, Object> cur = emailRow();
        cur.put("dry_run", null);
        cur.put("enabled", null);
        NotifyService.ChannelPatch p = NotifyService.mergeChannel(body("endpoint", "smtp://x"), cur, null);
        assertEquals("0", p.dryRun());
        assertEquals("0", p.enabled());
        assertTrue(p.channelType().equals("EMAIL"));
    }
}
