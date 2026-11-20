package com.ccr.web.notify;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 站内渠道：把消息写进 {@code job_notify_message} 就是"投递成功"。
 *
 * <p><b>为什么站内不在这里写库、而是返回 SENT 由引擎统一落库</b>：
 * 引擎要为每个（收件人×渠道）落一行，且这些行共用同一条业务上下文
 * （biz_type/biz_code/level/need_ack）。若站内渠道自己再 INSERT 一次，
 * 同一次触发会有两套不同的落库逻辑，而"哪一行是站内信"就要靠 channel 猜。
 * 站内渠道的职责只有一句：<b>确认站内通道当前是启用的</b>。
 *
 * <p><b>为什么还要查通道表</b>：030 种了 {@code SITE} 通道行，管理员可以把它停用。
 * 停用后仍照常写库，等于"界面上关了、实际上没关"——这类不一致在验收时
 * 表现为"我明明停用了，怎么还有消息"，比直接报错更难解释。
 */
@Component
public class SiteChannelSender implements ChannelSender {

    private static final Logger log = LoggerFactory.getLogger(SiteChannelSender.class);

    static final String CODE = "SITE";

    private final DataSourceRegistry registry;
    private final String db;

    public SiteChannelSender(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    @Override
    public String channelCode() {
        return CODE;
    }

    @Override
    public Result send(Target target) {
        try {
            List<Map<String, Object>> rows = new JdbcTemplate(registry.getResearch()).queryForList(
                    "SELECT enabled FROM " + db + ".job_notify_channel"
                            + " WHERE channel_code = 'SITE' AND del_flag = '0'");
            if (rows.isEmpty()) {
                // 通道表没种 SITE 行（脚本未跑或被人删了）：站内信是留痕底线，
                // 这种情况仍应写库，但要把"配置缺失"写在明细里，便于事后核对
                return Result.sent("站内直投（通道表无 SITE 行，按默认启用处理）");
            }
            if (!"1".equals(String.valueOf(rows.get(0).get("enabled")))) {
                return Result.skipped("站内通道已停用");
            }
            return Result.sent("站内直投");
        } catch (Exception e) {
            // 通道表读不到不该阻断站内信：本站内信写的是同一张库里的另一张表，
            // 读配置失败多半是权限/表结构问题，此时"少一条配置校验"比"丢一条通知"轻
            log.warn("读取站内通道配置失败（按启用处理）: {}", e.getMessage());
            return Result.sent("站内直投（通道配置不可读：" + e.getMessage() + "）");
        }
    }
}
