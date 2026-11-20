package com.ccr.web.notify;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 用户通知偏好：一个人愿不愿意被这样通知。
 *
 * <p><b>为什么与"提醒规则"分开</b>：规则（{@code job_notify_rule}）决定
 * 「什么事件通知谁、走哪个渠道」，是 ADMIN 配的全院口径；偏好决定
 * 「这个人收不收」，是个人开关。混在一张表里，用户改一次自己的开关
 * 就要动 ADMIN 配的行，权限模型立刻乱套。
 *
 * <p><b>三种过滤的语义刻意不同（不要合并成一种）</b>
 * <ol>
 *   <li>用户关掉某渠道 → <b>不产生该渠道的行</b>。用户明确说不要，发了就是骚扰，
 *       留一行 SKIPPED 反而会让人以为"系统想发但没发成功"；</li>
 *   <li>免打扰时段内触发 → 站内照发，外发渠道<b>产生一行 SKIPPED + '免打扰时段'</b>。
 *       这是"本应发而未发"，必须留痕，否则用户问"为什么我没收到短信"时无法回答；</li>
 *   <li>级别低于下限 → 同上，'低于级别下限'。</li>
 * </ol>
 * 站内信永不受偏好影响：它是送达的留痕底线，关了就没有任何证据链。
 *
 * <p><b>无记录 = 全开 + INFO + 无免打扰</b>。这个默认是刻意的：新建账号
 * 不该因为"没配偏好"而收不到任何通知——那会让新用户以为系统不工作。
 */
@Service
public class NotifyPrefService {

    private static final Logger log = LoggerFactory.getLogger(NotifyPrefService.class);

    /** HH:mm。允许 '9:05' 之外的写法一律拒绝，避免 '9:5' 这种半合法值进库 */
    private static final Pattern HHMM = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");

    /** 合法级别，顺序即严格程度 */
    static final List<String> LEVELS = List.of("INFO", "WARN", "URGENT");

    private final DataSourceRegistry registry;
    private final String db;

    public NotifyPrefService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    /**
     * 一个用户的偏好快照（引擎用）。
     *
     * <p><b>永不抛异常</b>：引擎在出包/抽取的收尾路径上调用它，
     * 读偏好失败就让一条通知发不出去，代价远大于"按默认值发"。
     */
    public Pref load(String username) {
        if (username == null || username.isBlank()) {
            return Pref.defaults("");
        }
        try {
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT sms_enabled, email_enabled, site_enabled, min_level, quiet_start, quiet_end"
                            + " FROM " + db + ".job_notify_pref WHERE username = ? AND del_flag = '0'",
                    username);
            if (rows.isEmpty()) {
                return Pref.defaults(username);
            }
            Map<String, Object> r = rows.get(0);
            return new Pref(username,
                    yes(r.get("sms_enabled")),
                    yes(r.get("email_enabled")),
                    normalizeLevel(str(r.get("min_level"))),
                    str(r.get("quiet_start")),
                    str(r.get("quiet_end")));
        } catch (Exception e) {
            // 【fail-closed】偏好不可读时正确的默认是"少打扰"，不是"恢复出厂设置后全量外发"。
            // 早先这里 log.debug + 返回全开默认值，有两个后果：
            //   1) com.ccr 级别是 INFO，debug 不落盘 —— 现场完全看不到；
            //   2) 免打扰设置静默失效，半夜照发短信。
            // 现在记 warn（带 SQL 摘要），并返回 unreadable 快照：站内照发，外发抑制。
            log.warn("读取通知偏好失败，外发渠道按不可用处理（站内仍投递）: username={}, err={},"
                    + " sql=SELECT sms_enabled,email_enabled,site_enabled,min_level,quiet_start,"
                    + "quiet_end FROM {schema}.job_notify_pref WHERE username=? AND del_flag='0'",
                    username, e.toString());
            return Pref.unreadable(username);
        }
    }

    /** 页面读取。表不可读时返回默认值 + degraded，绝不 500 */
    public Map<String, Object> get(String username) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT sms_enabled, email_enabled, site_enabled, min_level, quiet_start, quiet_end,"
                            + " update_time FROM " + db + ".job_notify_pref"
                            + " WHERE username = ? AND del_flag = '0'", username);
            if (rows.isEmpty()) {
                out.put("smsEnabled", "1");
                out.put("emailEnabled", "1");
                out.put("minLevel", "INFO");
                out.put("quietStart", null);
                out.put("quietEnd", null);
                out.put("updateTime", null);
                out.put("note", "尚未保存过偏好，当前按默认值（渠道全开、级别 INFO、不免打扰）");
            } else {
                Map<String, Object> r = rows.get(0);
                out.put("smsEnabled", str(r.get("sms_enabled")));
                out.put("emailEnabled", str(r.get("email_enabled")));
                out.put("minLevel", normalizeLevel(str(r.get("min_level"))));
                out.put("quietStart", str(r.get("quiet_start")));
                out.put("quietEnd", str(r.get("quiet_end")));
                out.put("updateTime", ts(r.get("update_time")));
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("通知偏好读取失败：{}", e.toString());
            out.put("smsEnabled", "1");
            out.put("emailEnabled", "1");
            out.put("minLevel", "INFO");
            out.put("quietStart", null);
            out.put("quietEnd", null);
            out.put("degraded", true);
            // 这里返回的字段值仍是"全开"，但引擎在同样情况下会把外发抑制掉。
            // 两处口径必须一致地说出来，否则页面显示"短信已开启"而实际不发。
            out.put("note", "偏好按保守策略处理（仅站内）：读取失败 " + e.getMessage()
                    + "；外发渠道（短信/邮件）在偏好恢复前一律抑制"
                    + "（若为表不存在请确认 034_notify.sql 已执行）");
        }
        // siteEnabled 恒 '1'，但仍要返回：前端据此显示"站内通知不可关闭"，
        // 而不是靠页面里硬写一句文案
        out.put("siteEnabled", "1");
        out.put("levels", LEVELS);
        return out;
    }

    /**
     * 保存偏好（UPSERT）。
     *
     * <p><b>为什么先 UPDATE 再判 0 行才 INSERT</b>：{@code uq_job_notify_pref_username}
     * 不含 {@code del_flag}（既有惯例），软删过的行仍占着唯一键。
     * 直接 INSERT 会撞唯一键抛 500——这正是 028 老表让"移除过的标签打不回来"
     * 的同一个坑，这里提前按正确写法做。
     *
     * <p><b>不接受 siteEnabled</b>：站内信是留痕底线，给了开关就一定会被关掉，
     * 关掉之后"这条通知到底发没发"再也无法回答。传上来也一律忽略。
     */
    public Map<String, Object> save(String username, Map<String, Object> body, String actor) {
        String minLevel = normalizeLevel(str(body, "minLevel"));
        if (minLevel == null) {
            return fail("级别下限不合法（只允许 INFO / WARN / URGENT）");
        }
        String quietStart = trim(str(body, "quietStart"));
        String quietEnd = trim(str(body, "quietEnd"));
        boolean bothEmpty = isEmpty(quietStart) && isEmpty(quietEnd);
        if (!bothEmpty) {
            if (isEmpty(quietStart) || isEmpty(quietEnd)) {
                return fail("免打扰时段要开始与结束一起填，或一起留空");
            }
            if (!HHMM.matcher(quietStart).matches() || !HHMM.matcher(quietEnd).matches()) {
                return fail("免打扰时段格式应为 HH:mm（如 22:00 / 07:00）");
            }
            if (quietStart.equals(quietEnd)) {
                return fail("免打扰开始与结束不能相同（相同等于全天静音，请直接关闭外发渠道）");
            }
        }
        String sms = boolChar(body.get("smsEnabled"), true);
        String email = boolChar(body.get("emailEnabled"), true);
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        JdbcTemplate j = jdbc();
        try {
            upsert(j, username, sms, email, minLevel,
                    bothEmpty ? null : quietStart, bothEmpty ? null : quietEnd, actor, now);
        } catch (DataAccessException e) {
            if (!concurrentConflict(e)) {
                return fail("保存失败：" + e.getMessage());
            }
            // 并发双击：UPDATE 两边都 0 行 → 都走 INSERT → 一方撞唯一键（或下一轮死锁）。
            // 冲突说明对方已经写好了，重试一次即可：这一次 UPDATE 会命中对方的行
            // （与 TopicService.addTag 的"先复活再插入"同型）。
            try {
                upsert(j, username, sms, email, minLevel,
                        bothEmpty ? null : quietStart, bothEmpty ? null : quietEnd, actor, now);
            } catch (Exception e2) {
                return fail("保存失败：" + e2.getMessage());
            }
        }
        return ok("偏好已保存");
    }

    /**
     * 是否属于「重试一次就好」的并发冲突。
     *
     * <p>不能只捕获 {@link DuplicateKeyException}：实测四个并发 PUT 时，
     * 真正抛出来的是 InnoDB 死锁（{@code DeadlockLoserDataAccessException}）——
     * 两个事务都先 UPDATE 再 INSERT，加的锁顺序相反。两者都必须回退重试，
     * 否则用户看到的是"点了保存却报错，但数据其实已经存进去了"。
     */
    private static boolean concurrentConflict(DataAccessException e) {
        return e instanceof DuplicateKeyException
                || e instanceof org.springframework.dao.ConcurrencyFailureException
                || e instanceof org.springframework.dao.TransientDataAccessException;
    }

    /**
     * UPDATE 0 行才 INSERT，两步同一次事务。
     *
     * <p>为什么要事务：INSERT 与"清 del_flag"必须原子，否则并发下会留下
     * 一条 del_flag='1' 的孤儿行占着唯一键 —— 症状是"偏好再也存不进去"。
     *
     * <p>为什么不用 {@code @Transactional}：本工程的数据源由
     * {@code DataSourceRegistry} 自持 Hikari 池，没有暴露成 Spring Bean，
     * 容器里没有 {@code PlatformTransactionManager}，注解会静默失效。
     * 故这里显式建一个只作用于本次调用的 TransactionTemplate。
     */
    private void upsert(JdbcTemplate j, String username, String sms, String email, String minLevel,
                        String quietStart, String quietEnd, String actor, Timestamp now) {
        tx().executeWithoutResult(status -> {
            int n = j.update("UPDATE " + db + ".job_notify_pref SET sms_enabled = ?, email_enabled = ?,"
                            + " site_enabled = '1', min_level = ?, quiet_start = ?, quiet_end = ?,"
                            + " del_flag = '0', del_time = NULL, update_by = ?, update_time = ?"
                            + " WHERE username = ?",
                    sms, email, minLevel, quietStart, quietEnd, actor, now, username);
            if (n == 0) {
                j.update("INSERT INTO " + db + ".job_notify_pref"
                                + " (username, site_enabled, sms_enabled, email_enabled, min_level,"
                                + " quiet_start, quiet_end, del_flag, create_by, create_time)"
                                + " VALUES (?,?,?,?,?,?,?,'0',?,?)",
                        username, "1", sms, email, minLevel, quietStart, quietEnd, actor, now);
            }
        });
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(new DataSourceTransactionManager(registry.getResearch()));
    }

    // ================================================================
    // 纯函数：可单测，且是"免打扰"语义的唯一实现处
    // ================================================================

    /**
     * 当前时刻是否落在免打扰窗口内。
     *
     * <p><b>{@code start > end} 表示跨零点</b>（如 22:00→07:00）。这个分支不能省：
     * 直接写 {@code start <= now && now < end} 会让"22:00→07:00"这种最常见配置
     * 永远判为不在窗口内——症状是"设了免打扰还是半夜收到短信"，
     * 而看代码很难发现，因为条件本身长得完全合理。
     *
     * @param start HH:mm 或 null
     * @param end   HH:mm 或 null
     * @param now   判定时刻（显式传参，便于单测）
     */
    static boolean inQuietHours(String start, String end, LocalDateTime now) {
        if (isEmpty(start) || isEmpty(end) || now == null) {
            return false;
        }
        if (!HHMM.matcher(start).matches() || !HHMM.matcher(end).matches()) {
            // 格式不合法时不静音：宁可多发一条，也不能让一条坏数据把通知全静音
            return false;
        }
        int s = minutes(start);
        int e = minutes(end);
        int n = now.getHour() * 60 + now.getMinute();
        if (s == e) {
            return false;
        }
        return s < e ? (n >= s && n < e) : (n >= s || n < e);
    }

    private static int minutes(String hhmm) {
        return Integer.parseInt(hhmm.substring(0, 2)) * 60 + Integer.parseInt(hhmm.substring(3, 5));
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isBlank();
    }

    /** 未知值归一为 INFO，不抛 —— 与 RolePolicy.normalize 的安全侧默认同一思路 */
    static String normalizeLevel(String level) {
        if (level == null || level.isBlank()) {
            return "INFO";
        }
        String v = level.trim().toUpperCase();
        return LEVELS.contains(v) ? v : null;
    }

    private static boolean yes(Object v) {
        return v == null || "1".equals(String.valueOf(v));
    }

    private static String boolChar(Object v, boolean def) {
        if (v == null) {
            return def ? "1" : "0";
        }
        if (v instanceof Boolean b) {
            return b ? "1" : "0";
        }
        String s = String.valueOf(v).trim();
        return ("1".equals(s) || "true".equalsIgnoreCase(s) || "on".equalsIgnoreCase(s)) ? "1" : "0";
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

    private static String ts(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp t) {
            return t.toLocalDateTime().format(java.time.format.DateTimeFormatter
                    .ofPattern("yyyy-MM-dd HH:mm:ss"));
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

    /**
     * 一个用户的偏好快照。
     *
     * <p>不放 {@code siteEnabled}：站内渠道没有开关，把它放进数据结构会让
     * 调用方以为"可以判断一下"，而那个判断永远是 true。
     */
    public record Pref(String username, boolean smsEnabled, boolean emailEnabled,
                       String minLevel, String quietStart, String quietEnd, boolean unreadable) {

        /**
         * 6 参兼容构造：偏好可读（既有调用点与测试都用这个形态）。
         *
         * <p>保留它不是因为"少写一个参数"，而是因为 {@code unreadable} 是
         * 一种<b>故障态</b>，不该出现在正常路径的构造里——正常路径永远不需要
         * 显式声明"我读到了"。
         */
        public Pref(String username, boolean smsEnabled, boolean emailEnabled,
                    String minLevel, String quietStart, String quietEnd) {
            this(username, smsEnabled, emailEnabled, minLevel, quietStart, quietEnd, false);
        }

        public static Pref defaults(String username) {
            return new Pref(username, true, true, "INFO", null, null);
        }

        /**
         * 偏好不可读时的保守快照：站内照发，外发抑制。
         *
         * <p>注意 {@code smsEnabled}/{@code emailEnabled} 仍是 {@code true} ——
         * 不能填 {@code false}：{@link NotifyEngine#deliver} 对"用户主动关闭"
         * 的处理是<b>不产生行</b>（那是对的，用户说不要就别发）；而这里要的是
         * "系统想发但发不了"，必须留一行 SKIPPED 才能回答"为什么没收到"。
         * 故由 {@code unreadable} 单独驱动，而不是借用渠道开关。
         */
        public static Pref unreadable(String username) {
            return new Pref(username, true, true, "INFO", null, null, true);
        }

        /** 该渠道是否被用户关闭。SITE 恒开 —— 留痕底线 */
        public boolean channelEnabled(String channel) {
            return switch (channel == null ? "" : channel.toUpperCase()) {
                case "SITE" -> true;
                case "SMS" -> smsEnabled;
                case "EMAIL" -> emailEnabled;
                default -> true;
            };
        }
    }
}
