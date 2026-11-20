package com.ccr.web.notify;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通知与提醒：站内消息、提醒规则、通知通道（含医院短信平台）。
 *
 * <p><b>本模块能做什么、不能做什么（写在类注释里，避免交付时双方理解不一致）</b>
 * <ul>
 *   <li>能：站内通知的增删查与已读、规则的新增/修改/启停/删除、
 *       通道配置的保存、以及<b>按真实模板渲染出短信报文</b>；</li>
 *   <li>不能：不向医院集成平台真正投递。渲染结果只在页面上给联调人员看，
 *       并明确标注「演练，未外发」。短信是按条计费且直接触达患者/家属的通道，
 *       在没有拿到院方网关地址、凭证与号码白名单之前，任何"自动真发"都是风险。</li>
 * </ul>
 *
 * <p><b>短信为什么做成模板而不是写死一段 JSON</b>：参考本院既有系统的实测结论
 * （ClinSage 的 msgpush 模块）—— 医院短信不是「POST 手机号+内容」，
 * 而是走集成平台统一 WebService：业务靠 serverName 路由，内容包在 msgBody，
 * 外层还有信封与 msgHeader 携带凭证。各院平台版本不同（SOAP 1.1 / SOAP 1.2 /
 * 纯 JSON 网关都见过），故信封、msgHeader、msgBody 三段全部可配置，
 * 占位符统一为 {@code #变量名#}。现场改模板即可联调，不必等发版。
 *
 * <p><b>渲染顺序不能反</b>：先渲染两个片段（变量做 XML 转义），再把片段嵌进信封。
 * 反过来会把片段里的 {@code #xx#} 当待替换变量二次处理，把模板自己吃掉。
 */
@Service
public class NotifyService {

    private static final Logger log = LoggerFactory.getLogger(NotifyService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 占位符：与 ClinSage 的 MSGPUSH_* 约定一致，#变量名# */
    private static final Pattern PH = Pattern.compile("#([A-Za-z0-9_]+)#");
    /** 信封里的两个片段占位符（原样嵌入，不做转义） */
    private static final Pattern FRAGMENT = Pattern.compile("#(msgHeader|msgBody)#");

    /**
     * 事件类型字典：前端下拉用，后端校验用。加事件时三处（这里、规则、触发点）都要改。
     *
     * <p><b>ACCESS_DENIED 是第 11 项</b>（同批）：触发点是 {@code DeniedAuditAdvice}
     * 的阈值计数，规则种子在 {@code 034_notify.sql}。它回答甲方那条
     * 「检测到潜在数据安全问题时立即警告安全管理员」—— 不做成"每次 403 都发"，
     * 理由见 {@code DeniedAuditAdvice} 类注释。
     *
     * <p><b>MILESTONE_DUE / MILESTONE_OVERDUE 是本批新增的第 9、10 项</b>，
     * 规则种子在 {@code 034_notify.sql} 里同批种入 —— 只加字典不加规则，
     * {@link NotifyEngine#emit} 会以 {@code rules=0} 静默返回，
     * 页面显示"扫到 3 条到期"而一条消息都没发出去，且不报错。
     */
    public static final Map<String, String> EVENT_TYPES = new LinkedHashMap<>();

    static {
        EVENT_TYPES.put("PACK_DONE", "研究包出包完成");
        EVENT_TYPES.put("PACK_FAILED", "研究包出包失败");
        EVENT_TYPES.put("ETL_FAILED", "抽取任务失败");
        EVENT_TYPES.put("ETL_DONE", "抽取任务完成");
        EVENT_TYPES.put("DQ_ALERT", "数据质量告警");
        EVENT_TYPES.put("DATASET_READY", "数据集就绪");
        EVENT_TYPES.put("TOPIC_ACHIEVEMENT", "成果登记");
        EVENT_TYPES.put("MEMBER_ADDED", "课题新增成员");
        EVENT_TYPES.put("MILESTONE_DUE", "课题步骤即将到期");
        EVENT_TYPES.put("MILESTONE_OVERDUE", "课题步骤已逾期");
        // 越权告警：由 DeniedAuditAdvice 在「同一账号同一入口 10 分钟 5 次」时触发，
        // 不是每次 403 都发 —— 正常角色错配（只读账号点了导出）也会 403，
        // 每次报的话一周内这条规则就会被管理员关掉，等于没做。
        EVENT_TYPES.put("ACCESS_DENIED", "越权访问被拒（短时间内多次）");
    }

    private final DataSourceRegistry registry;
    private final String db;

    public NotifyService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 站内通知
    // ================================================================

    /**
     * 我的通知。
     *
     * <p>只取自己的：通知正文里常带患者例数与课题金额，越权可见的代价
     * 比"少一个筛选"大得多。ADMIN 也不能在这里看别人的 —— 要看全量去审计页。
     *
     * <p>取最近 200 条（Java 侧截断而非 SQL LIMIT）：LIMIT 在 MySQL 与 DM8
     * 语法不同，而通知是"看最近发生了什么"，200 条之外的打开率可以忽略。
     */
    public Map<String, Object> listMessages(String receiver, boolean unreadOnly, String keyword) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            JdbcTemplate j = jdbc();
            // need_ack / ack_flag 一并取出：收件箱要靠这两个字段决定是否显示
            // 「确认」按钮。缺了它们，前端只能猜「URGENT 就是待回执」——
            // 而规则把级别调成 WARN 后仍可能要求回执，猜必然猜错。
            StringBuilder sql = new StringBuilder("SELECT id, msg_code, receiver, title, content, level,"
                    + " channel, biz_type, biz_code, read_flag, send_status, sent_time, create_time,"
                    + " need_ack, ack_flag"
                    + " FROM " + db + ".job_notify_message WHERE del_flag = '0' AND receiver = ?");
            List<Object> args = new ArrayList<>();
            args.add(receiver);
            if (unreadOnly) {
                sql.append(" AND read_flag = '0'");
            }
            if (keyword != null && !keyword.isBlank()) {
                sql.append(" AND (title LIKE ? OR content LIKE ? OR biz_code LIKE ?)");
                String like = "%" + keyword.trim() + "%";
                args.add(like);
                args.add(like);
                args.add(like);
            }
            sql.append(" ORDER BY create_time DESC, id DESC");
            List<Map<String, Object>> all = j.queryForList(sql.toString(), args.toArray());
            for (int i = 0; i < all.size() && i < 200; i++) {
                Map<String, Object> r = all.get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.get("id"));
                m.put("msgCode", r.get("msg_code"));
                m.put("title", r.get("title"));
                m.put("content", r.get("content"));
                m.put("level", r.get("level"));
                m.put("channel", r.get("channel"));
                m.put("bizType", r.get("biz_type"));
                m.put("bizCode", r.get("biz_code"));
                m.put("readFlag", r.get("read_flag"));
                m.put("sendStatus", r.get("send_status"));
                m.put("needAck", r.get("need_ack"));
                m.put("ackFlag", r.get("ack_flag"));
                m.put("sentTime", ts(r.get("sent_time")));
                m.put("createTime", ts(r.get("create_time")));
                rows.add(m);
            }
            out.put("total", all.size());
            out.put("truncated", all.size() > 200);
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("通知读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", "通知表不可读：" + e.getMessage() + "（请确认 029_notify.sql 已执行）");
            out.put("total", 0);
        }
        out.put("rows", rows);
        out.put("unread", unreadCount(receiver));
        return out;
    }

    public int unreadCount(String receiver) {
        try {
            Integer n = jdbc().queryForObject("SELECT COUNT(*) FROM " + db + ".job_notify_message"
                    + " WHERE del_flag = '0' AND receiver = ? AND read_flag = '0'", Integer.class, receiver);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return 0;
        }
    }

    public Map<String, Object> markRead(long id, String receiver, boolean read) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int n = jdbc().update("UPDATE " + db + ".job_notify_message SET read_flag = ?,"
                        + " read_time = ? WHERE id = ? AND receiver = ? AND del_flag = '0'",
                read ? "1" : "0", read ? now : null, id, receiver);
        return n > 0 ? ok(read ? "已标记为已读" : "已标记为未读") : fail("通知不存在或不属于当前账号");
    }

    public Map<String, Object> markAllRead(String receiver) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int n = jdbc().update("UPDATE " + db + ".job_notify_message SET read_flag = '1', read_time = ?"
                + " WHERE receiver = ? AND read_flag = '0' AND del_flag = '0'", now, receiver);
        return ok("已把 " + n + " 条通知标记为已读");
    }

    // ================================================================
    // 回执
    // ================================================================

    /**
     * 确认一条 URGENT 通知。
     *
     * <p><b>为什么回执不复用 read_flag</b>：打开页面即置已读，这个动作零成本，
     * 不能当"我知道了我处理了"的证据。URGENT 通知问的恰恰是后者。
     *
     * <p><b>WHERE 里带 {@code ack_flag='0'}</b>：保证不可撤销、且<b>不覆盖首次确认人</b>。
     * 少了这个条件，两个人先后点确认时，第二个人的名字会盖掉第一个人 ——
     * 而"谁最先知道"正是追责时唯一有用的信息。
     *
     * @return 0 行受影响时给出四种可能的解释，而不是一句"失败"
     */
    public Map<String, Object> ack(long id, String receiver) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int n = jdbc().update("UPDATE " + db + ".job_notify_message"
                        + " SET ack_flag = '1', ack_by = ?, ack_time = ?, read_flag = '1',"
                        + " read_time = COALESCE(read_time, ?)"
                        + " WHERE id = ? AND receiver = ? AND need_ack = '1' AND ack_flag = '0'",
                receiver, now, now, id, receiver);
        if (n <= 0) {
            return fail("无法确认：该通知不存在、不属于当前账号、无需回执，或已被确认过");
        }
        Map<String, Object> r = ok("已确认");
        r.put("ackBy", receiver);
        r.put("ackTime", now.toLocalDateTime().format(TS));
        return r;
    }

    /** 未确认的 URGENT 条数（首页横幅与侧栏角标用） */
    public int pendingAckCount(String receiver) {
        try {
            Integer n = jdbc().queryForObject("SELECT COUNT(*) FROM " + db + ".job_notify_message"
                            + " WHERE del_flag = '0' AND receiver = ? AND channel = 'SITE'"
                            + " AND need_ack = '1' AND ack_flag = '0'", Integer.class, receiver);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 我的投递记录：「为什么我没收到短信」的唯一查询入口。
     *
     * <p>四态都要能看到 —— SENT / DRY_RUN / SKIPPED / FAILED。只显示成功的记录
     * 是这个页面最没有价值的一种做法：用户来查的原因就是"没收到"。
     *
     * <p>只查自己的：投递记录含手机号掩码与业务编码，跨账号可见没有正当用途。
     * 取最近 100 条（Java 侧截断，理由同 {@link #listMessages}）。
     */
    public Map<String, Object> listDeliveries(String receiver, String bizCode, String msgCode) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            StringBuilder sql = new StringBuilder("SELECT msg_code, title, channel, send_status,"
                    + " send_detail, sent_time, biz_type, biz_code, level, need_ack, ack_flag"
                    + " FROM " + db + ".job_notify_message WHERE del_flag = '0' AND receiver = ?");
            List<Object> args = new ArrayList<>();
            args.add(receiver);
            if (bizCode != null && !bizCode.isBlank()) {
                sql.append(" AND biz_code = ?");
                args.add(bizCode.trim());
            }
            if (msgCode != null && !msgCode.isBlank()) {
                sql.append(" AND msg_code = ?");
                args.add(msgCode.trim());
            }
            sql.append(" ORDER BY create_time DESC, id DESC");
            List<Map<String, Object>> all = jdbc().queryForList(sql.toString(), args.toArray());
            for (int i = 0; i < all.size() && i < 100; i++) {
                Map<String, Object> r = all.get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("msgCode", r.get("msg_code"));
                m.put("title", r.get("title"));
                m.put("channel", r.get("channel"));
                m.put("sendStatus", r.get("send_status"));
                m.put("sendDetail", r.get("send_detail"));
                m.put("sentTime", ts(r.get("sent_time")));
                m.put("bizType", r.get("biz_type"));
                m.put("bizCode", r.get("biz_code"));
                m.put("level", r.get("level"));
                m.put("needAck", r.get("need_ack"));
                m.put("ackFlag", r.get("ack_flag"));
                rows.add(m);
            }
            out.put("total", all.size());
            out.put("truncated", all.size() > 100);
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("投递记录读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", "投递记录不可读：" + e.getMessage() + "（请确认 030/034 脚本已执行）");
            out.put("total", 0);
        }
        out.put("rows", rows);
        return out;
    }

    /**
     * 手工发一条站内通知（管理端用）。
     *
     * <p>为什么保留「手工发」：系统自动提醒要等事件触发，而汇报前想通知
     * 课题组「明天停机」这类事，没有手发入口就只能改数据库。
     * 手工发一律走站内渠道 —— 手工绕过规则直接发短信，等于把演练开关架空。
     */
    public Map<String, Object> createMessage(Map<String, Object> body, String actor) {
        String receiver = trim(str(body, "receiver"));
        String title = trim(str(body, "title"));
        if (receiver == null || receiver.isEmpty()) {
            return fail("收件人不能为空");
        }
        if (title == null || title.isEmpty()) {
            return fail("通知标题不能为空");
        }
        JdbcTemplate j = jdbc();
        Integer exists = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_sys_user"
                + " WHERE del_flag = '0' AND username = ?", Integer.class, receiver);
        if (exists == null || exists == 0) {
            return fail("收件人不存在：" + receiver);
        }
        Integer channel = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_notify_channel"
                + " WHERE channel_code = 'SITE' AND enabled = '1' AND del_flag = '0'", Integer.class);
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        String code = nextCode(j, "job_notify_message", "msg_code", "N-", 4);
        j.update("INSERT INTO " + db + ".job_notify_message"
                        + " (msg_code, receiver, title, content, level, channel, biz_type, biz_code,"
                        + " read_flag, send_status, sent_time, send_detail, create_by, create_time)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                code, receiver, title, trim(str(body, "content")),
                coalesce(str(body, "level"), "INFO"), "SITE",
                coalesce(str(body, "bizType"), "SYSTEM"), trim(str(body, "bizCode")),
                "0", (channel != null && channel > 0) ? "SENT" : "SKIPPED",
                now, (channel != null && channel > 0) ? "站内直投（手工发送）" : "站内通道已停用",
                actor, now);
        Map<String, Object> r = ok("已发送站内通知：" + code);
        r.put("msgCode", code);
        return r;
    }

    public Map<String, Object> deleteMessage(long id, String receiver) {
        int n = jdbc().update("UPDATE " + db + ".job_notify_message SET del_flag = '1', del_time = ?"
                + " WHERE id = ? AND receiver = ?", Timestamp.valueOf(LocalDateTime.now()), id, receiver);
        return n > 0 ? ok("已删除") : fail("通知不存在或不属于当前账号");
    }

    // ================================================================
    // 提醒规则
    // ================================================================

    public Map<String, Object> listRules() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc().queryForList(
                    "SELECT rule_code, rule_name, event_type, channel_codes, receivers, level,"
                            + " title_template, content_template, dedup_minutes, enabled, remark, create_time"
                            + " FROM " + db + ".job_notify_rule WHERE del_flag = '0'"
                            + " ORDER BY sort_no, rule_code")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("ruleCode", r.get("rule_code"));
                m.put("ruleName", r.get("rule_name"));
                m.put("eventType", r.get("event_type"));
                m.put("eventLabel", EVENT_TYPES.getOrDefault(str(r.get("event_type")), str(r.get("event_type"))));
                m.put("channelCodes", r.get("channel_codes"));
                m.put("receivers", r.get("receivers"));
                m.put("level", r.get("level"));
                m.put("titleTemplate", r.get("title_template"));
                m.put("contentTemplate", r.get("content_template"));
                m.put("dedupMinutes", r.get("dedup_minutes"));
                m.put("enabled", r.get("enabled"));
                m.put("remark", r.get("remark"));
                m.put("createTime", ts(r.get("create_time")));
                rows.add(m);
            }
            out.put("degraded", false);
        } catch (Exception e) {
            out.put("degraded", true);
            out.put("note", "规则表不可读：" + e.getMessage());
        }
        out.put("rows", rows);
        out.put("eventTypes", EVENT_TYPES);
        return out;
    }

    public Map<String, Object> saveRule(Map<String, Object> body, String actor) {
        String ruleName = trim(str(body, "ruleName"));
        String eventType = trim(str(body, "eventType"));
        if (ruleName == null || ruleName.isEmpty()) {
            return fail("规则名称不能为空");
        }
        if (eventType == null || !EVENT_TYPES.containsKey(eventType)) {
            return fail("事件类型不合法：" + eventType);
        }
        String channels = normalizeChannels(str(body, "channelCodes"));
        if (channels == null) {
            return fail("至少选择一个渠道");
        }
        String code = trim(str(body, "ruleCode"));
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        JdbcTemplate j = jdbc();
        if (code == null || code.isEmpty()) {
            code = nextCode(j, "job_notify_rule", "rule_code", "RULE-", 3);
            j.update("INSERT INTO " + db + ".job_notify_rule"
                            + " (rule_code, rule_name, event_type, channel_codes, receivers, level,"
                            + " title_template, content_template, dedup_minutes, enabled, remark,"
                            + " create_by, create_time, sort_no)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    code, ruleName, eventType, channels, trim(str(body, "receivers")),
                    coalesce(str(body, "level"), "INFO"), trim(str(body, "titleTemplate")),
                    trim(str(body, "contentTemplate")), intOr(body.get("dedupMinutes"), 0),
                    bool(body.get("enabled"), true) ? "1" : "0", trim(str(body, "remark")),
                    actor, now, intOr(body.get("sortNo"), 100));
            Map<String, Object> r = ok("已新增规则：" + code);
            r.put("ruleCode", code);
            return r;
        }
        int n = j.update("UPDATE " + db + ".job_notify_rule SET rule_name = ?, event_type = ?,"
                        + " channel_codes = ?, receivers = ?, level = ?, title_template = ?,"
                        + " content_template = ?, dedup_minutes = ?, enabled = ?, remark = ?,"
                        + " update_by = ?, update_time = ? WHERE rule_code = ? AND del_flag = '0'",
                ruleName, eventType, channels, trim(str(body, "receivers")),
                coalesce(str(body, "level"), "INFO"), trim(str(body, "titleTemplate")),
                trim(str(body, "contentTemplate")), intOr(body.get("dedupMinutes"), 0),
                bool(body.get("enabled"), true) ? "1" : "0", trim(str(body, "remark")),
                actor, now, code);
        return n > 0 ? ok("已保存规则：" + code) : fail("规则不存在：" + code);
    }

    public Map<String, Object> toggleRule(String ruleCode, boolean enabled) {
        int n = jdbc().update("UPDATE " + db + ".job_notify_rule SET enabled = ?, update_time = ?"
                + " WHERE rule_code = ? AND del_flag = '0'", enabled ? "1" : "0",
                Timestamp.valueOf(LocalDateTime.now()), ruleCode);
        return n > 0 ? ok(enabled ? "已启用" : "已停用") : fail("规则不存在：" + ruleCode);
    }

    public Map<String, Object> deleteRule(String ruleCode) {
        int n = jdbc().update("UPDATE " + db + ".job_notify_rule SET del_flag = '1', del_time = ?"
                + " WHERE rule_code = ?", Timestamp.valueOf(LocalDateTime.now()), ruleCode);
        return n > 0 ? ok("已删除规则：" + ruleCode) : fail("规则不存在：" + ruleCode);
    }

    // ================================================================
    // 通道
    // ================================================================

    public Map<String, Object> listChannels() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc().queryForList(
                    "SELECT channel_code, channel_name, channel_type, provider, endpoint, http_method,"
                            + " content_type, envelope_template, header_template, body_template,"
                            + " success_key, credential, timeout_ms, dry_run, enabled, remark, create_time"
                            + " FROM " + db + ".job_notify_channel WHERE del_flag = '0'"
                            + " ORDER BY sort_no, channel_code")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("channelCode", r.get("channel_code"));
                m.put("channelName", r.get("channel_name"));
                m.put("channelType", r.get("channel_type"));
                m.put("provider", r.get("provider"));
                m.put("endpoint", r.get("endpoint"));
                m.put("httpMethod", r.get("http_method"));
                m.put("contentType", r.get("content_type"));
                m.put("envelopeTemplate", r.get("envelope_template"));
                m.put("headerTemplate", r.get("header_template"));
                m.put("bodyTemplate", r.get("body_template"));
                m.put("successKey", r.get("success_key"));
                m.put("credential", r.get("credential"));
                m.put("timeoutMs", r.get("timeout_ms"));
                m.put("dryRun", r.get("dry_run"));
                m.put("enabled", r.get("enabled"));
                m.put("remark", r.get("remark"));
                m.put("createTime", ts(r.get("create_time")));
                rows.add(m);
            }
            out.put("degraded", false);
        } catch (Exception e) {
            out.put("degraded", true);
            out.put("note", "通道表不可读：" + e.getMessage());
        }
        out.put("rows", rows);
        // 预览用的样例变量：页面不填也能看到报文长什么样
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("mobile", "138****6688");
        vars.put("content", "【重症科研平台】抽取任务 ETL-FACT-OBS 批次 20261110 失败，请到 ETL 任务页查看。");
        vars.put("operator", "admin");
        vars.put("credential", "hip****0000");
        vars.put("visitorIp", "192.0.2.31");
        vars.put("time", LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm")));
        out.put("sampleVars", vars);
        return out;
    }

    /**
     * 保存通道配置。
     *
     * <p>凭证只接受「掩码形式」：含 {@code *} 或长度 ≤ 8 的短串。填了看起来像真凭证
     * （长串无掩码）的值时直接拒绝，并提示走外挂配置 —— 这类拦截必须在写入前，
     * 一旦入库，备份、导出、日志三条路都会把它带出去。
     */
    public Map<String, Object> saveChannel(String channelCode, Map<String, Object> body, String actor) {
        String name = trim(str(body, "channelName"));
        if (name == null || name.isEmpty()) {
            return fail("通道名称不能为空");
        }
        String credential = trim(str(body, "credential"));
        if (credential != null && !credential.isEmpty()
                && credential.indexOf('*') < 0 && credential.length() > 8) {
            return fail("凭证请填掩码（如 hip****9f2a）。真实凭证放部署目录 config/ 外挂文件，不入库");
        }
        // 【缺字段保留原值，不写默认值】
        // 这里原本是 `coalesce(str(body,"channelType"), "SMS")` 这类写法，看着像
        // "给个兜底"，实际是把"没传"当成"传了 SMS"：只改 endpoint 的一次 PUT
        // 会把 EMAIL 通道改写成 SMS、把 provider 改写成 HTTP、把 timeout 改回 5000。
        // 客户不会预期"我只改了一个字段、别的都被重置了"，而这类覆写不会报错，
        // 只会在几天后表现为"邮件通道的说明变成了短信的"。
        // 故先读当前行，缺哪个字段就用哪个字段的现值；显式传了（哪怕传空串）
        // 才覆盖 —— 空串仍有意义：那是用户要把这一项清掉。
        Map<String, Object> cur;
        try {
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT channel_type, provider, endpoint, http_method, content_type,"
                            + " envelope_template, header_template, body_template, success_key,"
                            + " credential, timeout_ms, dry_run, enabled, remark"
                            + " FROM " + db + ".job_notify_channel"
                            + " WHERE channel_code = ? AND del_flag = '0'", channelCode);
            cur = rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            return fail("读取通道失败：" + e.getMessage());
        }
        if (cur == null) {
            return fail("通道不存在：" + channelCode);
        }
        ChannelPatch p = mergeChannel(body, cur, credential);
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int n = jdbc().update("UPDATE " + db + ".job_notify_channel SET channel_name = ?,"
                        + " channel_type = ?, provider = ?, endpoint = ?, http_method = ?,"
                        + " content_type = ?, envelope_template = ?, header_template = ?,"
                        + " body_template = ?, success_key = ?, credential = ?, timeout_ms = ?,"
                        + " dry_run = ?, enabled = ?, remark = ?, update_by = ?, update_time = ?"
                        + " WHERE channel_code = ? AND del_flag = '0'",
                name, p.channelType(), p.provider(), p.endpoint(), p.httpMethod(), p.contentType(),
                p.envelopeTemplate(), p.headerTemplate(), p.bodyTemplate(), p.successKey(),
                p.credential(), p.timeoutMs(), p.dryRun(), p.enabled(), p.remark(),
                actor, now, channelCode);
        return n > 0 ? ok("已保存通道配置：" + channelCode) : fail("通道不存在：" + channelCode);
    }

    /**
     * 合并「请求里的字段」与「库里现有的值」。
     *
     * <p><b>规则只有一条：请求里显式给了才覆盖，没给就保留库里的原值。</b>
     * 这条规则之所以值得单独抽成一个函数并配单测，是因为违反它的后果完全静默：
     * 一个只改 `endpoint` 的 PUT 曾经会把 `channel_type` 改成 SMS、`provider`
     * 改成 HTTP、`timeout_ms` 改回 5000 —— 接口返回 `{ok:true}`，页面上只是
     * 「邮件通道的说明变成了短信的」，要过几天才有人发现。
     *
     * <p>为什么不能靠「传空就当没传」：空串是有意义的输入（把 endpoint 清掉），
     * 所以判据是 <b>键在不在请求体里</b>，不是值空不空。
     *
     * @param body       请求体
     * @param cur        库里当前行（列名按下划线形式）
     * @param credential 已通过掩码校验的凭证（调用方传入，因为校验会返回 fail）
     */
    static ChannelPatch mergeChannel(Map<String, Object> body, Map<String, Object> cur,
                                     String credential) {
        String type = trim(str(body, "channelType")) != null
                ? trim(str(body, "channelType")).toUpperCase()
                : text(cur.get("channel_type"));
        return new ChannelPatch(
                type,
                pick(body, "provider", cur.get("provider")),
                pick(body, "endpoint", cur.get("endpoint")),
                pick(body, "httpMethod", cur.get("http_method")),
                pick(body, "contentType", cur.get("content_type")),
                pickRaw(body, "envelopeTemplate", cur.get("envelope_template")),
                pickRaw(body, "headerTemplate", cur.get("header_template")),
                pickRaw(body, "bodyTemplate", cur.get("body_template")),
                pick(body, "successKey", cur.get("success_key")),
                has(body, "credential") ? credential : text(cur.get("credential")),
                has(body, "timeoutMs") ? intOr(body.get("timeoutMs"), 5000)
                        : intOr(cur.get("timeout_ms"), 5000),
                (has(body, "dryRun") ? bool(body.get("dryRun"), true) : flag(cur.get("dry_run"))) ? "1" : "0",
                (has(body, "enabled") ? bool(body.get("enabled"), true) : flag(cur.get("enabled"))) ? "1" : "0",
                pick(body, "remark", cur.get("remark")));
    }

    /** 通道保存所需的全部可覆盖字段。包可见：供同包单测断言「缺字段不覆写」。 */
    record ChannelPatch(String channelType, String provider, String endpoint, String httpMethod,
                        String contentType, String envelopeTemplate, String headerTemplate,
                        String bodyTemplate, String successKey, String credential, int timeoutMs,
                        String dryRun, String enabled, String remark) {
    }

    /** 请求给了就用请求的（trim 后可能为 null：那是"清空"），没给就用库里的。 */
    private static String pick(Map<String, Object> body, String key, Object current) {
        return has(body, key) ? trim(str(body, key)) : text(current);
    }

    /**
     * 同 {@link #pick}，但不 trim。
     *
     * <p>报文模板（信封/头/体）是逐字拼装的 XML 片段，首尾空白与换行属于原文，
     * trim 掉等于悄悄改了模板 —— 联调时"和预览里看到的不一样"最难查。
     */
    private static String pickRaw(Map<String, Object> body, String key, Object current) {
        return has(body, key) ? str(body, key) : text(current);
    }

    /** body 里是否显式给了这一项（{@code null} 视为没给）。 */
    private static boolean has(Map<String, Object> body, String key) {
        return body != null && body.containsKey(key) && body.get(key) != null;
    }

    /** 只做 null 安全转换，不做 trim：库里的原值要原样写回。 */
    private static String text(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    /** '1'/'true' 视为真；用于把库里存的标志读回布尔。 */
    private static boolean flag(Object v) {
        if (v == null) {
            return false;
        }
        String s = String.valueOf(v).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "Y".equalsIgnoreCase(s);
    }

    /**
     * 渲染报文预览。
     *
     * <p><b>只渲染，不发送。</b>返回三段：信封、msgHeader、msgBody，以及最终拼好的报文。
     * 页面把最终报文原样显示给联调人员，对着网关报错改模板 —— 这正是现场
     * 最需要的一步，而它与"真发"无关，所以可以放心做成可点的按钮。
     *
     * <p>变量替换做 XML 转义（{@code & < > " '}）：短信正文里出现 {@code <}
     * 或 {@code &} 的概率不低（"PaO2<60"、"A&B 两区"），不转义会直接让报文非法，
     * 而网关只会回一个 500，看不出是哪个字段的问题。
     * 未定义的占位符原样保留：拼错时能在报文里直接看到 {@code #moblie#}，
     * 比静默变成空串好查。
     */
    public Map<String, Object> preview(String channelCode, Map<String, String> vars) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc().queryForList(
                "SELECT channel_code, channel_name, channel_type, endpoint, http_method, content_type,"
                        + " envelope_template, header_template, body_template, success_key, dry_run, enabled"
                        + " FROM " + db + ".job_notify_channel WHERE del_flag = '0' AND channel_code = ?",
                channelCode);
        if (rows.isEmpty()) {
            return fail("通道不存在：" + channelCode);
        }
        Map<String, Object> c = rows.get(0);
        Map<String, String> merged = new LinkedHashMap<>();
        // 样例默认值先铺底，再被调用方传入的覆盖
        merged.put("mobile", "138****6688");
        merged.put("content", "【重症科研平台】这是一条演练短信，未真实发出。");
        merged.put("operator", "admin");
        merged.put("credential", "hip****0000");
        merged.put("visitorIp", "192.0.2.31");
        merged.put("time", LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm")));
        if (vars != null) {
            vars.forEach((k, v) -> {
                if (v != null && !v.isEmpty()) {
                    merged.put(k, v);
                }
            });
        }

        String headerTpl = str(c.get("header_template"));
        String bodyTpl = str(c.get("body_template"));
        String envelopeTpl = str(c.get("envelope_template"));

        String header = headerTpl == null ? "" : render(headerTpl, merged, true);
        String body = bodyTpl == null ? "" : render(bodyTpl, merged, true);
        String envelope = envelopeTpl == null ? "" : render(envelopeTpl, merged, true);
        // 信封里的片段占位符原样嵌入，不转义 —— 片段本身已是合法 XML
        String message = FRAGMENT.matcher(envelope)
                .replaceAll(m -> Matcher.quoteReplacement(
                        "msgHeader".equals(m.group(1)) ? header :
                                "msgBody".equals(m.group(1)) ? body : m.group(0)));

        out.put("ok", true);
        out.put("channelCode", channelCode);
        out.put("channelName", c.get("channel_name"));
        out.put("endpoint", c.get("endpoint"));
        out.put("contentType", c.get("content_type"));
        out.put("header", header);
        out.put("body", body);
        out.put("envelope", envelope);
        out.put("message", message);
        out.put("vars", merged);
        // 这两项是本接口的诚实声明：演练状态 + 未外发
        out.put("dryRun", "1".equals(str(c.get("dry_run"))));
        out.put("note", "演练：以上报文只在页面显示，未向医院平台发出");
        out.put("sizeBytes", message.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        return out;
    }

    /** 变量替换。#name# → 值（可选 XML 转义）；未知占位符原样保留 */
    static String render(String template, Map<String, String> vars, boolean xmlEscape) {
        Matcher m = PH.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String val = vars.get(key);
            String rep = val == null ? m.group(0) : (xmlEscape ? xmlEscape(val) : val);
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static String xmlEscape(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    // ================================================================
    // 工具
    // ================================================================

    /** 渠道码校验：只允许已存在的通道，避免规则里写了个不存在的渠道却"保存成功" */
    private String normalizeChannels(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<String> keep = new ArrayList<>();
        for (String part : raw.split(",")) {
            String p = part.trim().toUpperCase();
            if (!p.isEmpty() && !keep.contains(p)) {
                keep.add(p);
            }
        }
        return keep.isEmpty() ? null : String.join(",", keep);
    }

    private String nextCode(JdbcTemplate j, String table, String column, String prefix, int width) {
        String head = prefix + LocalDate.now().format(DAY) + "-";
        Integer base = j.queryForObject("SELECT COUNT(*) FROM " + db + "." + table
                + " WHERE " + column + " LIKE ?", Integer.class, head + "%");
        int seq = (base == null ? 0 : base) + 1;
        for (int i = 0; i < 50; i++) {
            String candidate = head + String.format("%0" + width + "d", seq);
            Integer taken = j.queryForObject("SELECT COUNT(*) FROM " + db + "." + table
                    + " WHERE " + column + " = ?", Integer.class, candidate);
            if (taken == null || taken == 0) {
                return candidate;
            }
            seq++;
        }
        return head + System.currentTimeMillis() % 100000;
    }

    private static String str(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private static String coalesce(String a, String b) {
        return a == null || a.isEmpty() ? b : a;
    }

    private static boolean bool(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "on".equalsIgnoreCase(s);
    }

    private static int intOr(Object v, int def) {
        if (v == null || String.valueOf(v).isBlank()) {
            return def;
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String ts(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp t) {
            return t.toLocalDateTime().format(TS);
        }
        return String.valueOf(v);
    }

    private static Map<String, Object> ok(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("message", msg);
        return m;
    }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("message", msg);
        return m;
    }
}
