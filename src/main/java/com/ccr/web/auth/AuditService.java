package com.ccr.web.auth;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 操作审计。
 *
 * <p>权限变更和研究录入调用 writeRequired，与业务共享事务，审计失败即回滚。
 * 登录、拒绝访问等旁路事件使用 write；写入失败记 ERROR，不改变原本的拒绝结果。
 * 导出另由 ExportService 强制留痕。
 *
 * <p><b>为什么不复用 research_export：</b>那张表的粒度是「一次数据出站」，
 * 有导出码、接收方、用途、脱敏说明。账号、成员、授权这些动作没有文件产出，
 * 塞进去只能把一半列留空，之后没人能分清哪些行是真导出。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static final String SUCCESS = "SUCCESS";
    public static final String DENIED = "DENIED";
    public static final String FAILED = "FAILED";

    private final DataSourceRegistry registry;
    private final String db;

    public AuditService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /**
     * 记一条审计。
     *
     * @param actor    操作人登录名，不可为空（系统动作填 "system"）
     * @param actorRole 操作当时的角色快照
     * @param action   动作码，见 025_rbac.sql 的列注释
     * @param kind     目标类型，如 PROJECT / DATASET / USER
     * @param target   目标编码
     * @param detail   变更明细，超长截断到 2000
     * @param ip       客户端 IP
     * @param result   SUCCESS / DENIED / FAILED
     */
    public void write(String actor, String actorRole, String action,
                      String kind, String target, String detail,
                      String ip, String result) {
        // 调用方未给角色时现查一次。审计页有一整列「角色」，
        // 留空会让「谁以什么身份做的」失去一半信息 —— 而那正是审计要回答的问题。
        // 只在这一条路径上多一次查询，账号管理的调用频率以「次/天」计，可接受。
        String role = actorRole;
        if (role == null) {
            String found = lookupRole(actor);
            // 账号不存在（如登录失败）时保持 null，不要降级成 VIEWER ——
            // 那会让人误以为「有个只读账号尝试登录」，与「查无此人」是两回事
            role = found == null ? null : RolePolicy.normalize(found);
        }
        String sql = "INSERT INTO " + db + ".job_audit_log"
                + " (actor, actor_role, action, target_type, target_code, detail,"
                + "  client_ip, result, del_flag, create_by, create_time)"
                + " VALUES (?,?,?,?,?,?,?,?,'0',?,?)";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, truncate(actor == null ? "system" : actor, 64));
            ps.setString(2, truncate(role, 32));
            ps.setString(3, truncate(action, 64));
            ps.setString(4, truncate(kind, 32));
            ps.setString(5, truncate(target, 128));
            ps.setString(6, truncate(detail, 2000));
            ps.setString(7, truncate(ip, 64));
            ps.setString(8, result == null ? SUCCESS : result);
            ps.setString(9, truncate(actor, 32));
            ps.setString(10, LocalDateTime.now().format(TS));
            ps.executeUpdate();
        } catch (SQLException | IllegalStateException e) {
            log.error("写审计失败（action={} actor={} target={}）：{}",
                    action, actor, target, e.getMessage());
        }
    }

    /** 与业务写入共享事务；审计失败时不允许研究录入成功而没有追溯记录。 */
    public void writeRequired(Connection c, String actor, String role, String action,
                               String kind, String target, String detail, String ip) throws SQLException {
        if (role == null) {
            try (PreparedStatement lookup = c.prepareStatement("SELECT role FROM " + db
                    + ".job_sys_user WHERE username = ? AND del_flag = '0'")) {
                lookup.setString(1, actor);
                try (ResultSet rs = lookup.executeQuery()) { if (rs.next()) role = rs.getString(1); }
            }
        }
        String sql = "INSERT INTO " + db + ".job_audit_log"
                + " (actor,actor_role,action,target_type,target_code,detail,client_ip,result,del_flag,create_by,create_time)"
                + " VALUES (?,?,?,?,?,?,?,'SUCCESS','0',?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, truncate(actor, 64));
            ps.setString(2, truncate(role, 32));
            ps.setString(3, truncate(action, 64));
            ps.setString(4, truncate(kind, 32));
            ps.setString(5, truncate(target, 128));
            ps.setString(6, truncate(detail, 2000));
            ps.setString(7, truncate(ip, 64));
            ps.setString(8, truncate(actor, 32));
            ps.setString(9, LocalDateTime.now().format(TS));
            ps.executeUpdate();
        }
    }

    /** 审计列表。仅 ADMIN 可调，鉴权在 Controller 层 */
    public Map<String, Object> list(String actor, String action, String result, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT actor, actor_role, action, target_type, target_code, detail,"
                        + " client_ip, result, create_time FROM " + db + ".job_audit_log"
                        + " WHERE del_flag = '0'");
        List<String> args = new ArrayList<>();
        if (actor != null && !actor.isBlank()) {
            sql.append(" AND actor = ?");
            args.add(actor.trim());
        }
        if (action != null && !action.isBlank()) {
            sql.append(" AND action = ?");
            args.add(action.trim());
        }
        if (result != null && !result.isBlank()) {
            sql.append(" AND result = ?");
            args.add(result.trim());
        }
        // 不按 create_time 排序而按 id：同一秒内多条时，id 才代表真实先后。
        // 实测批量授权会在同一秒写十几条，按时间排序的结果不稳定。
        sql.append(" ORDER BY id DESC LIMIT ").append(Math.max(1, Math.min(limit, 500)));

        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setString(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("actor", rs.getString("actor"));
                    r.put("actorRole", rs.getString("actor_role"));
                    r.put("action", rs.getString("action"));
                    r.put("targetType", rs.getString("target_type"));
                    r.put("targetCode", rs.getString("target_code"));
                    r.put("detail", rs.getString("detail"));
                    r.put("clientIp", rs.getString("client_ip"));
                    r.put("result", rs.getString("result"));
                    r.put("createTime", rs.getString("create_time"));
                    rows.add(r);
                }
            }
        } catch (SQLException | IllegalStateException e) {
            m.put("degraded", true);
            m.put("note", "审计表不可读：" + e.getMessage());
        }
        m.put("placeholder", false);
        m.put("rows", rows);
        m.put("total", rows.size());
        return m;
    }

    /** 最近动作码去重，供前端筛选下拉。固定清单即可，不必查库 */
    public List<String> actions() {
        return List.of("USER_CREATE", "USER_UPDATE", "USER_DISABLE", "PASSWORD_RESET",
                "MEMBER_ADD", "MEMBER_UPDATE", "MEMBER_REMOVE", "ACL_GRANT", "ACL_REVOKE",
                "PROJECT_UPDATE", "PROJECT_DELETE", "DATASET_DELETE",
                "EXPORT", "PACK_CREATE", "LOGIN", "LOGIN_FAIL", "LOGOUT",
                // 伦理与方案（2026-12-08）。这两个码与 PROJECT_UPDATE 的分工：
                // PROJECT_UPDATE 记「课题的日常字段变了」，
                // ETHICS_UPDATE 记「合规凭据变了」——批件号与伦理状态是
                // 课题能否对外发数据的依据，它们变了意味着合规状态变了，
                // 不能只混在「改了个课题名」里，否则审计要逐条读 detail 才知道
                // 有没有动过伦理。
                "ETHICS_UPDATE", "ETHICS_REVISION_ADD", "ACCESS_DENIED", "ENTRY_CREATE", "ENTRY_UPDATE");
    }

    /**
     * 审计全表聚合：按日趋势 / 动作分布 / 结果构成。审计页图表的数据源。
     *
     * <p><b>为什么不用列表数据画图</b>：列表截断在最近 100 条
     * （{@link #list} 的 LIMIT），拿它画「按日趋势」只有最近一两天，
     * 趋势图变成「一条竖线」，那是把截断当全貌。聚合在 SQL 侧 GROUP BY
     * 全表，结果集只有几十行，开销与列表查询相当。
     *
     * <p>口径是<b>全表、不随筛选</b>：筛选是给「查一条具体记录」用的，
     * 趋势与构成回答的是「这段时间有没有异常」。两者混用会让筛选「登录失败」
     * 的人看到一张被筛剩下的趋势图，以为平台只有失败登录。
     *
     * <p>降级纪律与 {@link #list} 一致：表不存在返回 degraded + 原因。
     */
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        try (Connection c = registry.getResearch().getConnection()) {
            m.put("byDay", groupCounts(c,
                    // create_time 是 VARCHAR(19) 的 'yyyy-MM-dd HH:mm:ss'，
                    // 前 10 位即日期；两种库对 SUBSTR 的支持一致，不引方言函数
                    "SUBSTR(create_time, 1, 10)", null, true, 90));
            m.put("byAction", groupCounts(c, "action", null, false, null));
            m.put("byResult", groupCounts(c, "result", null, false, null));
        } catch (SQLException | IllegalStateException e) {
            log.warn("审计聚合失败：{}", e.getMessage());
            m.clear();
            m.put("degraded", true);
            m.put("note", "审计表不可读：" + e.getMessage());
        }
        m.put("placeholder", false);
        return m;
    }

    /**
     * 单列计数聚合。列名是<b>硬编码常量</b>（调用方只从 stats() 传入），
     * 用户输入永远不进 SQL。
     *
     * @param days {@code true} 按分组键升序且只保留最后 N 天（趋势用）；
     *             {@code false} 按计数降序（排名用）
     */
    private List<Map<String, Object>> groupCounts(Connection c, String keyExpr,
                                                  String whereExtra, boolean asc,
                                                  Integer recentN) throws SQLException {
        String sql = "SELECT " + keyExpr + " AS k, COUNT(*) AS n FROM " + db
                + ".job_audit_log WHERE del_flag = '0'"
                + (whereExtra == null ? "" : " AND " + whereExtra)
                + " GROUP BY " + keyExpr
                + (asc ? " ORDER BY k ASC" : " ORDER BY n DESC");
        List<Map<String, Object>> all = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("key", rs.getString("k"));
                r.put("n", rs.getLong("n"));
                all.add(r);
            }
        }
        // 升序时只保留最后 N 组：趋势图只看最近窗口，
        // 一年三百多个点挤在 600px 宽里谁也不是信息
        if (recentN != null && all.size() > recentN) {
            return new ArrayList<>(all.subList(all.size() - recentN, all.size()));
        }
        return all;
    }

    /** 表是否已建。缺表时端点应给出可执行提示，而不是空列表 */
    public boolean tableReady() {
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + db + ".job_audit_log")) {
            return rs.next();
        } catch (SQLException | IllegalStateException e) {
            return false;
        }
    }

    private String lookupRole(String actor) {
        if (actor == null || actor.isBlank()) {
            return null;
        }
        String sql = "SELECT role FROM " + db + ".job_sys_user"
                + " WHERE username = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, actor);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException | IllegalStateException e) {
            return null;
        }
    }

    private static String truncate(String s, int n) {
        if (s == null) {
            return null;
        }
        return s.length() <= n ? s : s.substring(0, n);
    }
}
