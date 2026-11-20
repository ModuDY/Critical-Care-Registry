package com.ccr.web.notify;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 通知引擎：把「发生了什么事」翻译成「谁、在哪个渠道、收到了什么」。
 *
 * <p><b>为什么单独一个类，而不是往 {@link NotifyService} 里加方法</b>：
 * {@code NotifyService} 已经是近 600 行的规则/通道/消息 CRUD。把
 * 「规则匹配 + 收件人解析 + 去重 + 偏好过滤 + 多渠道投递 + 落库」六件事
 * 塞进去，它会变成 1000 行，而其中最要紧的那条红线（下面的第一条）会被淹没。
 *
 * <p><b>【红线一】{@link #emit} 永不抛异常。</b>
 * 调用点在出包的收尾、抽取任务的收尾、数据集构建成功之后 —— 那些都是
 * 「业务已经成功、只剩通知」的位置。通知失败绝不能让一次成功的出包变成失败：
 * 用户会去重新出一次包，而第二次也会因为同一个通知缺陷再失败一次。
 * 故整个方法体一个 try/catch 全包，任何异常只记 {@code log.warn}。
 *
 * <p><b>【红线二】先看"该不该发"，再决定"发给谁"。</b>
 * 去重判断放在收件人解析<b>之前</b>：{@code @members} 对二十人的课题会展开
 * 二十人，若去重放在后面，等于为一次注定被丢弃的触发做 20 次用户查询
 * + 40 次偏好查询。ETL 失败会每分钟重试一次，这个放大倍数很可观。
 *
 * <p><b>渠道失败互不影响</b>：每个渠道各自 try/catch，一条失败只让本渠道
 * 落 {@code FAILED}。站内信必须送达，短信只是加速 —— 顺序上先 SITE 再其它，
 * 也是为了在短信网关超时时，站内信已经落库了。
 *
 * <p>不在这里做：正文渲染模板的语法（复用 {@link NotifyService#render}）、
 * 审计（由 Controller 写，引擎只负责"发"）。
 */
@Service
public class NotifyEngine {

    private static final Logger log = LoggerFactory.getLogger(NotifyEngine.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter SHORT_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    /**
     * 级别严格程度。放静态方法里而不是枚举，是为了让「规则里写了个错级别」
     * 退化成 INFO 而不是抛异常 —— 一条规则的笔误不该让整条事件线失效。
     */
    public static final Map<String, Integer> LEVEL_RANK = Map.of(
            "INFO", 10, "WARN", 20, "URGENT", 30);

    /** 收件人占位符 */
    static final String PH_ADMINS = "@admins";
    static final String PH_MEMBERS = "@members";
    static final String PH_OWNER = "@owner";

    private final DataSourceRegistry registry;
    private final String db;
    private final Map<String, ChannelSender> senders;
    private final NotifyPrefService prefs;

    public NotifyEngine(DataSourceRegistry registry, DataSourceProperties props,
                        List<ChannelSender> senders, NotifyPrefService prefs) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
        this.prefs = prefs;
        // 按渠道码建索引。未注册的渠道码不在这里兜底，而是在投递时落
        // SKIPPED:'渠道未实现' —— 那样"规则配了 EMAIL 但本版本没实现"能查到
        this.senders = new LinkedHashMap<>();
        if (senders != null) {
            for (ChannelSender s : senders) {
                if (s != null && s.channelCode() != null) {
                    this.senders.put(s.channelCode().toUpperCase(), s);
                }
            }
        }
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    /** 级别权重。未知级别按 INFO —— 安全侧是按"更不容易惊动人"算 */
    public static int levelRank(String level) {
        if (level == null) {
            return LEVEL_RANK.get("INFO");
        }
        return LEVEL_RANK.getOrDefault(level.trim().toUpperCase(), LEVEL_RANK.get("INFO"));
    }

    // ================================================================
    // 规则覆盖自检
    // ================================================================

    /**
     * 故意不配规则的事件类型。
     *
     * <p>{@code ETL_DONE}：每批抽取成功都通知＝每天几十条噪音，成功不必报。
     * 这是产品决定而不是漏项，所以自检必须把它排除在外 ——
     * 否则启动日志里常驻一条假的"缺规则"告警，真缺的那天就没人看了。
     */
    static final Set<String> NO_RULE_BY_DESIGN = Set.of("ETL_DONE");

    /**
     * 事件接线与规则覆盖的现状。
     *
     * <p><b>为什么要有这个东西</b>：{@link #emit} 在 {@code rules.isEmpty()} 时
     * 只往 note 里写一句就返回 —— 调用点接好了线、接口 200、任务状态正确，
     * 就是没有任何人收到通知。这类"静默失败"在本批真的发生过（出包失败零通知）。
     * 把它做成可查询的状态，比事后翻日志快得多。
     *
     * <p>两段：{@code missingRules}（已接线但无启用规则，排除 {@link #NO_RULE_BY_DESIGN}）
     * 与 {@code rulesByEvent}（每种事件有几条启用规则）。DB 不可用时
     * {@code degraded=true} + {@code note}，<b>不抛异常</b>。
     */
    public Map<String, Object> ruleCoverage() {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Integer> byEvent = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        out.put("missingRules", missing);
        try {
            for (Map<String, Object> r : jdbc().queryForList(
                    "SELECT event_type, COUNT(*) AS c FROM " + db + ".job_notify_rule"
                            + " WHERE del_flag = '0' AND enabled = '1' GROUP BY event_type")) {
                String type = str(r.get("event_type"));
                if (!isBlank(type)) {
                    byEvent.put(type, num(r.get("c")));
                }
            }
        } catch (DataAccessException e) {
            out.put("degraded", true);
            out.put("note", "规则表不可读：" + e.getMostSpecificCause().getMessage());
            out.put("rulesByEvent", byEvent);
            return out;
        }
        for (String type : NotifyService.EVENT_TYPES.keySet()) {
            if (byEvent.getOrDefault(type, 0) == 0 && !NO_RULE_BY_DESIGN.contains(type)) {
                missing.add(type);
            }
        }
        out.put("rulesByEvent", byEvent);
        out.put("degraded", false);
        return out;
    }

    /**
     * 启动时把"接了线但无规则"的事件喊出来。
     *
     * <p><b>绝不阻断启动</b>：现场因为一条通知规则没配导致整站起不来，
     * 比漏一条通知严重得多。整块 try/catch，DB 不可用只记 debug。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void checkRuleCoverageOnStartup() {
        try {
            Map<String, Object> r = ruleCoverage();
            if (Boolean.TRUE.equals(r.get("degraded"))) {
                log.debug("规则覆盖自检跳过（DB 不可用）：{}", r.get("note"));
                return;
            }
            Object missing = r.get("missingRules");
            if (missing instanceof List<?> list) {
                for (Object type : list) {
                    log.warn("事件 {} 已接线但无启用规则，接入后不会产生任何通知"
                            + "（见 GET /api/notify/health）", type);
                }
            }
        } catch (Exception e) {
            log.debug("规则覆盖自检失败（不影响启动）：{}", e.toString());
        }
    }

    // ================================================================
    // 统一入口
    // ================================================================

    /**
     * 触发一次事件。业务点只调这一个方法。
     *
     * <p>ctx 保留键：{@code bizType / bizCode / projectCode / topicCode /
     * datasetCode / taskCode / packCode / actor / vars(模板变量)}。
     *
     * <p>ctx 可选键 {@code receiverFallback}：一条规则的收件人<b>一个都没解析出来</b>时，
     * 改用这个串再解析一次（语法与规则里的 {@code receivers} 完全相同）。
     * 不给就不兜底。<b>这是调用方的业务判断，不是配置项</b> ——
     * 只有里程碑逾期用它（发 {@code @admins}），因为"逾期没人管"会一直烂下去，
     * 而"临期没提醒到"最多晚一天知道。
     *
     * @return {@code {ok,eventType,rules,receivers,site,sms,email,skipped,failed,
     *         skippedRules,skippedReceivers,unroutable,note,degraded}}。<b>不抛异常</b>。
     */
    public Map<String, Object> emit(String eventType, Map<String, Object> ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("eventType", eventType);
        out.put("rules", 0);
        out.put("receivers", 0);
        out.put("site", 0);
        out.put("sms", 0);
        out.put("email", 0);
        out.put("skipped", 0);
        out.put("failed", 0);
        out.put("skippedRules", 0);
        out.put("skippedReceivers", 0);
        out.put("unroutable", 0);
        out.put("degraded", false);
        try {
            if (eventType == null || !NotifyService.EVENT_TYPES.containsKey(eventType)) {
                // 不抛：埋点写错事件名时，业务侧不该因为一个通知而失败
                out.put("ok", false);
                out.put("note", "未知事件类型：" + eventType + "（见 /api/notify/event-types）");
                return out;
            }
            Map<String, Object> c = ctx == null ? Map.of() : ctx;
            JdbcTemplate j = jdbc();

            // need_ack 是 034 加的列。老库（脚本未跑）上这条 SELECT 会报 1054，
            // 若任其抛出去，整条通知链会全灭 —— 为了一个"要不要回执"的开关
            // 让"发不发得出去"也一起坏掉，代价完全不对等。故降级重查一次：
            // 缺列时按老的 URGENT 口径判回执，其余照常发。
            List<Map<String, Object>> rules;
            try {
                rules = j.queryForList(
                        "SELECT rule_code, channel_codes, receivers, level, title_template,"
                                + " content_template, dedup_minutes, need_ack FROM " + db + ".job_notify_rule"
                                + " WHERE del_flag = '0' AND enabled = '1' AND event_type = ?"
                                + " ORDER BY sort_no, rule_code", eventType);
            } catch (DataAccessException e) {
                log.warn("规则表缺少 need_ack 列（034_notify.sql 未执行？），"
                        + "本次按「仅 URGENT 需回执」处理: {}", e.getMostSpecificCause().getMessage());
                rules = j.queryForList(
                        "SELECT rule_code, channel_codes, receivers, level, title_template,"
                                + " content_template, dedup_minutes FROM " + db + ".job_notify_rule"
                                + " WHERE del_flag = '0' AND enabled = '1' AND event_type = ?"
                                + " ORDER BY sort_no, rule_code", eventType);
            }
            out.put("rules", rules.size());
            if (rules.isEmpty()) {
                out.put("note", "事件 " + eventType + " 没有启用的规则，本次不产生任何通知");
                return out;
            }

            Counters n = new Counters();
            Set<String> distinct = new LinkedHashSet<>();
            StringBuilder note = new StringBuilder();
            Map<String, String> vars = buildVars(c);
            enrichVars(j, c, vars);

            for (Map<String, Object> rule : rules) {
                String ruleCode = str(rule.get("rule_code"));
                String level = coalesce(str(rule.get("level")), "INFO").toUpperCase();
                List<String> channels = splitCsv(str(rule.get("channel_codes")));
                if (channels.isEmpty()) {
                    n.skippedRules++;
                    append(note, "规则 " + ruleCode + " 未配渠道，跳过");
                    continue;
                }
                if (isDuplicate(j, rule, c, channels)) {
                    n.skippedRules++;
                    append(note, "规则 " + ruleCode + " 命中去重窗口（" + dedupOf(rule) + " 分钟）");
                    continue;
                }

                List<String> receivers = resolveReceivers(j, str(rule.get("receivers")), c, n, note);
                if (receivers.isEmpty()) {
                    // 兜底收件人：由调用方在 ctx 里显式给出（{@code receiverFallback}）。
                    // 语义是「这条规则一个人都没解析出来时，改发给这组人」，
                    // 而不是「再补发一份」—— 所以只在 receivers 为空时生效，
                    // 且与正常解析走同一段代码（占位符、登录名、去重都一致）。
                    // 目前唯一的调用方是 MilestoneScanner：只对逾期（OVERDUE）设它，
                    // 临期（DUE）不设 —— 临期是提醒，发不出去不该升级成全员打扰。
                    String fallback = str(c.get("receiverFallback"));
                    if (!isBlank(fallback)) {
                        receivers = resolveReceivers(j, fallback, c, n, note);
                        if (!receivers.isEmpty()) {
                            append(note, "规则 " + ruleCode + " 未解析出收件人，已按兜底收件人 "
                                    + fallback + " 送达");
                        }
                    }
                }
                if (receivers.isEmpty()) {
                    // A4：ctx 漏传 projectCode 时解析为空 —— 记 skipped，不报错
                    n.skippedRules++;
                    // 「这条规则一个人都没解析出来」才算 unroutable：
                    // 兜底（上面那段）成功送达的不算，否则页面会对着一条
                    // 已经转给管理员的提醒说「未能送达」，反而误导人。
                    // 与 skippedRules 的区别：那个含「未配渠道」「命中去重」
                    // 等正常情况，混在一起就没法只盯「没人收」这一种。
                    n.unroutable++;
                    append(note, "规则 " + ruleCode + " 未解析出收件人");
                    continue;
                }
                distinct.addAll(receivers);

                Map<String, Map<String, Object>> contacts = loadContacts(j, receivers);
                String title = renderTemplate(str(rule.get("title_template")), vars, rule, level);
                String content = renderTemplate(str(rule.get("content_template")), vars, rule, level);
                String actor = coalesce(str(c.get("actor")), "system");
                // 规则级回执开关：need_ack 是 034 加的列，缺列时 map 里没有这个键，
                // isOn(null) 为 false —— 退化回"仅 URGENT 需回执"的老口径
                boolean ruleAck = isOn(rule.get("need_ack"));

                for (String receiver : receivers) {
                    NotifyPrefService.Pref pref = prefs.load(receiver);
                    Map<String, Object> contact = contacts.getOrDefault(receiver, Map.of());
                    for (String rawChannel : channels) {
                        deliver(j, n, receiver, contact, rawChannel, level, title, content,
                                ruleCode, c, actor, pref, ruleAck, note);
                    }
                }
            }

            out.put("receivers", distinct.size());
            out.put("site", n.site);
            out.put("sms", n.sms);
            out.put("email", n.email);
            out.put("smsDryRun", n.smsDryRun);
            out.put("emailDryRun", n.emailDryRun);
            out.put("skipped", n.skipped);
            out.put("failed", n.failed);
            out.put("skippedRules", n.skippedRules);
            out.put("skippedReceivers", n.skippedReceivers);
            // 与 skippedReceivers 分开报：那个数是「解析失败的收件人个数」，
            // 混着「字面登录名不存在」「不支持的占位符」等无所谓的噪音；
            // 这个数专指「@owner 一个人都查不到」，是所有收件人来源里
            // 唯一会让一条提醒彻底没人接的那种，验收要单独看它。
            out.put("unroutable", n.unroutable);
            if (n.smsDryRun > 0 || n.emailDryRun > 0) {
                append(note, "演练模式（未真实外发）：SMS " + n.smsDryRun
                        + " 条 / EMAIL " + n.emailDryRun + " 条，已真实落库但未送达");
            }
            if (note.length() > 0) {
                out.put("note", note.toString());
            }
        } catch (Exception e) {
            // 【红线】任何异常不外泄。出包/抽取/数据集构建不能因为通知逻辑失败而失败
            log.warn("通知投递失败（已忽略，不影响业务）: event={}, err={}", eventType, e.toString(), e);
            out.put("ok", false);
            out.put("degraded", true);
            out.put("note", "通知投递失败：" + e.getMessage() + "（业务动作不受影响）");
        }
        return out;
    }

    // ================================================================
    // 去重
    // ================================================================

    /**
     * 是否落在去重窗口内。
     *
     * <p>{@code dedup_minutes=0} 表示不去重。窗口起点用<b>服务端时刻</b>算，
     * 不用数据库的 {@code NOW()}：两端时区处理不同（见 TopicService 类注释）。
     *
     * <p>按 {@code biz_code} 判重，因为"同一件事重复触发"在业务上等价于
     * "同一个业务对象又报了一次" —— ETL 任务每分钟重试时 taskCode 不变，
     * 出包重生成时 packCode 变而 projectCode 不变，若按 projectCode 去重
     * 会把不同包的通知也吞掉。故 ctx 里的 bizCode 必须由调用方写到"够细"。
     *
     * <p><b>已知限制（先查后插，不是原子操作）</b>：两个实例共用一套库、
     * 且几乎同时触发同一个 bizCode 时，两边都会查到 0 条，于是各插一行 ——
     * 收件人会收到两条同样的通知（第二条还会撞 {@code msg_code} 唯一键，
     * 走 {@link #insertRow} 的 T 后缀重试）。单实例部署不会出现；
     * 若将来上多实例/蓝绿共存，需要改成"插入前二次检查"或给
     * {@code (biz_code, receiver, channel)} 加唯一键。
     *
     * <p><b>运维须知（演示 / 复验时唯一会踩到的坑）</b>：下面这条 SQL 只统计
     * {@code del_flag = '0'} 的行 —— <b>软删的行不计入去重窗口</b>。所以
     * 「彩排过同一个 bizCode，正式演示时再扫却一条通知都不出」是<b>设计正确行为</b>
     * （里程碑两条规则的 {@code dedup_minutes} 都是 1440，即"一天只提醒一次"），
     * 不是坏了。要重演同一个 {@code bizCode}，需先<b>软删上一轮的行</b>：
     * <pre>UPDATE job_notify_message SET del_flag='1' WHERE biz_code='&lt;code&gt;'</pre>
     * （别按 {@code biz_type} 批量删 —— 多实例并行时那里混着别人的数据）。
     * 另换一个课题则天然不受影响：里程碑的 bizCode 是 {@code projectCode:stepKey}，
     * 新课题必有新编码。日常运维不必关心这条：一天只提醒一次本来就是想要的语义。
     */
    private boolean isDuplicate(JdbcTemplate j, Map<String, Object> rule,
                                Map<String, Object> ctx, List<String> channels) {
        int dedup = dedupOf(rule);
        String bizCode = str(ctx.get("bizCode"));
        if (dedup <= 0 || bizCode == null || bizCode.isBlank()) {
            return false;
        }
        Timestamp since = Timestamp.valueOf(LocalDateTime.now().minusMinutes(dedup));
        String bizType = str(ctx.get("bizType"));
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM " + db + ".job_notify_message"
                + " WHERE del_flag = '0' AND biz_code = ? AND create_time >= ?"
                + " AND (biz_type = ? OR biz_type IS NULL) AND channel IN (");
        List<Object> args = new ArrayList<>();
        args.add(bizCode);
        args.add(since);
        args.add(bizType);
        for (int i = 0; i < channels.size(); i++) {
            sql.append(i > 0 ? ",?" : "?");
            args.add(channels.get(i));
        }
        sql.append(")");
        Integer hit = j.queryForObject(sql.toString(), Integer.class, args.toArray());
        return hit != null && hit > 0;
    }

    private static int dedupOf(Map<String, Object> rule) {
        Object v = rule.get("dedup_minutes");
        if (v instanceof Number num) {
            return num.intValue();
        }
        try {
            return v == null ? 0 : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ================================================================
    // 收件人解析
    // ================================================================

    /**
     * 把规则里的 {@code receivers} 串解析成登录名列表。
     *
     * <p>一个占位符一条 SQL，不做逐人查询：{@code @members} 已经是一条 JOIN，
     * 再按人查一次就是 N+1 次往返。
     *
     * <p><b>{@code @owner} 必须做四级回退</b>（D3）：{@code research_project}
     * 的负责人列是 {@code owner_name}（<b>显示名</b>，不是登录名）。
     * 四级依次是：PI 成员的登录名 → {@code job_sys_user.username = owner_name}
     * → {@code display_name = owner_name} → {@code research_project.create_by}。
     * 都取不到就跳过该收件人并记 {@code warn}，<b>不能发一条 receiver 为空的记录</b>
     * —— 那种行永远没人能确认，还会让"未确认数"变成一个永远清不掉的假数字。
     * 一条规则最终一个人都没解析出来时，{@code unroutable} 累加一次，
     * 供调用方决定是否兜底、也供页面提示"有 N 条没能送达"。
     */
    private List<String> resolveReceivers(JdbcTemplate j, String spec, Map<String, Object> ctx,
                                          Counters n, StringBuilder note) {
        Set<String> out = new LinkedHashSet<>();
        if (spec == null || spec.isBlank()) {
            append(note, "规则未配收件人");
            return List.of();
        }
        String projectCode = str(ctx.get("projectCode"));
        for (String token : spec.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            try {
                if (PH_ADMINS.equalsIgnoreCase(t)) {
                    out.addAll(queryUsernames(j,
                            "SELECT username FROM " + db + ".job_sys_user"
                                    + " WHERE del_flag = '0' AND role = 'ADMIN'"));
                } else if (PH_MEMBERS.equalsIgnoreCase(t)) {
                    if (isBlank(projectCode)) {
                        append(note, "@members 缺少 projectCode，已跳过");
                        n.skippedReceivers++;
                        continue;
                    }
                    out.addAll(queryUsernames(j,
                            "SELECT m.username FROM " + db + ".research_project_member m"
                                    + " JOIN " + db + ".job_sys_user u"
                                    + "   ON u.username = m.username AND u.del_flag = '0'"
                                    + " WHERE m.project_code = ? AND m.del_flag = '0'",
                            projectCode));
                } else if (PH_OWNER.equalsIgnoreCase(t)) {
                    List<String> owners = resolveOwner(j, projectCode);
                    if (owners.isEmpty()) {
                        append(note, "@owner 未解析出负责人（projectCode="
                                + (projectCode == null ? "空" : projectCode) + "），已跳过");
                        n.skippedReceivers++;
                        // 提到 warn：原先记 info，日志级别与后果不匹配 ——
                        // 一条催办没人收，运维在 INFO 里翻不到，用户只会说
                        // 「提醒没来」。带上 bizCode（里程碑是 project:step），
                        // 才能定位到具体是哪一步。
                        log.warn("通知 @owner 未解析出负责人: projectCode={}, bizCode={}, 收件人规则={}",
                                projectCode, str(ctx.get("bizCode")), spec);
                    }
                    out.addAll(owners);
                } else if (t.startsWith("@")) {
                    // 未支持的占位符（如 @patients）不静默：写进 note 让配置者看见
                    append(note, "未支持的收件人占位符：" + t);
                    n.skippedReceivers++;
                } else {
                    // 字面登录名。离职/改名后账号不在，丢弃而不是让整条规则失败
                    List<String> found = queryUsernames(j,
                            "SELECT username FROM " + db + ".job_sys_user"
                                    + " WHERE del_flag = '0' AND username = ?", t);
                    if (found.isEmpty()) {
                        append(note, "收件人不存在，已跳过：" + t);
                        n.skippedReceivers++;
                    }
                    out.addAll(found);
                }
            } catch (DataAccessException e) {
                append(note, "收件人解析失败（" + t + "）：" + e.getMostSpecificCause().getMessage());
                log.warn("通知收件人解析失败: token={}, err={}", t, e.getMessage());
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * {@code @owner} 四级回退。
     *
     * <p>见方法上方说明（D3）。四条 SQL 都只取一行以内，且都要求
     * {@code job_sys_user.del_flag='0'} —— 负责人的账号被停用后就不该再收通知。
     *
     * <p><b>第四级 {@code research_project.create_by} 是「最后一个知道这事的人」</b>：
     * 前三级都落空说明这个课题既没配 PI 成员、{@code owner_name} 也填成了
     * 名字（或填了个没开账号的人名）。此时建课题的人仍在平台上，
     * 催办发给他比发不出去好 —— 他至少能把成员配上。
     * 这一级不能挪到前面：建课题的人常常是研究生或科研科干事，
     * 课题真正的负责人是 PI，先发给建课题的人等于把提醒发错了人。
     *
     * <p>取不到就返回空，由调用方决定兜底（里程碑逾期会退到 {@code @admins}）；
     * <b>绝不发一条 receiver 为空的记录</b>。
     */
    private List<String> resolveOwner(JdbcTemplate j, String projectCode) {
        if (isBlank(projectCode)) {
            return List.of();
        }
        List<String> pi = queryUsernames(j,
                "SELECT m.username FROM " + db + ".research_project_member m"
                        + " JOIN " + db + ".job_sys_user u ON u.username = m.username AND u.del_flag = '0'"
                        + " WHERE m.project_code = ? AND m.del_flag = '0' AND m.member_role = 'PI'",
                projectCode);
        if (!pi.isEmpty()) {
            return pi;
        }
        List<String> byUsername = queryUsernames(j,
                "SELECT u.username FROM " + db + ".research_project p"
                        + " JOIN " + db + ".job_sys_user u"
                        + "   ON u.username = p.owner_name AND u.del_flag = '0'"
                        + " WHERE p.project_code = ? AND p.del_flag = '0'", projectCode);
        if (!byUsername.isEmpty()) {
            return byUsername;
        }
        List<String> byDisplayName = queryUsernames(j,
                "SELECT u.username FROM " + db + ".research_project p"
                        + " JOIN " + db + ".job_sys_user u"
                        + "   ON u.display_name = p.owner_name AND u.del_flag = '0'"
                        + " WHERE p.project_code = ? AND p.del_flag = '0'", projectCode);
        if (!byDisplayName.isEmpty()) {
            return byDisplayName;
        }
        // 第四级：建课题的人。create_by 是登录名（不是显示名），
        // 故与第二级同一条连接条件；但第二级要求 owner_name 恰好等于
        // 某个登录名，这里与 owner_name 无关，一定能落到「谁建的」。
        return queryUsernames(j,
                "SELECT u.username FROM " + db + ".research_project p"
                        + " JOIN " + db + ".job_sys_user u"
                        + "   ON u.username = p.create_by AND u.del_flag = '0'"
                        + " WHERE p.project_code = ? AND p.del_flag = '0'", projectCode);
    }

    private List<String> queryUsernames(JdbcTemplate j, String sql, Object... args) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> r : j.queryForList(sql, args)) {
            String u = str(r.get("username"));
            if (!isBlank(u)) {
                out.add(u);
            }
        }
        return out;
    }

    /** 联系方式一次补齐：一人一条 SQL 就是 N+1 */
    private Map<String, Map<String, Object>> loadContacts(JdbcTemplate j, List<String> receivers) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (receivers.isEmpty()) {
            return out;
        }
        StringBuilder sql = new StringBuilder("SELECT username, mobile, email FROM " + db
                + ".job_sys_user WHERE del_flag = '0' AND username IN (");
        for (int i = 0; i < receivers.size(); i++) {
            sql.append(i > 0 ? ",?" : "?");
        }
        sql.append(")");
        try {
            for (Map<String, Object> r : j.queryForList(sql.toString(), receivers.toArray())) {
                out.put(str(r.get("username")), r);
            }
        } catch (DataAccessException e) {
            // mobile/email 是 034 加的列：漏跑脚本时按"无联系方式"处理，
            // 让外发渠道落 SKIPPED:'无手机号'，而不是整条通知发不出去
            log.warn("联系方式读取失败（按无联系方式处理）: {}", e.getMessage());
        }
        return out;
    }

    // ================================================================
    // 投递
    // ================================================================

    /**
     * 单个（收件人 × 渠道）的一次投递。
     *
     * <p>偏好判定顺序即语义顺序，不要合并：
     * <ol>
     *   <li>渠道被用户关闭 → <b>不产生行</b>（连 SKIPPED 都不产生）；</li>
     *   <li>免打扰 → 产生行，SKIPPED + '免打扰时段'；</li>
     *   <li>低于级别下限 → 产生行，SKIPPED + '低于级别下限'；</li>
     *   <li>渠道未实现 → SKIPPED + '渠道未实现'；</li>
     *   <li>否则调渠道实现；实现内部若失败，落 FAILED 并带原因。</li>
     * </ol>
     * SITE 恒不被 2、3 影响：站内信是留痕底线。
     */
    private void deliver(JdbcTemplate j, Counters n, String receiver, Map<String, Object> contact,
                         String rawChannel, String level, String title, String content,
                         String ruleCode, Map<String, Object> ctx, String actor,
                         NotifyPrefService.Pref pref, boolean ruleAck, StringBuilder note) {
        String channel = rawChannel == null ? "" : rawChannel.trim().toUpperCase();
        if (channel.isEmpty()) {
            return;
        }
        if (!pref.channelEnabled(channel)) {
            // 用户明确关了该渠道：不产生行。产生 SKIPPED 行会让人以为"系统想发但失败了"
            return;
        }
        ChannelSender sender = senders.get(channel);
        ChannelSender.Result result;
        if (pref.unreadable() && !SiteChannelSender.CODE.equals(channel)) {
            // 【fail-closed】偏好表读不到时不能按"全开"外发：免打扰与级别下限都已失效，
            // 半夜发短信比不发贵得多。站内不受影响（留痕底线）。
            // 必须落 SKIPPED 行：用户问"为什么没收到短信"时要能回答。
            result = ChannelSender.Result.skipped("通知偏好不可读，已抑制外发");
        } else if (!SiteChannelSender.CODE.equals(channel)
                && NotifyPrefService.inQuietHours(pref.quietStart(), pref.quietEnd(),
                LocalDateTime.now())) {
            result = ChannelSender.Result.skipped("免打扰时段");
        } else if (!SiteChannelSender.CODE.equals(channel)
                && levelRank(level) < levelRank(pref.minLevel())) {
            result = ChannelSender.Result.skipped("低于级别下限");
        } else if (sender == null) {
            result = ChannelSender.Result.skipped("渠道未实现：" + channel);
        } else {
            try {
                result = sender.send(new ChannelSender.Target(receiver,
                        str(contact.get("mobile")), str(contact.get("email")), title, content));
            } catch (Exception e) {
                // 一条渠道失败只让本渠道 FAILED，不影响其余渠道
                log.warn("渠道 {} 投递异常（该渠道计失败，其余渠道继续）: {}", channel, e.toString());
                result = ChannelSender.Result.failed("投递异常：" + e.getMessage());
            }
            if (result == null) {
                result = ChannelSender.Result.failed("渠道未返回结果");
            }
        }

        // 回执判定：规则开了 need_ack，或者级别是 URGENT。两者取或，不是二选一 ——
        // 老规则不填 need_ack 时行为必须与改动前完全一致（URGENT 仍强制需要）；
        // 而「成员变更」这类要回执却不该被提到 URGENT 的规则，靠规则开关拿到回执。
        // 仍然只对站内渠道置 1：短信/邮件没有"确认"这个动作。
        boolean ackRequired = (ruleAck || "URGENT".equals(level))
                && SiteChannelSender.CODE.equals(channel);
        String needAck = ackRequired ? "1" : "0";
        boolean inserted = insertRow(j, receiver, channel, title, content, level,
                str(ctx.get("bizType")), str(ctx.get("bizCode")), result, needAck, actor, ruleCode);
        switch (result.status()) {
            // DRY_RUN 必须与 SENT 分开计数：演练模式没有真的外发，
            // 汇总里混进 sms 会让人以为"通知已发出去"，这是最贵的一种误判。
            case "SENT" -> {
                if ("SMS".equals(channel)) {
                    n.sms++;
                } else if ("EMAIL".equals(channel)) {
                    n.email++;
                } else if (SiteChannelSender.CODE.equals(channel)) {
                    n.site++;
                }
            }
            case "DRY_RUN" -> {
                if ("SMS".equals(channel)) {
                    n.smsDryRun++;
                } else if ("EMAIL".equals(channel)) {
                    n.emailDryRun++;
                } else if (SiteChannelSender.CODE.equals(channel)) {
                    n.site++;
                }
            }
            case "SKIPPED" -> n.skipped++;
            default -> n.failed++;
        }
        if (!inserted) {
            n.failed++;
            append(note, "落库失败：" + channel + " / " + receiver);
        }
    }

    /**
     * 落一行投递记录。
     *
     * <p>{@code msg_code} 唯一，故撞车要重试一次（用时间戳后缀）。
     * 撞车在并发触发时真的会发生：COUNT 出来的序号在两个请求里可能相同。
     * 直接失败会让通知静默丢失，而通知丢失比多一次查询贵得多。
     *
     * @return true 已落库
     */
    private boolean insertRow(JdbcTemplate j, String receiver, String channel, String title,
                              String content, String level, String bizType, String bizCode,
                              ChannelSender.Result result, String needAck, String actor,
                              String ruleCode) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        String detail = result.detail() == null ? "" : result.detail();
        if (detail.length() > 900) {
            detail = detail.substring(0, 900) + "…";
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            String code = attempt == 0 ? nextMsgCode(j)
                    : "N-" + LocalDate.now().format(DAY) + "-T" + (System.currentTimeMillis() % 1000000);
            try {
                j.update("INSERT INTO " + db + ".job_notify_message"
                                + " (msg_code, receiver, title, content, level, channel, biz_type,"
                                + " biz_code, read_flag, send_status, sent_time, send_detail,"
                                + " need_ack, ack_flag, create_by, create_time)"
                                + " VALUES (?,?,?,?,?,?,?,?,'0',?,?,?,?,'0',?,?)",
                        code, receiver, clip(title, 200), clip(content, 2000), level, channel,
                        bizType, clip(bizCode, 128), result.status(), now,
                        "[" + ruleCode + "] " + detail, needAck, actor, now);
                return true;
            } catch (DataAccessException e) {
                log.warn("通知落库失败（第 {} 次）: channel={}, receiver={}, err={}",
                        attempt + 1, channel, receiver, e.getMostSpecificCause().getMessage());
            }
        }
        return false;
    }

    private String nextMsgCode(JdbcTemplate j) {
        String head = "N-" + LocalDate.now().format(DAY) + "-";
        Integer base = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_notify_message"
                + " WHERE msg_code LIKE ?", Integer.class, head + "%");
        int seq = (base == null ? 0 : base) + 1;
        for (int i = 0; i < 50; i++) {
            String candidate = head + String.format("%04d", seq);
            Integer taken = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_notify_message"
                    + " WHERE msg_code = ?", Integer.class, candidate);
            if (taken == null || taken == 0) {
                return candidate;
            }
            seq++;
        }
        return head + (System.currentTimeMillis() % 100000);
    }

    // ================================================================
    // 模板与工具
    // ================================================================

    /**
     * 模板变量。
     *
     * <p>ctx 里的标量键直接进变量表（调用方不必再包一层 {@code vars}），
     * 嵌套 map 只认 {@code vars} 一项。{@code #time#} 一律由引擎补，
     * 调用方不需要为"现在几点"传值 —— 传了就一定是客户端时钟。
     */
    static Map<String, String> buildVars(Map<String, Object> ctx) {
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("time", LocalDateTime.now().format(SHORT_TIME));
        if (ctx == null) {
            return vars;
        }
        for (Map.Entry<String, Object> e : ctx.entrySet()) {
            Object v = e.getValue();
            if (v == null || v instanceof Map || v instanceof Iterable) {
                continue;
            }
            vars.put(e.getKey(), String.valueOf(v));
        }
        Object nested = ctx.get("vars");
        if (nested instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    vars.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        }
        return vars;
    }

    /**
     * 渲染标题/正文。模板为空时退化成"事件类型 + 业务对象"，不留空标题：
     * 一条没有标题的通知在列表里就是一格空白，用户无法判断要不要点进去。
     */
    private static String renderTemplate(String template, Map<String, String> vars,
                                         Map<String, Object> rule, String level) {
        if (template == null || template.isBlank()) {
            return "通知（" + level + "）" + coalesce(str(rule.get("rule_code")), "");
        }
        // 不做 XML 转义：这一层是给人看的纯文本，转义会把 "PaO2<60" 变成实体
        return NotifyService.render(template, vars, false);
    }

    /**
     * 把 ctx 里只有编码的业务对象补成"有名字"的模板变量。
     *
     * <p><b>为什么需要这一步</b>：030 种下的规则模板写的是
     * 「研究包出包完成：#projectName#」、「数据集已就绪：#datasetName#」——
     * 而触发点上能拿到手的只有 {@code packId}/{@code datasetCode}。
     * 没有这一层，用户收到的正文会原样显示 {@code #projectName#}
     * （引擎刻意保留未定义占位符，便于发现拼错），观感就是"通知是坏的"。
     *
     * <p>最多两条小查询，且只在 ctx 带 {@code datasetCode}/{@code projectCode}
     * 时执行；取不到就不补，模板照旧原样保留占位符，不静默替换成空串。
     * 只补<b>尚未存在</b>的键：调用方显式传入的值优先。
     */
    private void enrichVars(JdbcTemplate j, Map<String, Object> ctx, Map<String, String> vars) {
        String datasetCode = str(ctx.get("datasetCode"));
        String projectCode = str(ctx.get("projectCode"));
        try {
            if (!isBlank(datasetCode)) {
                List<Map<String, Object>> rows = j.queryForList(
                        "SELECT d.dataset_name, d.project_code, p.project_name FROM " + db
                                + ".research_dataset d LEFT JOIN " + db + ".research_project p"
                                + " ON p.project_code = d.project_code AND p.del_flag = '0'"
                                + " WHERE d.dataset_code = ?", datasetCode);
                if (!rows.isEmpty()) {
                    Map<String, Object> r = rows.get(0);
                    putIfAbsent(vars, "datasetName", str(r.get("dataset_name")));
                    putIfAbsent(vars, "projectCode", str(r.get("project_code")));
                    putIfAbsent(vars, "projectName", str(r.get("project_name")));
                    projectCode = coalesce(str(r.get("project_code")), projectCode);
                }
            }
            if (!isBlank(projectCode) && (!vars.containsKey("projectName")
                    || !vars.containsKey("projectCode"))) {
                List<Map<String, Object>> rows = j.queryForList(
                        "SELECT project_code, project_name, owner_name FROM " + db
                                + ".research_project WHERE del_flag = '0' AND project_code = ?",
                        projectCode);
                if (!rows.isEmpty()) {
                    Map<String, Object> r = rows.get(0);
                    putIfAbsent(vars, "projectCode", str(r.get("project_code")));
                    putIfAbsent(vars, "projectName", str(r.get("project_name")));
                    putIfAbsent(vars, "ownerName", str(r.get("owner_name")));
                }
            }
        } catch (DataAccessException e) {
            // 补名字失败不影响投递：模板里保留占位符，比整条通知不发好
            log.debug("通知模板变量补充失败（不影响投递）: {}", e.getMessage());
        }
    }

    private static void putIfAbsent(Map<String, String> vars, String key, String value) {
        if (value != null && !vars.containsKey(key)) {
            vars.put(key, value);
        }
    }

    private static List<String> splitCsv(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String part : raw.split(",")) {
            String p = part.trim().toUpperCase();
            if (!p.isEmpty() && !out.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static void append(StringBuilder note, String line) {
        if (note.length() > 0) {
            note.append("；");
        }
        note.append(line);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** {@code '1'} / {@code 1} / {@code true} / {@code 'Y'} 都算开；null 算关 */
    private static boolean isOn(Object v) {
        if (v instanceof Number n) {
            return n.intValue() == 1;
        }
        String s = str(v);
        return s != null && ("1".equals(s.trim()) || "true".equalsIgnoreCase(s.trim())
                || "Y".equalsIgnoreCase(s.trim()));
    }

    private static int num(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? 0 : Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String coalesce(String a, String b) {
        return a == null || a.isEmpty() ? b : a;
    }

    /** 一次 emit 内的计数。用可变小对象，避免八个 int 在方法间来回传 */
    private static final class Counters {
        int site;
        int sms;
        int email;
        /** 演练模式命中数：落库但未真实外发，与 {@code sms}/{@code email} 分开 */
        int smsDryRun;
        int emailDryRun;
        int skipped;
        int failed;
        int skippedRules;
        int skippedReceivers;
        /** 规则最终没解析出任何收件人的次数（含兜底后仍为空） */
        int unroutable;
    }
}
