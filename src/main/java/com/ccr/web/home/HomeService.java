package com.ccr.web.home;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.auth.RolePolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 首页三件套：个人偏好、保存的检索条件、管理员运营内容；外加「我的课题」
 * 与「推荐课题」两块读取。
 *
 * <p><b>为什么首页要单独一个 Service</b>：首页一次要拼五块内容（横幅、运营位、
 * 我的课题、推荐、KPI 下移），其中三块来自新表。把它们塞进
 * {@code ResearchQueryService}（那已经是本仓库最大的读服务）会让
 * 「首页慢」与「队列检索慢」混在同一个类里，排查时无从分辨。
 *
 * <p><b>时间口径</b>：一律用 {@code Timestamp.valueOf(LocalDateTime.now())}
 * 显式比较，不用数据库的 {@code NOW()} —— 两种库的时区处理不同，
 * 而首页的"生效中/已过期"是用户唯一会盯着看的判断。
 *
 * <p><b>降级策略</b>：新表缺失时返回空结构 + {@code degraded:true} + 一句
 * "请确认 033_home.sql 已执行"，HTTP 仍是 200。<b>绝不 500</b> ——
 * 少跑一份脚本的表现不该是"首页打不开"，那会让人以为系统坏了。
 */
@Service
public class HomeService {

    private static final Logger log = LoggerFactory.getLogger(HomeService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 首页卡片 key 字典。前端隐藏卡片、后端校验都用这一份。
     *
     * <p>放常量而不是散在 Controller：隐藏卡片要与"不发请求"一一对应，
     * 拼错一个 key 会让卡片照常发请求（只是不渲染），而网络面板里看不出来。
     */
    public static final List<String> CARD_KEYS = List.of(
            "ANNOUNCE", "PROMO", "MY_PROJECTS", "RECOMMEND", "KPI", "TREND");

    /** 默认落点允许的页面 key，必须与 {@code CCR.NAV} 的 key 集合一致 */
    public static final List<String> DEFAULT_PAGES = List.of(
            "dashboard", "cohort", "datasets", "variables", "topics", "projects",
            "baseline", "charts", "pack", "etl", "quality", "notify", "admin", "settings");

    /** 检索条件的所属页面，五值封闭 */
    public static final List<String> SEARCH_TYPES = List.of(
            "cohort", "projects", "datasets", "quality", "etl");

    /** 运营内容类型，三值封闭 */
    public static final List<String> CONTENT_TYPES = List.of("ANNOUNCE", "HOT", "KEY_PROJECT");

    /** 首页公告最多显示几条。多了会把"我的课题"挤到首屏之外 */
    private static final int ANNOUNCE_LIMIT = 3;

    /**
     * 运营内容标题上限（字符数）。
     *
     * <p>比库里的 VARCHAR(200) 更紧：那个是"能存多少"，这个是"横幅一行放得下多少"。
     * 在这里挡住，用户看到的是"标题最多 100 字"，而不是 DM 侧的截断错误。
     */
    static final int TITLE_MAX = 100;

    /**
     * 运营内容正文上限（字符数，防御性）。
     *
     * <p>列类型已是 TEXT/CLOB，真正限制长度的是"首页卡片能不能看"。
     * 20000 字足够放一篇完整的通知，又不至于让人把论文正文贴进来把页面撑爆。
     */
    static final int BODY_MAX = 20000;

    private final DataSourceRegistry registry;
    private final String db;

    public HomeService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 个人偏好
    // ================================================================

    /** 读偏好。无记录返默认值，不 404 —— 每个新账号都该有首页 */
    public Map<String, Object> prefs(String username) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT default_page, pinned_projects, hidden_cards, focus_topics"
                            + " FROM " + db + ".job_home_pref"
                            + " WHERE username = ? AND del_flag = '0'", username);
            if (rows.isEmpty()) {
                out.put("defaultPage", "dashboard");
                out.put("pinnedProjects", List.of());
                out.put("hiddenCards", List.of());
                out.put("focusTopics", List.of());
                out.put("note", "尚未保存过偏好，当前为默认首页");
            } else {
                Map<String, Object> r = rows.get(0);
                out.put("defaultPage", coalesce(str(r.get("default_page")), "dashboard"));
                out.put("pinnedProjects", splitCsv(str(r.get("pinned_projects"))));
                out.put("hiddenCards", splitCsv(str(r.get("hidden_cards"))));
                out.put("focusTopics", splitCsv(str(r.get("focus_topics"))));
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("首页偏好读取失败：{}", e.getMessage());
            out.put("defaultPage", "dashboard");
            out.put("pinnedProjects", List.of());
            out.put("hiddenCards", List.of());
            out.put("focusTopics", List.of());
            out.put("degraded", true);
            out.put("note", degradeNote("首页偏好表不可读：", e));
        }
        out.put("cardKeys", CARD_KEYS);
        out.put("defaultPages", DEFAULT_PAGES);
        return out;
    }

    /**
     * 保存偏好（UPSERT）。
     *
     * <p><b>先 UPDATE 再判 0 行才 INSERT</b>：{@code uq_job_home_pref_username}
     * 不含 {@code del_flag}，软删过的行仍占唯一键。直接 INSERT 会撞键抛 500，
     * 而症状是"清空过偏好之后再也存不进去"。
     *
     * <p>只有显式传入的字段才更新：页面上"我的偏好"分三组（外观/置顶/关注），
     * 用户在某一组点保存时不该把另外两组清空。
     */
    public Map<String, Object> savePrefs(String username, Map<String, Object> body, String actor) {
        JdbcTemplate j = jdbc();
        Map<String, Object> cur;
        try {
            cur = prefs(username);
            if (Boolean.TRUE.equals(cur.get("degraded"))) {
                return fail("首页偏好表不可读，无法保存：" + cur.get("note"));
            }
        } catch (Exception e) {
            return fail("首页偏好表不可读，无法保存：" + e.getMessage());
        }

        String defaultPage = cur.get("defaultPage") == null ? "dashboard"
                : String.valueOf(cur.get("defaultPage"));
        if (body != null && body.containsKey("defaultPage")) {
            String v = trim(str(body, "defaultPage"));
            if (v == null || !DEFAULT_PAGES.contains(v)) {
                return fail("默认落点不合法：" + v + "（可选：" + String.join("/", DEFAULT_PAGES) + "）");
            }
            defaultPage = v;
        }

        List<String> pinned = pickList(body, "pinnedProjects",
                (List<?>) cur.getOrDefault("pinnedProjects", List.of()));
        if (pinned.size() > 5) {
            // 上限 5 条与列宽 1000 是一体的：超过 5 条串会超长被截断，
            // 而截断后的编码是坏的（半个编码），点了会 404
            return fail("置顶课题最多 5 个，当前 " + pinned.size() + " 个");
        }
        List<String> hidden = pickList(body, "hiddenCards",
                (List<?>) cur.getOrDefault("hiddenCards", List.of()));
        for (String h : hidden) {
            if (!CARD_KEYS.contains(h)) {
                return fail("未知的卡片 key：" + h + "（可选：" + String.join("/", CARD_KEYS) + "）");
            }
        }
        List<String> focus = pickList(body, "focusTopics",
                (List<?>) cur.getOrDefault("focusTopics", List.of()));

        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            upsertPrefs(j, username, defaultPage, joinCsv(pinned), joinCsv(hidden),
                    joinCsv(focus), actor, now);
        } catch (DataAccessException e) {
            if (!concurrentConflict(e)) {
                return fail("保存失败：" + e.getMessage());
            }
            // 并发双击：两个请求都 UPDATE 0 行，都去 INSERT ——
            // 一方撞唯一键或下一轮 InnoDB 死锁。冲突说明对方已经写好，
            // 重试一次即可（这一次 UPDATE 会命中对方的行）。
            try {
                upsertPrefs(j, username, defaultPage, joinCsv(pinned), joinCsv(hidden),
                        joinCsv(focus), actor, now);
            } catch (Exception e2) {
                return fail("保存失败：" + e2.getMessage());
            }
        }
        return ok("偏好已保存");
    }

    /**
     * UPDATE 0 行才 INSERT，两步同一次事务。
     *
     * <p>为什么要事务：这不是"一条 UPDATE 一条 INSERT"的问题，而是
     * "复活软删行"与"新插入"必须原子 —— 中途失败会让唯一键被一行
     * {@code del_flag='1'} 的孤儿占住，症状是"偏好再也存不进去"。
     *
     * <p>为什么不用 {@code @Transactional}：本工程的数据源由
     * {@code DataSourceRegistry} 自持 Hikari 池，没有暴露成 Spring Bean，
     * 容器里没有 {@code PlatformTransactionManager}，注解会静默失效（比不加更糟）。
     * 故显式建一个只作用于本次调用的 TransactionTemplate。
     */
    private void upsertPrefs(JdbcTemplate j, String username, String defaultPage,
                             String pinned, String hidden, String focus,
                             String actor, Timestamp now) {
        tx().executeWithoutResult(status -> {
            int n = j.update("UPDATE " + db + ".job_home_pref SET default_page = ?,"
                            + " pinned_projects = ?, hidden_cards = ?, focus_topics = ?,"
                            + " del_flag = '0', del_time = NULL, update_by = ?, update_time = ?"
                            + " WHERE username = ?",
                    defaultPage, pinned, hidden, focus, actor, now, username);
            if (n == 0) {
                j.update("INSERT INTO " + db + ".job_home_pref"
                                + " (username, default_page, pinned_projects, hidden_cards, focus_topics,"
                                + " del_flag, create_by, create_time)"
                                + " VALUES (?,?,?,?,?,'0',?,?)",
                        username, defaultPage, pinned, hidden, focus, actor, now);
            }
        });
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(new DataSourceTransactionManager(registry.getResearch()));
    }

    /**
     * 是否属于「重试一次就好」的并发冲突。
     *
     * <p>不能只捕获 {@link DuplicateKeyException}：实测并发保存时真正抛出来的
     * 可能是 InnoDB 死锁（{@code DeadlockLoserDataAccessException}）——
     * 两个事务都先 UPDATE 再 INSERT，加锁顺序相反。两者都必须回退重试，
     * 否则用户看到"点了保存却报错，但数据其实已经存进去了"。
     */
    private static boolean concurrentConflict(DataAccessException e) {
        return e instanceof DuplicateKeyException
                || e instanceof org.springframework.dao.ConcurrencyFailureException
                || e instanceof org.springframework.dao.TransientDataAccessException;
    }

    // ================================================================
    // 首页横幅（URGENT 待确认）
    // ================================================================

    /**
     * URGENT 待回执横幅。
     *
     * <p>只取 {@code need_ack='1' AND ack_flag='0' AND channel='SITE'} 且是自己的行。
     * 这三个条件缺一不可：少了 channel 会把短信行算进来（而短信没有"确认"动作，
     * 那类行永远清不掉）；少了 receiver 会把别人的待办算成我的。
     */
    public Map<String, Object> banner(String username) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT id, title, biz_code, level, create_time FROM " + db
                            + ".job_notify_message WHERE del_flag = '0' AND receiver = ?"
                            + " AND channel = 'SITE' AND need_ack = '1' AND ack_flag = '0'"
                            + " ORDER BY create_time DESC, id DESC", username);
            for (int i = 0; i < rows.size() && i < 5; i++) {
                Map<String, Object> r = rows.get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.get("id"));
                m.put("title", r.get("title"));
                m.put("bizCode", r.get("biz_code"));
                m.put("level", r.get("level"));
                m.put("createTime", ts(r.get("create_time")));
                items.add(m);
            }
            out.put("urgentPending", rows.size());
            out.put("truncated", rows.size() > 5);
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("首页横幅读取失败：{}", e.getMessage());
            out.put("urgentPending", 0);
            out.put("degraded", true);
            out.put("note", "通知表不可读：" + e.getMessage());
        }
        out.put("items", items);
        return out;
    }

    // ================================================================
    // 运营内容（读：全员；写：ADMIN）
    // ================================================================

    /**
     * 首页运营位（当前生效的）。
     *
     * <p><b>过期内容自动不显示，但不报错也不删除</b>：运营内容的价值在
     * "什么时候该出现"，删掉就再也查不到当时发过什么。管理员在
     * {@link #contentAll} 里能看到"已过期"并自行处理。
     */
    public Map<String, Object> content(String role) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> announces = new ArrayList<>();
        List<Map<String, Object>> hots = new ArrayList<>();
        List<Map<String, Object>> keyProjects = new ArrayList<>();
        try {
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            // 角色匹配用 CONCAT(',',roles,',') LIKE '%,X,%'：两端都支持 CONCAT，
            // 而 INSTR/FIND_IN_SET 只有一边支持（FIND_IN_SET 是 MySQL 专有）。
            //
            // 【必须先归一化】role 来自会话，可能是历史值 RESEARCHER。不定向归一的
            // 后果是"给 RA 发的公告，老账号永远看不到" —— 而且看起来一切正常。
            // 归一后又不能只认新值：公告表里可能存着按老值（RESEARCHER）配的行，
            // 所以两个值都匹配。SQL 里参数个数随情况变，故用 StringBuilder 拼。
            String rawRole = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
            String roleKey = RolePolicy.normalize(role);
            List<Object> args = new ArrayList<>();
            StringBuilder sql = new StringBuilder(
                    "SELECT content_code, content_type, title, body, link_url, ref_code,"
                            + " effect_start_time, effect_end_time, sort_no FROM " + db + ".job_home_content"
                            + " WHERE del_flag = '0' AND enabled = '1'"
                            + "   AND (effect_start_time IS NULL OR effect_start_time <= ?)"
                            + "   AND (effect_end_time IS NULL OR effect_end_time > ?)"
                            + "   AND (target_roles IS NULL OR target_roles = ''"
                            + "        OR CONCAT(',', target_roles, ',') LIKE ?");
            args.add(now);
            args.add(now);
            args.add("%," + roleKey + ",%");
            if (!rawRole.isEmpty() && !rawRole.equals(roleKey)) {
                // 老值兼容：管理员当年按 RESEARCHER 配的定向公告
                sql.append(" OR CONCAT(',', target_roles, ',') LIKE ?");
                args.add("%," + rawRole + ",%");
            }
            sql.append(") ORDER BY sort_no, content_code");
            List<Map<String, Object>> rows = jdbc().queryForList(sql.toString(), args.toArray());
            for (Map<String, Object> r : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("contentCode", r.get("content_code"));
                m.put("contentType", r.get("content_type"));
                m.put("title", r.get("title"));
                m.put("body", r.get("body"));
                m.put("linkUrl", r.get("link_url"));
                m.put("refCode", r.get("ref_code"));
                m.put("effectStart", ts(r.get("effect_start_time")));
                m.put("effectEnd", ts(r.get("effect_end_time")));
                m.put("sortNo", r.get("sort_no"));
                switch (String.valueOf(r.get("content_type"))) {
                    case "ANNOUNCE" -> announces.add(m);
                    case "HOT" -> hots.add(m);
                    case "KEY_PROJECT" -> keyProjects.add(m);
                    default -> log.debug("未知运营内容类型，已忽略：{}", r.get("content_type"));
                }
            }
            // 公告按开始时间倒序（新的在上），再截断；其余按 sort_no
            announces.sort((a, b) -> nullToEmpty(str(b.get("effectStart")))
                    .compareTo(nullToEmpty(str(a.get("effectStart")))));
            if (announces.size() > ANNOUNCE_LIMIT) {
                announces = new ArrayList<>(announces.subList(0, ANNOUNCE_LIMIT));
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("首页运营内容读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", degradeNote("首页内容表不可读：", e));
        }
        out.put("announces", announces);
        out.put("hots", hots);
        out.put("keyProjects", keyProjects);
        return out;
    }

    /**
     * 全部运营内容（管理端），含未生效与已过期。
     *
     * <p>行里带 {@code state}（生效中/未开始/已过期）：管理员要知道
     * "我发的那条为什么没人看到"，而三种原因对应的动作完全不同
     * （等生效 / 改时间 / 重新启用）。
     */
    public Map<String, Object> contentAll(String type) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            StringBuilder sql = new StringBuilder("SELECT content_code, content_type, title, body,"
                    + " link_url, ref_code, effect_start_time, effect_end_time, target_roles, enabled,"
                    + " sort_no, create_by, create_time FROM " + db + ".job_home_content"
                    + " WHERE del_flag = '0'");
            List<Object> args = new ArrayList<>();
            if (type != null && !type.isBlank()) {
                sql.append(" AND content_type = ?");
                args.add(type.trim().toUpperCase());
            }
            sql.append(" ORDER BY content_type, sort_no, content_code");
            LocalDateTime now = LocalDateTime.now();
            for (Map<String, Object> r : jdbc().queryForList(sql.toString(), args.toArray())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("contentCode", r.get("content_code"));
                m.put("contentType", r.get("content_type"));
                m.put("title", r.get("title"));
                m.put("body", r.get("body"));
                m.put("linkUrl", r.get("link_url"));
                m.put("refCode", r.get("ref_code"));
                m.put("effectStart", ts(r.get("effect_start_time")));
                m.put("effectEnd", ts(r.get("effect_end_time")));
                m.put("targetRoles", str(r.get("target_roles")));
                m.put("enabled", str(r.get("enabled")));
                m.put("sortNo", r.get("sort_no"));
                m.put("createBy", str(r.get("create_by")));
                m.put("createTime", ts(r.get("create_time")));
                m.put("state", stateOf(r.get("effect_start_time"), r.get("effect_end_time"),
                        str(r.get("enabled")), now));
                rows.add(m);
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("运营内容列表读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", degradeNote("首页内容表不可读：", e));
        }
        out.put("rows", rows);
        out.put("contentTypes", CONTENT_TYPES);
        return out;
    }

    /** 生效状态。停用的内容一律"已停用"，不参与生效期判断 */
    static String stateOf(Object start, Object end, String enabled, LocalDateTime now) {
        if ("0".equals(enabled)) {
            return "已停用";
        }
        if (start instanceof Timestamp s && s.toLocalDateTime().isAfter(now)) {
            return "未开始";
        }
        if (end instanceof Timestamp e && !e.toLocalDateTime().isAfter(now)) {
            return "已过期";
        }
        return "生效中";
    }

    /**
     * 新建或修改运营内容。
     *
     * <p><b>{@code body} 只接受纯文本</b>：本平台没有富文本编辑器，也没有
     * XSS 过滤链。存 HTML 等于让 ADMIN 账号可以直接往所有用户的首页注入脚本 ——
     * 所以这里不做过多的"清洗"，而是明确拒绝：出现标签就报错，
     * 让人知道"这里不支持富文本"，而不是存进去后在某些页面被转义、某些没被转义。
     */
    public Map<String, Object> saveContent(Map<String, Object> body, String actor) {
        if (body == null) {
            return fail("请求体为空");
        }
        String type = coalesce(trim(str(body, "contentType")), "ANNOUNCE").toUpperCase();
        if (!CONTENT_TYPES.contains(type)) {
            return fail("内容类型不合法：" + type + "（可选：" + String.join("/", CONTENT_TYPES) + "）");
        }
        String title = trim(str(body, "title"));
        if (title == null || title.isEmpty()) {
            return fail("标题不能为空");
        }
        if (title.indexOf('<') >= 0) {
            // 与 body 同一条规则：标题同样是纯文本，且它出现在横幅、公告列表、
            // 通知内容里 —— 放行 HTML 等于给 ADMIN 账号留一条注入通道。
            return fail("标题只支持纯文本，不要填 HTML 标签");
        }
        // 长度上限必须有，而且必须在这里给：MySQL 侧 VARCHAR(200) 超长会报
        // Data too long（还算能看懂），DM 侧 VARCHAR 按字节计、报的是截断类错误
        // （-6169 之类），现场看到的是"保存失败：数据截断"，根本不知道是标题太长。
        // 100 是按首页一行横幅的显示宽度定的，比库里 200 更紧 —— 上限取的是
        // "能用"而不是"能存"。
        String text = trim(str(body, "body"));
        if (text != null && text.indexOf('<') >= 0) {
            return fail("正文只支持纯文本，不要填 HTML 标签");
        }
        String lenError = checkTextLength(title, text);
        if (lenError != null) {
            return fail(lenError);
        }
        String linkUrl = trim(str(body, "linkUrl"));
        if (linkUrl != null && !linkUrl.isEmpty()
                && !(linkUrl.startsWith("/") || linkUrl.startsWith("/app/"))) {
            // 只允许站内相对路径：首页横幅里放一个外链，等于给钓鱼留了口子
            return fail("跳转地址只支持站内相对路径（以 / 开头）");
        }
        String code = trim(str(body, "contentCode"));
        Timestamp start = tsOrNull(str(body, "effectStart"));
        Timestamp end = tsOrNull(str(body, "effectEnd"));
        if (start != null && end != null && !end.after(start)) {
            return fail("失效时间必须晚于生效时间");
        }
        // joinCsv 对空列表返回 null（不是 ""）：null 在 033 schema 里表示
        // "面向所有人"，这是既定语义。所以只能在这里判空，
        // 不能改 joinCsv —— 它在 savePrefs 里给 pinned/hidden/focus 用，
        // 那里 null 同样代表"这一项没有值"，改成 "" 会让 "SET 字段 = ''" 与
        // "字段为 NULL" 的语义分叉。
        String rolesCsv = joinCsv(pickList(body, "targetRoles", List.of()));
        String roles = rolesCsv == null ? null : rolesCsv.toUpperCase();
        boolean enabled = truthy(body.get("enabled"), true);
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        JdbcTemplate j = jdbc();
        try {
            if (code == null || code.isEmpty()) {
                code = nextContentCode(j);
                j.update("INSERT INTO " + db + ".job_home_content"
                                + " (content_code, content_type, title, body, link_url, ref_code,"
                                + " effect_start_time, effect_end_time, target_roles, enabled,"
                                + " sort_no, create_by, create_time)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        code, type, title, text, emptyToNull(linkUrl), trim(str(body, "refCode")),
                        start, end, emptyToNull(roles), enabled ? "1" : "0",
                        num(body.get("sortNo"), 100), actor, now);
            } else {
                int n = j.update("UPDATE " + db + ".job_home_content SET content_type = ?,"
                                + " title = ?, body = ?, link_url = ?, ref_code = ?, effect_start_time = ?,"
                                + " effect_end_time = ?, target_roles = ?, enabled = ?, sort_no = ?,"
                                + " update_by = ?, update_time = ? WHERE content_code = ? AND del_flag = '0'",
                        type, title, text, emptyToNull(linkUrl), trim(str(body, "refCode")),
                        start, end, emptyToNull(roles), enabled ? "1" : "0",
                        num(body.get("sortNo"), 100), actor, now, code);
                if (n == 0) {
                    return fail("内容不存在：" + code);
                }
            }
        } catch (Exception e) {
            return fail("保存失败：" + e.getMessage());
        }
        Map<String, Object> r = ok("已保存运营内容：" + code);
        r.put("contentCode", code);
        return r;
    }

    /**
     * 运营内容文本长度校验。
     *
     * <p>抽成纯函数是为了能被单测钉住边界（100 通过 / 101 拒绝、20000 通过 /
     * 20001 拒绝）：这两条上限存在的唯一理由是「别让库层的截断错误顶到用户脸上」，
     * 而库层错误在不同方言上长得完全不一样，写不出可移植的断言。
     *
     * @param title 标题（已 trim）
     * @param text  正文（已 trim，可为 null）
     * @return 错误文案；{@code null} 表示通过
     */
    static String checkTextLength(String title, String text) {
        if (title != null && title.length() > TITLE_MAX) {
            return "标题最多 " + TITLE_MAX + " 字，当前 " + title.length() + " 字";
        }
        // body 已是 TEXT/CLOB，理论上不必限长；但 20000 字的防御性上限是为了
        // 挡住"把一整篇论文贴进公告"这种操作 —— 正文会原样渲染在首页卡片里，
        // 几十万字会把页面撑爆，而且这种输入八成是贴错框了。
        if (text != null && text.length() > BODY_MAX) {
            return "正文最多 " + BODY_MAX + " 字，当前 " + text.length()
                    + " 字（长文请走「文档」或做成附件）";
        }
        return null;
    }

    public Map<String, Object> deleteContent(String code) {
        try {
            int n = jdbc().update("UPDATE " + db + ".job_home_content SET del_flag = '1',"
                            + " del_time = ? WHERE content_code = ? AND del_flag = '0'",
                    Timestamp.valueOf(LocalDateTime.now()), code);
            return n > 0 ? ok("已删除运营内容：" + code) : fail("内容不存在：" + code);
        } catch (Exception e) {
            return fail("删除失败：" + e.getMessage());
        }
    }

    // ================================================================
    // 我的课题
    // ================================================================

    /**
     * 我的课题：置顶优先（按 {@code pinned_projects} 里的出现顺序），其余按活跃倒序。
     *
     * <p><b>活跃度 = MAX(课题更新时间, 该课题最近一次数据集构建时间)</b>。
     * 只用 {@code research_project.update_time} 会把"天天重建数据集、但没人改课题名"
     * 的课题排到后面 —— 而那恰好是正在推进的课题。
     *
     * <p><b>为什么"我的"包含 owner_name 匹配</b>：{@code research_project.owner_name}
     * 是显示名，与账号表 username 同名不同义（见 TopicService:182 的注）。
     * 只按成员表查会让"我建的课题但我不是成员"消失，而那是建课题时最常见的情形。
     */
    public Map<String, Object> projects(String username, boolean includeAll) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            JdbcTemplate j = jdbc();
            String displayName = displayNameOf(j, username);
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            StringBuilder sql = new StringBuilder(
                    "SELECT p.project_code, p.project_name, p.stage, p.owner_name, p.progress,"
                            + " p.project_status, p.update_time, p.create_time, m.member_role,"
                            + " (SELECT MAX(d.last_build_time) FROM " + db + ".research_dataset d"
                            + "   WHERE d.project_code = p.project_code AND d.del_flag = '0')"
                            + "   AS last_build_time"
                            + " FROM " + db + ".research_project p"
                            + " LEFT JOIN " + db + ".research_project_member m"
                            + "   ON m.project_code = p.project_code AND m.username = ? AND m.del_flag = '0'"
                            + " WHERE p.del_flag = '0'");
            if (!includeAll) {
                sql.append(" AND (m.username IS NOT NULL OR p.owner_name = ?");
                if (displayName != null && !displayName.isBlank()) {
                    sql.append(" OR p.owner_name = ?");
                }
                sql.append(")");
            }
            sql.append(" ORDER BY p.update_time DESC, p.project_code");
            List<Object> args = new ArrayList<>();
            args.add(username);
            if (!includeAll) {
                args.add(username);
                if (displayName != null && !displayName.isBlank()) {
                    args.add(displayName);
                }
            }
            Object pinnedRaw = prefs(username).get("pinnedProjects");
            Set<String> pinned = new LinkedHashSet<>(
                    pinnedRaw instanceof List<?> pl ? toStringList(pl) : List.<String>of());
            List<Map<String, Object>> all = j.queryForList(sql.toString(), args.toArray());
            List<Map<String, Object>> pinnedRows = new ArrayList<>();
            List<Map<String, Object>> rest = new ArrayList<>();
            for (Map<String, Object> r : all) {
                Map<String, Object> m = new LinkedHashMap<>();
                String code = str(r.get("project_code"));
                m.put("projectCode", code);
                m.put("projectName", r.get("project_name"));
                m.put("stage", r.get("stage"));
                m.put("ownerName", r.get("owner_name"));
                m.put("progress", r.get("progress"));
                m.put("projectStatus", r.get("project_status"));
                m.put("memberRole", r.get("member_role"));
                String updateTime = ts(r.get("update_time"));
                String buildTime = ts(r.get("last_build_time"));
                // 活跃度取三者最大：刚建的课题 update_time 可能为空，
                // 只取 update_time 会让新建课题排到最后（用户以为没建成功）
                String createTime = ts(r.get("create_time"));
                m.put("lastActiveTime", later(later(updateTime, buildTime), createTime));
                m.put("lastBuildTime", buildTime);
                m.put("pinned", pinned.contains(code));
                if (pinned.contains(code)) {
                    pinnedRows.add(m);
                } else {
                    rest.add(m);
                }
            }
            // 置顶按串内顺序（用户拖动过的顺序），不按字符串排序
            List<String> order = new ArrayList<>(pinned);
            pinnedRows.sort((a, b) -> Integer.compare(
                    order.indexOf(str(a.get("projectCode"))), order.indexOf(str(b.get("projectCode")))));
            // 非置顶按活跃倒序；活跃时间相同再按编码，保证顺序可复现
            rest.sort((a, b) -> {
                int c = nullToEmpty(String.valueOf(b.get("lastActiveTime")))
                        .compareTo(nullToEmpty(String.valueOf(a.get("lastActiveTime"))));
                return c != 0 ? c : String.valueOf(a.get("projectCode"))
                        .compareTo(String.valueOf(b.get("projectCode")));
            });
            rows.addAll(pinnedRows);
            rows.addAll(rest);
            out.put("degraded", false);
            out.put("note", "活跃度取课题更新时间与该课题最近一次数据集构建时间的较大者");
            log.debug("首页我的课题：用户={} 共{}条（含全量={}）@{}", username, rows.size(), includeAll, now);
        } catch (Exception e) {
            log.warn("我的课题读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", degradeNote("课题表不可读：", e, "015/027 脚本"));
        }
        out.put("rows", rows);
        return out;
    }

    // ================================================================
    // 推荐课题
    // ================================================================

    /**
     * 推荐课题（最多 3 条）。
     *
     * <p>三条规则见 {@link HomeRecommendation}。这里只负责取"判据"：
     * 我的课题、我的主题、我相关的负责人名。取数三条 SQL，不做 N+1 ——
     * 课题量在本系统是千级以内，取全量再在 Java 里算比"每条候选查一次"便宜得多。
     */
    public Map<String, Object> recommendations(String username) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<HomeRecommendation.Item> items = new ArrayList<>();
        try {
            JdbcTemplate j = jdbc();
            String displayName = displayNameOf(j, username);
            Map<String, Object> prefsMap = prefs(username);
            List<String> focus = prefsMap.get("focusTopics") instanceof List<?> l
                    ? toStringList(l) : List.of();

            // 我的课题（与 projects() 同一判据，但这里只需要编码与负责人）
            List<Map<String, Object>> mine = j.queryForList(
                    "SELECT p.project_code, p.owner_name FROM " + db + ".research_project p"
                            + " LEFT JOIN " + db + ".research_project_member m"
                            + "   ON m.project_code = p.project_code AND m.username = ? AND m.del_flag = '0'"
                            + " WHERE p.del_flag = '0' AND (m.username IS NOT NULL OR p.owner_name = ?"
                            + "   OR p.owner_name = ?)", username, username,
                    displayName == null ? username : displayName);
            Set<String> myCodes = new LinkedHashSet<>();
            Set<String> myOwners = new LinkedHashSet<>();
            if (displayName != null && !displayName.isBlank()) {
                myOwners.add(displayName);
            }
            for (Map<String, Object> r : mine) {
                myCodes.add(str(r.get("project_code")));
                if (str(r.get("owner_name")) != null) {
                    myOwners.add(str(r.get("owner_name")));
                }
            }

            // 主题关联：一张小表，全量取
            Map<String, List<String>> topicsByProject = new HashMap<>();
            Set<String> myTopics = new LinkedHashSet<>();
            for (Map<String, Object> r : j.queryForList(
                    "SELECT tp.project_code, tp.topic_code, t.topic_name FROM "
                            + db + ".research_topic_project tp LEFT JOIN " + db
                            + ".research_topic t ON t.topic_code = tp.topic_code AND t.del_flag = '0'"
                            + " WHERE tp.del_flag = '0'")) {
                String code = str(r.get("project_code"));
                String topic = str(r.get("topic_code"));
                String topicName = str(r.get("topic_name"));
                topicsByProject.computeIfAbsent(code, k -> new ArrayList<>()).add(topic);
                if (focus.contains(topic) || (topicName != null && focus.contains(topicName))) {
                    myTopics.add(topic);
                }
                if (myCodes.contains(code)) {
                    myTopics.add(topic);
                }
            }

            List<HomeRecommendation.Candidate> candidates = new ArrayList<>();
            for (Map<String, Object> r : j.queryForList(
                    "SELECT p.project_code, p.project_name, p.owner_name, p.stage,"
                            + " p.update_time, p.create_time,"
                            + " (SELECT MAX(d.last_build_time) FROM " + db + ".research_dataset d"
                            + "   WHERE d.project_code = p.project_code AND d.del_flag = '0')"
                            + "   AS last_build_time"
                            + " FROM " + db + ".research_project p WHERE p.del_flag = '0'")) {
                String code = str(r.get("project_code"));
                candidates.add(new HomeRecommendation.Candidate(
                        code, str(r.get("project_name")), str(r.get("owner_name")),
                        str(r.get("stage")),
                        topicsByProject.getOrDefault(code, List.of()),
                        later(later(ts(r.get("update_time")), ts(r.get("last_build_time"))),
                                ts(r.get("create_time")))));
            }
            items = HomeRecommendation.recommend(candidates, myCodes, myTopics, myOwners, 3);
            out.put("degraded", false);
            out.put("note", "推荐依据（按优先级）：同主题 → 同负责人 → 最近活跃；已排除我参与的课题");
        } catch (Exception e) {
            log.warn("推荐课题计算失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", "推荐不可用：" + e.getMessage());
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (HomeRecommendation.Item it : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("projectCode", it.projectCode());
            m.put("projectName", it.projectName());
            m.put("reason", it.reason());
            m.put("reasonDetail", it.reasonDetail());
            rows.add(m);
        }
        out.put("rows", rows);
        return out;
    }

    // ================================================================
    // 保存的检索条件
    // ================================================================

    public Map<String, Object> searches(String username, String type) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            StringBuilder sql = new StringBuilder("SELECT search_code, search_name, search_type,"
                    + " params_json, is_default, sort_no, create_time, update_time FROM " + db
                    + ".job_home_saved_search WHERE del_flag = '0' AND username = ?");
            List<Object> args = new ArrayList<>();
            args.add(username);
            if (type != null && !type.isBlank()) {
                sql.append(" AND search_type = ?");
                args.add(type.trim().toLowerCase());
            }
            sql.append(" ORDER BY COALESCE(update_time, create_time) DESC, id DESC");
            for (Map<String, Object> r : jdbc().queryForList(sql.toString(), args.toArray())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("searchCode", r.get("search_code"));
                m.put("searchName", r.get("search_name"));
                m.put("searchType", r.get("search_type"));
                m.put("paramsJson", r.get("params_json"));
                m.put("isDefault", r.get("is_default"));
                m.put("sortNo", r.get("sort_no"));
                m.put("createTime", ts(r.get("create_time")));
                m.put("updateTime", ts(r.get("update_time")));
                rows.add(m);
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("检索条件读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", degradeNote("检索条件表不可读：", e));
        }
        out.put("rows", rows);
        out.put("searchTypes", SEARCH_TYPES);
        return out;
    }

    /**
     * 保存检索条件。
     *
     * <p><b>重名先"复活"再报错</b>：唯一键 {@code (username, search_type, search_name)}
     * 不含 {@code del_flag}。用户删掉「SOFA≥8」之后再存同名条件时，
     * 直接 INSERT 会撞唯一键 —— 这正是「删了反而存不回去」这类缺陷的成因。
     * 故先 UPDATE 软删行（复活并覆盖参数），0 行才 INSERT。
     */
    public Map<String, Object> saveSearch(String username, Map<String, Object> body, String actor) {
        if (body == null) {
            return fail("请求体为空");
        }
        String name = trim(str(body, "searchName"));
        if (name == null || name.isEmpty()) {
            return fail("条件名称不能为空");
        }
        String type = coalesce(trim(str(body, "searchType")), "").toLowerCase();
        if (!SEARCH_TYPES.contains(type)) {
            return fail("所属页面不合法：" + type + "（可选：" + String.join("/", SEARCH_TYPES) + "）");
        }
        String params = str(body, "paramsJson");
        if (params == null) {
            params = "";
        }
        boolean isDefault = truthy(body.get("isDefault"), false);
        int sortNo = num(body.get("sortNo"), 100);
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        JdbcTemplate j = jdbc();
        String code;
        try {
            code = saveSearchTx(j, username, name, type, params, isDefault, sortNo, actor, now);
        } catch (DataAccessException e) {
            // 唯一键检查通过后、INSERT 前被另一个请求插了同名行；
            // 或两个事务先清后置、锁顺序相反造成死锁。两者都是"重试即好"。
            if (!concurrentConflict(e)) {
                return fail("保存失败：" + e.getMessage());
            }
            try {
                code = saveSearchTx(j, username, name, type, params, isDefault, sortNo, actor, now);
            } catch (Exception e2) {
                return fail("保存失败：" + e2.getMessage());
            }
        } catch (Exception e) {
            return fail("保存失败：" + e.getMessage());
        }
        if (code == null) {
            return fail("已存在同名的检索条件：「" + name + "」");
        }
        Map<String, Object> r = ok("已保存检索条件：" + name);
        r.put("searchCode", code);
        return r;
    }

    /**
     * 检索条件的写入，全部在一个事务里。
     *
     * <p><b>为什么"清同组默认"必须与本行同一事务</b>：{@code is_default} 的唯一性
     * 没有约束（DM8 没有部分索引），全靠应用层保证。两步分开做，中途失败就会
     * 留下两条 {@code is_default='1'} —— 而页面只认第一条，"我设的默认没生效"
     * 这种问题几乎无法复现。
     *
     * <p>参数 {@code now} 由调用方传入：事务内再次取时间会让"清"与"置"
     * 带上不同时间戳，审计里看不出是同一次操作。
     *
     * @return 保存后的 searchCode；同名已存在时返回 {@code null}
     */
    private String saveSearchTx(JdbcTemplate j, String username, String name, String type,
                                String params, boolean isDefault, int sortNo,
                                String actor, Timestamp now) {
        String[] holder = new String[1];
        tx().executeWithoutResult(status -> {
            int revived = j.update("UPDATE " + db + ".job_home_saved_search SET search_code = ?,"
                            + " params_json = ?, is_default = ?, sort_no = ?, del_flag = '0',"
                            + " del_time = NULL, update_by = ?, update_time = ?"
                            + " WHERE username = ? AND search_type = ? AND search_name = ?"
                            + " AND del_flag = '1'",
                    nextSearchCode(j), params, isDefault ? "1" : "0", sortNo, actor, now,
                    username, type, name);
            String code;
            if (revived > 0) {
                code = j.queryForObject("SELECT search_code FROM " + db + ".job_home_saved_search"
                                + " WHERE username = ? AND search_type = ? AND search_name = ?",
                        String.class, username, type, name);
            } else {
                Integer dup = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_home_saved_search"
                                + " WHERE username = ? AND search_type = ? AND search_name = ?"
                                + " AND del_flag = '0'",
                        Integer.class, username, type, name);
                if (dup != null && dup > 0) {
                    holder[0] = null;
                    return;
                }
                code = nextSearchCode(j);
                j.update("INSERT INTO " + db + ".job_home_saved_search"
                                + " (search_code, username, search_name, search_type, params_json,"
                                + " is_default, sort_no, del_flag, create_by, create_time)"
                                + " VALUES (?,?,?,?,?,?,?,'0',?,?)",
                        code, username, name, type, params, isDefault ? "1" : "0",
                        sortNo, actor, now);
            }
            if (isDefault) {
                // 同用户同类型只允许一条默认。先清同组、再置本条（顺序反了会把刚设的清掉）；
                // 两步已在同一事务内，"清"失败会连"置"一起回滚，不会留下两条默认。
                j.update("UPDATE " + db + ".job_home_saved_search SET is_default = '0',"
                        + " update_time = ? WHERE username = ? AND search_type = ?"
                        + " AND search_code <> ? AND del_flag = '0'", now, username, type, code);
            }
            holder[0] = code;
        });
        return holder[0];
    }

    /** 只能改自己的；改名撞唯一键时明确报错，而不是 500 */
    public Map<String, Object> updateSearch(String code, String username,
                                            Map<String, Object> body, String actor) {
        if (body == null) {
            return fail("请求体为空");
        }
        String name = trim(str(body, "searchName"));
        if (name == null || name.isEmpty()) {
            return fail("条件名称不能为空");
        }
        JdbcTemplate j = jdbc();
        try {
            List<Map<String, Object>> cur = j.queryForList(
                    "SELECT search_type, is_default FROM " + db + ".job_home_saved_search"
                            + " WHERE search_code = ? AND username = ? AND del_flag = '0'",
                    code, username);
            if (cur.isEmpty()) {
                return fail("检索条件不存在或不属于当前账号：" + code);
            }
            String type = str(cur.get(0).get("search_type"));
            Integer dup = j.queryForObject("SELECT COUNT(*) FROM " + db + ".job_home_saved_search"
                            + " WHERE username = ? AND search_type = ? AND search_name = ?"
                            + " AND search_code <> ? AND del_flag = '0'",
                    Integer.class, username, type, name, code);
            if (dup != null && dup > 0) {
                return fail("已存在同名的检索条件：「" + name + "」");
            }
            boolean isDefault = body.containsKey("isDefault")
                    ? truthy(body.get("isDefault"), false) : "1".equals(str(cur.get(0).get("is_default")));
            String params = str(body, "paramsJson");
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            j.update("UPDATE " + db + ".job_home_saved_search SET search_name = ?,"
                            + " params_json = COALESCE(?, params_json), is_default = ?, sort_no = ?,"
                            + " update_by = ?, update_time = ?"
                            + " WHERE search_code = ? AND username = ? AND del_flag = '0'",
                    name, params, isDefault ? "1" : "0", num(body.get("sortNo"), 100),
                    actor, now, code, username);
            if (isDefault) {
                j.update("UPDATE " + db + ".job_home_saved_search SET is_default = '0',"
                        + " update_time = ? WHERE username = ? AND search_type = ?"
                        + " AND search_code <> ? AND del_flag = '0'", now, username, type, code);
            }
            return ok("已保存");
        } catch (Exception e) {
            return fail("保存失败：" + e.getMessage());
        }
    }

    /**
     * 删除检索条件（软删）。
     *
     * <p>不影响已生成的数据集：那里没有外键，条件只是一段文字快照。
     * 这一点在页面上要写明 —— 否则用户会以为"删了条件，之前建的数据也没了"。
     */
    public Map<String, Object> deleteSearch(String code, String username) {
        try {
            int n = jdbc().update("UPDATE " + db + ".job_home_saved_search SET del_flag = '1',"
                            + " del_time = ? WHERE search_code = ? AND username = ? AND del_flag = '0'",
                    Timestamp.valueOf(LocalDateTime.now()), code, username);
            return n > 0 ? ok("已删除检索条件（已生成的数据集不受影响）")
                    : fail("检索条件不存在或不属于当前账号：" + code);
        } catch (Exception e) {
            return fail("删除失败：" + e.getMessage());
        }
    }

    // ================================================================
    // 工具
    // ================================================================

    private String displayNameOf(JdbcTemplate j, String username) {
        try {
            List<Map<String, Object>> rows = j.queryForList(
                    "SELECT display_name FROM " + db + ".job_sys_user"
                            + " WHERE username = ? AND del_flag = '0'", username);
            return rows.isEmpty() ? null : str(rows.get(0).get("display_name"));
        } catch (Exception e) {
            // 读不到显示名不是致命错误，但也不是"没有这个人"：research_project.owner_name
            // 存的是显示名，这里返回 null 会让按负责人匹配的课题少一批。
            // 不打日志的后果是"我的课题少了几条"永远查不出原因。
            log.warn("读取用户显示名失败，按登录名匹配（可能少算负责人为显示名的课题）:"
                    + " username={}, err={}", username, e.toString());
            return null;
        }
    }

    private String nextContentCode(JdbcTemplate j) {
        return nextCode(j, "job_home_content", "content_code", "HC-");
    }

    private String nextSearchCode(JdbcTemplate j) {
        return nextCode(j, "job_home_saved_search", "search_code", "S-");
    }

    /**
     * 生成当天序号编码。
     *
     * <p>与 TopicService.nextCode 同一写法（当天条数 +1 再探重），
     * 不用 {@code MAX(code)}：后者要做字符串截取，两种方言写法不一致。
     */
    private String nextCode(JdbcTemplate j, String table, String column, String prefix) {
        String head = prefix + LocalDate.now().format(DAY) + "-";
        Integer base = j.queryForObject("SELECT COUNT(*) FROM " + db + "." + table
                + " WHERE " + column + " LIKE ?", Integer.class, head + "%");
        int seq = (base == null ? 0 : base) + 1;
        for (int i = 0; i < 50; i++) {
            String candidate = head + String.format("%03d", seq);
            Integer taken = j.queryForObject("SELECT COUNT(*) FROM " + db + "." + table
                    + " WHERE " + column + " = ?", Integer.class, candidate);
            if (taken == null || taken == 0) {
                return candidate;
            }
            seq++;
        }
        return head + System.currentTimeMillis() % 100000;
    }

    /** 两个时间串取较大者（ISO 格式可直接比字符串） */
    static String later(String a, String b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static List<String> toStringList(List<?> raw) {
        List<String> out = new ArrayList<>();
        for (Object o : raw) {
            if (o != null && !String.valueOf(o).isBlank()) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    /** 取 body 里的字符串列表；未传该键则用现值（分组的表单不该互相清空） */
    private static List<String> pickList(Map<String, Object> body, String key, List<?> current) {
        if (body == null || !body.containsKey(key)) {
            return toStringList(current == null ? List.of() : current);
        }
        Object v = body.get(key);
        if (v instanceof List<?> l) {
            return toStringList(l);
        }
        if (v == null) {
            return List.of();
        }
        // 逗号串也接受：前端有时直接用预填的串提交
        return splitCsv(String.valueOf(v));
    }

    private static List<String> splitCsv(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String p : Arrays.asList(raw.split(","))) {
            if (!p.isBlank()) {
                out.add(p.trim());
            }
        }
        return out;
    }

    private static String joinCsv(List<String> list) {
        return list == null || list.isEmpty() ? null : String.join(",", list);
    }

    /**
     * 降级提示文案。
     *
     * <p><b>为什么不能只写"请确认 033_home.sql 已执行"</b>：列名改错、账号无
     * SELECT 权限、代码里的 NPE 都会走进同一个 catch，全被误报成"脚本没跑"，
     * 现场排查方向整个错掉（去重跑脚本，问题依旧）。所以这里带上真实异常的
     * 第一行（截断 200 字符），脚本名只作为附注。
     */
    private static String degradeNote(String prefix, Exception e, String script) {
        String detail;
        if (e == null) {
            detail = "未知异常";
        } else {
            String msg = e.getMessage();
            if (msg == null || msg.isBlank()) {
                msg = e.getClass().getSimpleName();
            } else {
                int nl = msg.indexOf('\n');
                if (nl > 0) {
                    msg = msg.substring(0, nl);
                }
                msg = msg.trim();
                if (msg.length() > 200) {
                    msg = msg.substring(0, 200) + "…";
                }
                msg = e.getClass().getSimpleName() + ": " + msg;
            }
            detail = msg;
        }
        return prefix + detail + "（若为表不存在，请确认 " + script + " 已执行）";
    }

    private static String degradeNote(String prefix, Exception e) {
        return degradeNote(prefix, e, "033_home.sql");
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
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

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static String coalesce(String a, String b) {
        return a == null || a.isEmpty() ? b : a;
    }

    private static boolean truthy(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "on".equalsIgnoreCase(s);
    }

    private static int num(Object v, int def) {
        if (v == null || String.valueOf(v).isBlank()) {
            return def;
        }
        try {
            return (int) Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static Timestamp tsOrNull(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String v = s.trim().replace('T', ' ');
        if (v.length() == 10) {
            v = v + " 00:00:00";
        }
        if (v.length() > 19) {
            v = v.substring(0, 19);
        }
        try {
            return Timestamp.valueOf(v);
        } catch (IllegalArgumentException e) {
            return null;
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
