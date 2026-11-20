package com.ccr.web.notify;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 邮件渠道：真发（默认演练）。
 *
 * <p><b>【与短信渠道的关键差别】</b>短信走的是医院集成平台的 HTTP 网关，
 * 本版没有网关实现，所以 {@code dry_run=0} 时只能落 {@code SKIPPED:'网关未接入'}。
 * 邮件不一样：SMTP 是一个自包含的协议，JDK 的 {@link java.net.Socket} 就能跑完
 * 一轮会话，<b>不需要任何额外依赖</b>。所以本渠道在 {@code dry_run=0} 时是真的发，
 * 而不是假装发。
 *
 * <p><b>【默认仍是演练】</b>{@code job_notify_channel} 里 EMAIL 那一行种的是
 * {@code dry_run='1', enabled='0'} —— 默认连通道都是停用的。理由：
 * 邮件会把内容发到院外（或院内邮件域之外的地址），而收件地址来自
 * {@code job_sys_user.email}，那个字段没人核对过。先停用、再演练、
 * 确认收件人名单之后才真发，这个顺序不能省。
 *
 * <p><b>【凭证不入库】</b>{@code credential} 列存的是掩码（如 {@code hip****9f2a}），
 * 030 的列注释已经写明「真实值走部署目录 config/ 外挂文件，不入库 ——
 * 库会备份、会被导出」。SMTP 的账号口令按同一规矩办，从配置读：
 * <pre>
 *   notify:
 *     email:
 *       username: ccr-notify        # 空 = 不发 AUTH（按来源 IP 放行的中继）
 *       password: ****
 *       from: ccr-noreply@hospital.example
 *       helo: ccr-platform
 * </pre>
 * 这四个键可以由 {@code config/application.yml} 外挂覆盖，也可以用环境变量
 * {@code NOTIFY_EMAIL_USERNAME} / {@code NOTIFY_EMAIL_PASSWORD} 提供。
 *
 * <p><b>【端点写法】</b>{@code endpoint} 列（示例主机用域名占位：仓库里
 * 不写内网地址，{@code tools/scan-secrets.js} 会把内网 IP 判为阻断项，
 * 而这条注释会被打进交付包）：
 * <ul>
 *   <li>{@code smtp://mail.example.org:25} —— 明文（省略端口按 25）</li>
 *   <li>{@code smtps://mail.example.org:465} —— 隐式 TLS（省略端口按 465）</li>
 *   <li>{@code mail.example.org:25} —— 同 {@code smtp://}</li>
 * </ul>
 * <b>不支持 STARTTLS（587）</b>，理由见 {@link SmtpClient} 的类注释。
 *
 * <p><b>【检查顺序不能反】</b>通道启用 → 有无地址 → 是否演练 → 真发。
 * 与短信渠道同一条理由：一个没配邮箱的人若看到 {@code DRY_RUN:'演练未外发'}，
 * 会以为「关掉演练就能发出去」，而真相是关掉也发不出去。
 */
@Component
public class EmailChannelSender implements ChannelSender {

    private static final Logger log = LoggerFactory.getLogger(EmailChannelSender.class);

    static final String CODE = "EMAIL";

    private final DataSourceRegistry registry;
    private final String db;
    private final Environment env;

    public EmailChannelSender(DataSourceRegistry registry, DataSourceProperties props,
                              Environment env) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
        this.env = env;
    }

    @Override
    public String channelCode() {
        return CODE;
    }

    @Override
    public Result send(Target target) {
        ChannelRow row;
        try {
            row = loadChannel();
        } catch (Exception e) {
            log.warn("邮件通道读取失败: {}", e.getMessage());
            return Result.failed("邮件通道读取失败：" + e.getMessage());
        }
        if (row == null) {
            return Result.skipped("邮件通道未登记（请确认 030_notify.sql 已执行）");
        }
        return decide(row, target.email(), target.title(), target.content());
    }

    /**
     * 四步判定 + 真发。抽成静态方法是为了能在没有数据库的情况下单测：
     * 用 {@code ServerSocket(0)} 起一个进程内假 SMTP，把 {@link ChannelRow}
     * 直接构造出来，就能把「命令顺序 / AUTH 的 base64 / 行首点转义 /
     * CRLF 结尾」这四件事真的跑一遍。mock 一个 Socket 是验证不到这些的。
     */
    static Result decide(ChannelRow row, String email, String title, String content) {
        if (!row.enabled()) {
            return Result.skipped("邮件通道已停用");
        }
        String to = email == null ? "" : email.trim();
        if (to.isEmpty()) {
            // 硬要求：不能静默丢弃，也不能退化成站内信假装发出去了
            return Result.skipped("无邮箱");
        }
        SmtpClient.Config cfg = row.toConfig();
        SmtpClient.Message msg = new SmtpClient.Message(to, title, content);
        if (row.dryRun()) {
            // 【演练不建连】3021 这一步必须是零网络动作：
            // 演练的意义是「确认报文对不对」，一建连就等于向外宣告了这台机器的存在
            String data = SmtpClient.buildData(cfg, msg);
            int lines = data.split("\r\n", -1).length;
            return Result.dryRun("演练未外发 → " + mask(to)
                    + "；SMTP " + cfg.describe() + " 未建连；报文 "
                    + data.getBytes(StandardCharsets.UTF_8).length + " 字节 / "
                    + lines + " 行");
        }
        try {
            SmtpClient.send(cfg, msg);
            return Result.sent("SMTP " + cfg.describe() + " 已接收 → " + mask(to));
        } catch (SmtpClient.SmtpException e) {
            // 带响应码与首行：550（收件人不存在）与 554（不允许转发）
            // 是两个完全不同的下一步动作
            return Result.failed(e.getMessage() + "（" + cfg.describe() + "）");
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return Result.failed("SMTP 连接失败（" + cfg.describe() + "）：" + m);
        }
    }

    // ================================================================
    // 通道配置
    // ================================================================

    /**
     * 一条通道配置。
     *
     * @param endpoint 原样保留，供明细里写「发到哪个服务器」
     */
    record ChannelRow(boolean enabled, boolean dryRun, String endpoint, String host, int port,
                      boolean implicitTls, String username, String password, String from,
                      String helo, int timeoutMs) {

        SmtpClient.Config toConfig() {
            String sender = from == null || from.isBlank()
                    ? "ccr-noreply@" + (host == null || host.isBlank() ? "localhost" : host)
                    : from;
            return new SmtpClient.Config(host, port, implicitTls, username, password,
                    sender, helo == null || helo.isBlank() ? "ccr-platform" : helo,
                    timeoutMs <= 0 ? SmtpClient.DEFAULT_TIMEOUT_MS : timeoutMs);
        }
    }

    private ChannelRow loadChannel() {
        List<Map<String, Object>> rows = new JdbcTemplate(registry.getResearch()).queryForList(
                "SELECT enabled, dry_run, endpoint, timeout_ms FROM " + db
                        + ".job_notify_channel WHERE channel_code = 'EMAIL' AND del_flag = '0'");
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> c = rows.get(0);
        Endpoint ep = parseEndpoint(str(c.get("endpoint")));
        int timeout;
        try {
            timeout = Integer.parseInt(str(c.get("timeout_ms")));
        } catch (NumberFormatException e) {
            timeout = SmtpClient.DEFAULT_TIMEOUT_MS;
        }
        return new ChannelRow("1".equals(str(c.get("enabled"))),
                "1".equals(str(c.get("dry_run"))),
                str(c.get("endpoint")),
                ep.host, ep.port, ep.tls,
                config("notify.email.username"), config("notify.email.password"),
                config("notify.email.from"), config("notify.email.helo"),
                timeout);
    }

    private String config(String key) {
        String v = env == null ? null : env.getProperty(key);
        return v == null ? "" : v.trim();
    }

    /** 解析结果，字段可读性比一个 String[] 强 */
    record Endpoint(String host, int port, boolean tls) {
    }

    /**
     * 解析端点。留空或无法解析时返回 {@code host=""}，最终会在真发时报
     * 「连接失败」——而不是在这里悄悄连接 localhost:25。
     */
    static Endpoint parseEndpoint(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            return new Endpoint("", 0, false);
        }
        boolean tls = false;
        String rest = s;
        int scheme = s.indexOf("://");
        if (scheme > 0) {
            String p = s.substring(0, scheme).toLowerCase(Locale.ROOT);
            // 只认两种：smtp（明文）与 smtps（隐式 TLS）。
            // starttls / submission 这类 scheme 刻意不认 —— 认了就要实现升级，
            // 而本类明确不支持 STARTTLS（见 SmtpClient 类注释）
            tls = "smtps".equals(p);
            rest = s.substring(scheme + 3);
        }
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            rest = rest.substring(0, slash);
        }
        String host = rest;
        int port = 0;
        int colon = rest.lastIndexOf(':');
        if (colon > 0) {
            host = rest.substring(0, colon);
            try {
                port = Integer.parseInt(rest.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                port = 0;
            }
        }
        return new Endpoint(host.trim(), port, tls);
    }

    /** 邮箱掩码：只留首字符与域名。明细会进列表页与导出，不该出现完整地址 */
    static String mask(String email) {
        if (email == null) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 1) {
            return "***" + (at >= 0 ? email.substring(at) : "");
        }
        return email.charAt(0) + "***" + email.substring(at);
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
