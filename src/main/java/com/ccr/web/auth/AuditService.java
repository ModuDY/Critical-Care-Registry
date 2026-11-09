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
 * <p><b>为什么写失败不抛异常：</b>审计是旁路证据，不是业务前置条件。
 * 若 INSERT 审计失败就让「建账号」失败，结果是一条审计记录丢失时，
 * 管理员连账号都建不出来 —— 而真正的原因（表空间满、锁超时）反而被
 * 业务错误盖住。故这里记 ERROR 日志后继续，由运维从日志补齐。
 *
 * <p><b>例外是导出：</b>{@code ExportService} 采用「审计写不进去就不导」，
 * 因为「导了但没记录」正是事后无法追溯的那种情况。两者的差别在于：
 * 导出是数据出站，必须留痕；账号管理失败可以重试且日志里有痕迹。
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
                "MEMBER_ADD", "MEMBER_REMOVE", "ACL_GRANT", "ACL_REVOKE",
                "PROJECT_UPDATE", "PROJECT_DELETE", "DATASET_DELETE",
                "EXPORT", "PACK_CREATE", "LOGIN", "LOGIN_FAIL");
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
