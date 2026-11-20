package com.ccr.web.notify;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 短信渠道：按 030 预置的集成平台报文模板渲染一次，<b>默认只渲染不外发</b>。
 *
 * <p><b>为什么本版本不外发</b>：短信按条计费且直接触达患者/家属。在没有拿到
 * 院方网关地址、凭证与号码白名单之前，"自动真发"是不可接受的。030 已把
 * {@code job_notify_channel.dry_run} 默认设为 '1'，本类严格按它执行：
 * {@code dry_run='1'} → {@code DRY_RUN}（落库留痕，明细写清"未外发"）。
 *
 * <p><b>只有 dry_run='0' 却没有网关实现时，落 SKIPPED 而不是 SENT</b>——
 * 这一条是硬要求。假装"发出去了"是最坏的一种失败：用户以为对方收到了，
 * 对方根本没收到，而系统里查不到任何异常。宁可说"网关未接入"。
 *
 * <p><b>检查顺序不能反</b>：先看通道启用 → 再看有没有号码 → 最后才是演练判断。
 * 反过来的话，一个没配手机号的管理员会看到 {@code DRY_RUN:'演练未外发'}，
 * 而真相是"就算关了演练也发不出去"。这两种原因给运维的下一步动作完全不同。
 */
@Component
public class SmsChannelSender implements ChannelSender {

    private static final Logger log = LoggerFactory.getLogger(SmsChannelSender.class);

    static final String CODE = "SMS";

    private final DataSourceRegistry registry;
    private final String db;

    public SmsChannelSender(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    @Override
    public String channelCode() {
        return CODE;
    }

    @Override
    public Result send(Target target) {
        String mobile = target.mobile() == null ? "" : target.mobile().trim();
        try {
            List<Map<String, Object>> rows = new JdbcTemplate(registry.getResearch()).queryForList(
                    "SELECT enabled, dry_run, endpoint, body_template FROM " + db
                            + ".job_notify_channel WHERE channel_code = 'SMS' AND del_flag = '0'");
            if (rows.isEmpty()) {
                return Result.skipped("短信通道未登记（请确认 030_notify.sql 已执行）");
            }
            Map<String, Object> c = rows.get(0);
            if (!"1".equals(String.valueOf(c.get("enabled")))) {
                return Result.skipped("短信通道已停用");
            }
            if (mobile.isEmpty()) {
                // 硬要求：不能静默丢弃，也不能退化成站内信假装发出去了
                return Result.skipped("无手机号");
            }
            if (!"1".equals(String.valueOf(c.get("dry_run")))) {
                // dry_run 已关但本版本没有网关实现：绝不假报 SENT
                return Result.skipped("短信网关未接入：本版本只支持演练（dry_run=1），"
                        + "关闭演练也不会外发");
            }
            return Result.dryRun("演练未外发 → " + mask(mobile)
                    + "；模板已就绪（" + templateNote(c) + "）");
        } catch (Exception e) {
            log.warn("短信通道判断失败: {}", e.getMessage());
            return Result.failed("短信通道判断失败：" + e.getMessage());
        }
    }

    /** 手机号掩码：只留前三后四。明细会进列表页与导出，不该出现完整号码 */
    static String mask(String mobile) {
        if (mobile.length() <= 7) {
            return "***";
        }
        return mobile.substring(0, 3) + "****" + mobile.substring(mobile.length() - 4);
    }

    /** 模板就绪情况：让联调人员一眼看出"能不能发"取决于模板还是号码 */
    private static String templateNote(Map<String, Object> channel) {
        Map<String, String> probe = new LinkedHashMap<>();
        probe.put("mobile", "138****6688");
        probe.put("content", "probe");
        probe.put("operator", "system");
        probe.put("credential", "****");
        probe.put("visitorIp", "0.0.0.0");
        probe.put("time", "00-00 00:00");
        Object tpl = channel.get("body_template");
        if (tpl == null || String.valueOf(tpl).isBlank()) {
            return "msgBody 模板为空";
        }
        String rendered = NotifyService.render(String.valueOf(tpl), probe, true);
        return "msgBody " + rendered.length() + " 字符";
    }
}
