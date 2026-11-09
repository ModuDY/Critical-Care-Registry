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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 账号、课题成员、数据集授权。
 *
 * <p><b>为什么账号管理必须做成接口而不是让人去写 SQL：</b>
 * 上一版全平台只有一个 {@code admin}，由 013 脚本种进去。要加一个研究助理，
 * 得先算出 SHA-256 摘要、再 INSERT 进 job_sys_user —— 这在实际交付里
 * 等于「这个功能不存在」。验收时演示「新建账号并用它登录」是绕不过去的一步。
 *
 * <p><b>口令仍然只存摘要：</b>与 AuthService 同一套 SHA-256，不引入 BCrypt。
 * 理由是登录侧已经是这套比对逻辑，两套哈希并存会让「改了密码登不上」
 * 变成一个只能靠人工排查的问题。代价是 SHA-256 无盐、抗爆破弱 ——
 * 这是既有实现的已知限制，不在本轮悄悄改变（改算法要同时迁移全部存量账号）。
 *
 * <p><b>删除是停用：</b>不物理删行。账号被审计、导出记录、成员表引用，
 * 删掉之后历史记录里的 actor 就成了孤儿。停用通过 status=DISABLED 实现，
 * 登录侧已经判 {@code status='ACTIVE'}，即时生效。
 */
@Service
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 登录名：3–32 位，字母数字与 _ . -。允许中文会让「按登录名对账」变成模糊匹配 */
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_.-]{3,32}$");
    private static final int MIN_PWD = 8;

    private final DataSourceRegistry registry;
    private final String db;
    private final AuditService audit;

    public UserService(DataSourceRegistry registry, DataSourceProperties props, AuditService audit) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
        this.audit = audit;
    }

    // ================================================================
    // 账号
    // ================================================================

    public Map<String, Object> listUsers() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT username, display_name, role, status, create_time"
                + " FROM " + db + ".job_sys_user WHERE del_flag = '0'"
                + " ORDER BY CASE role WHEN 'ADMIN' THEN 0 WHEN 'PI' THEN 1"
                + " WHEN 'RA' THEN 2 WHEN 'ANALYST' THEN 3 ELSE 4 END, username";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                Map<String, Object> r = new LinkedHashMap<>();
                String role = rs.getString("role");
                r.put("username", rs.getString("username"));
                r.put("displayName", rs.getString("display_name"));
                // 归一化后再给前端：历史账号里的 RESEARCHER 要显示成「研究助理」，
                // 否则下拉框对不上、保存时又变回旧值
                r.put("role", RolePolicy.normalize(role));
                r.put("roleLabel", RolePolicy.label(role));
                r.put("status", rs.getString("status"));
                r.put("createTime", rs.getString("create_time"));
                rows.add(r);
            }
        } catch (SQLException | IllegalStateException e) {
            m.put("degraded", true);
            m.put("note", "账号表不可读：" + e.getMessage());
        }
        m.put("placeholder", false);
        m.put("rows", rows);
        m.put("total", rows.size());
        m.put("roles", RolePolicy.ROLES);
        return m;
    }

    /**
     * 新建账号。
     *
     * <p>返回的错误都带具体原因（用户名格式、口令长度、账号已存在），
     * 因为这是管理员手工操作，含糊的「创建失败」只会让他反复重试。
     */
    public Map<String, Object> createUser(String username, String displayName,
                                          String role, String password,
                                          String actor, String ip) {
        String name = username == null ? "" : username.trim();
        if (!USERNAME.matcher(name).matches()) {
            return err("登录名需 3–32 位，仅限字母、数字与 _ . -");
        }
        if (password == null || password.length() < MIN_PWD) {
            return err("口令至少 " + MIN_PWD + " 位");
        }
        String r = RolePolicy.normalize(role);
        if (!RolePolicy.ROLES.contains(r)) {
            return err("角色不合法：" + role);
        }
        if (exists(name)) {
            return err("账号已存在（若为已停用账号，请改为启用而不是重建）：" + name);
        }
        String sql = "INSERT INTO " + db + ".job_sys_user"
                + " (username, pwd_hash, display_name, role, del_flag, status,"
                + "  create_by, create_time)"
                + " VALUES (?,?,?,?,'0','ACTIVE',?,?)";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name);
            ps.setString(2, com.ccr.web.AuthService.hashPassword(password));
            ps.setString(3, displayName == null || displayName.isBlank() ? name : displayName.trim());
            ps.setString(4, r);
            ps.setString(5, actor);
            ps.setString(6, LocalDateTime.now().format(TS));
            ps.executeUpdate();
        } catch (SQLException | IllegalStateException e) {
            log.error("建账号失败 {}：{}", name, e.getMessage());
            return err("写入失败：" + e.getMessage());
        }
        audit.write(actor, null, "USER_CREATE", "USER", name,
                "角色=" + r + " 显示名=" + displayName, ip, AuditService.SUCCESS);
        return ok("已创建账号 " + name);
    }

    /**
     * 改显示名 / 角色 / 启停。
     *
     * <p><b>两条自锁保护：</b>不能停用自己（会立刻把自己关在门外，且无法自救），
     * 不能把最后一个可用管理员降级或停用（系统会失去唯一能管账号的人）。
     */
    public Map<String, Object> updateUser(String username, String displayName, String role,
                                          String status, String actor, String ip) {
        String name = username == null ? "" : username.trim();
        Map<String, Object> current = loadUser(name);
        if (current == null) {
            return err("账号不存在：" + name);
        }
        String newRole = role == null || role.isBlank()
                ? String.valueOf(current.get("role")) : RolePolicy.normalize(role);
        String newStatus = status == null || status.isBlank()
                ? String.valueOf(current.get("status")) : status.trim().toUpperCase();
        if (!"ACTIVE".equals(newStatus) && !"DISABLED".equals(newStatus)) {
            return err("状态只能是 ACTIVE 或 DISABLED");
        }
        if (!RolePolicy.ROLES.contains(newRole)) {
            return err("角色不合法：" + role);
        }

        boolean losingAdmin = "ADMIN".equals(current.get("role"))
                && (!"ADMIN".equals(newRole) || !"ACTIVE".equals(newStatus));
        if (name.equalsIgnoreCase(actor) && (!"ACTIVE".equals(newStatus) || !"ADMIN".equals(newRole))) {
            return err("不能停用或降级自己的账号 —— 这会立刻失去管理能力");
        }
        if (losingAdmin && activeAdmins() <= 1) {
            return err("系统必须保留至少一个启用的管理员账号");
        }

        String sql = "UPDATE " + db + ".job_sys_user SET display_name = ?, role = ?,"
                + " status = ?, update_by = ?, update_time = ?"
                + " WHERE username = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, displayName == null || displayName.isBlank()
                    ? String.valueOf(current.get("displayName")) : displayName.trim());
            ps.setString(2, newRole);
            ps.setString(3, newStatus);
            ps.setString(4, actor);
            ps.setString(5, LocalDateTime.now().format(TS));
            ps.setString(6, name);
            ps.executeUpdate();
        } catch (SQLException | IllegalStateException e) {
            return err("更新失败：" + e.getMessage());
        }
        String action = "ACTIVE".equals(newStatus) ? "USER_UPDATE" : "USER_DISABLE";
        audit.write(actor, null, action, "USER", name,
                "角色 " + current.get("role") + " -> " + newRole
                        + "，状态 " + current.get("status") + " -> " + newStatus, ip,
                AuditService.SUCCESS);
        return ok("已更新 " + name);
    }

    /** 重置口令。不校验旧口令 —— 这是管理员操作，不是用户自助改密 */
    public Map<String, Object> resetPassword(String username, String password,
                                             String actor, String ip) {
        String name = username == null ? "" : username.trim();
        if (password == null || password.length() < MIN_PWD) {
            return err("口令至少 " + MIN_PWD + " 位");
        }
        if (loadUser(name) == null) {
            return err("账号不存在：" + name);
        }
        String sql = "UPDATE " + db + ".job_sys_user SET pwd_hash = ?,"
                + " update_by = ?, update_time = ? WHERE username = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, com.ccr.web.AuthService.hashPassword(password));
            ps.setString(2, actor);
            ps.setString(3, LocalDateTime.now().format(TS));
            ps.setString(4, name);
            ps.executeUpdate();
        } catch (SQLException | IllegalStateException e) {
            return err("重置失败：" + e.getMessage());
        }
        audit.write(actor, null, "PASSWORD_RESET", "USER", name, null, ip, AuditService.SUCCESS);
        return ok("已重置 " + name + " 的口令");
    }

    // ================================================================
    // 课题成员
    // ================================================================

    public Map<String, Object> listMembers(String projectCode) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT m.username, m.member_role, m.create_time, u.display_name"
                + " FROM " + db + ".research_project_member m"
                + " LEFT JOIN " + db + ".job_sys_user u ON u.username = m.username AND u.del_flag = '0'"
                + " WHERE m.project_code = ? AND m.del_flag = '0' ORDER BY m.id";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, projectCode);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("username", rs.getString("username"));
                    r.put("displayName", rs.getString("display_name"));
                    r.put("memberRole", rs.getString("member_role"));
                    r.put("createTime", rs.getString("create_time"));
                    rows.add(r);
                }
            }
        } catch (SQLException | IllegalStateException e) {
            m.put("degraded", true);
            m.put("note", e.getMessage());
        }
        m.put("rows", rows);
        // 前端要据此提示「未配置 = 全员可见」。不返回这个布尔，
        // 管理员会以为自己已经把课题锁住了，实际一条成员都没有
        m.put("configured", !rows.isEmpty());
        return m;
    }

    public Map<String, Object> addMember(String projectCode, String username, String memberRole,
                                         String actor, String ip) {
        String role = memberRole == null || memberRole.isBlank() ? "RA" : memberRole.trim().toUpperCase();
        if (!List.of("PI", "CO_PI", "RA", "ANALYST", "VIEWER").contains(role)) {
            return err("项目角色不合法：" + memberRole);
        }
        if (loadUser(username) == null) {
            // 成员必须是已有账号：允许挂一个不存在的登录名，等于埋一条
            // 「永远登录不上」的授权记录，事后没人能解释它是谁
            return err("账号不存在：" + username);
        }
        String sql = "INSERT INTO " + db + ".research_project_member"
                + " (project_code, username, member_role, del_flag, create_by, create_time)"
                + " VALUES (?,?,?,'0',?,?)";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, projectCode);
            ps.setString(2, username.trim());
            ps.setString(3, role);
            ps.setString(4, actor);
            ps.setString(5, LocalDateTime.now().format(TS));
            ps.executeUpdate();
        } catch (SQLException e) {
            if (isDuplicate(e)) {
                return err("该账号已是本项目成员，如需改角色请先移除再添加");
            }
            return err("写入失败：" + e.getMessage());
        }
        audit.write(actor, null, "MEMBER_ADD", "PROJECT", projectCode,
                "成员=" + username + " 项目角色=" + role, ip, AuditService.SUCCESS);
        return ok("已添加成员 " + username);
    }

    public Map<String, Object> removeMember(String projectCode, String username,
                                            String actor, String ip) {
        String sql = "UPDATE " + db + ".research_project_member SET del_flag = '1',"
                + " del_by = ?, del_time = ? WHERE project_code = ?"
                + " AND username = ? AND del_flag = '0'";
        int n;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, actor);
            ps.setString(2, LocalDateTime.now().format(TS));
            ps.setString(3, projectCode);
            ps.setString(4, username);
            n = ps.executeUpdate();
        } catch (SQLException | IllegalStateException e) {
            return err("移除失败：" + e.getMessage());
        }
        if (n == 0) {
            return err("该账号不是本项目成员");
        }
        audit.write(actor, null, "MEMBER_REMOVE", "PROJECT", projectCode, "成员=" + username,
                ip, AuditService.SUCCESS);
        return ok("已移除成员 " + username);
    }

    // ================================================================
    // 数据集授权
    // ================================================================

    public Map<String, Object> listAcl(String datasetCode) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT grantee_type, grantee, access_level, granted_by, granted_time"
                + " FROM " + db + ".research_dataset_acl"
                + " WHERE dataset_code = ? AND del_flag = '0' ORDER BY grantee_type, grantee";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, datasetCode);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("granteeType", rs.getString("grantee_type"));
                    r.put("grantee", rs.getString("grantee"));
                    r.put("accessLevel", rs.getString("access_level"));
                    r.put("grantedBy", rs.getString("granted_by"));
                    r.put("grantedTime", rs.getString("granted_time"));
                    rows.add(r);
                }
            }
        } catch (SQLException | IllegalStateException e) {
            m.put("degraded", true);
            m.put("note", e.getMessage());
        }
        m.put("rows", rows);
        return m;
    }

    public Map<String, Object> grantAcl(String datasetCode, String granteeType, String grantee,
                                        String accessLevel, String actor, String ip) {
        String type = granteeType == null ? "USER" : granteeType.trim().toUpperCase();
        if (!"USER".equals(type) && !"ROLE".equals(type)) {
            return err("授权对象类型只能是 USER 或 ROLE");
        }
        String level = accessLevel == null ? "" : accessLevel.trim().toUpperCase();
        if (!List.of("READ", "EXPORT", "EDIT").contains(level)) {
            return err("访问级别只能是 READ / EXPORT / EDIT");
        }
        String who = grantee == null ? "" : grantee.trim();
        if (who.isEmpty()) {
            return err("授权对象不能为空");
        }
        if ("USER".equals(type) && loadUser(who) == null) {
            return err("账号不存在：" + who);
        }
        // 先软删同键旧记录再插入：唯一键 uq_research_dataset_acl 不含 del_flag，
        // 直接 UPDATE 更简单，但「改级别」与「重新授权」在审计里是两件事，
        // 故这里统一走 REPLACE 语义，并在审计里记下新级别
        String del = "UPDATE " + db + ".research_dataset_acl SET del_flag = '1',"
                + " del_by = ?, del_time = ? WHERE dataset_code = ?"
                + " AND grantee_type = ? AND grantee = ? AND del_flag = '0'";
        String ins = "INSERT INTO " + db + ".research_dataset_acl"
                + " (dataset_code, grantee_type, grantee, access_level, granted_by, granted_time,"
                + "  del_flag, create_by, create_time) VALUES (?,?,?,?,?,?,'0',?,?)";
        String now = LocalDateTime.now().format(TS);
        try (Connection c = registry.getResearch().getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(del)) {
                ps.setString(1, actor);
                ps.setString(2, now);
                ps.setString(3, datasetCode);
                ps.setString(4, type);
                ps.setString(5, who);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(ins)) {
                ps.setString(1, datasetCode);
                ps.setString(2, type);
                ps.setString(3, who);
                ps.setString(4, level);
                ps.setString(5, actor);
                ps.setString(6, now);
                ps.setString(7, actor);
                ps.setString(8, now);
                ps.executeUpdate();
            }
        } catch (SQLException | IllegalStateException e) {
            return err("授权失败：" + e.getMessage());
        }
        audit.write(actor, null, "ACL_GRANT", "DATASET", datasetCode,
                type + "=" + who + " 级别=" + level, ip, AuditService.SUCCESS);
        return ok("已授权 " + who + " 为 " + level);
    }

    public Map<String, Object> revokeAcl(String datasetCode, String granteeType, String grantee,
                                         String actor, String ip) {
        String sql = "UPDATE " + db + ".research_dataset_acl SET del_flag = '1',"
                + " del_by = ?, del_time = ? WHERE dataset_code = ?"
                + " AND grantee_type = ? AND grantee = ? AND del_flag = '0'";
        int n;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, actor);
            ps.setString(2, LocalDateTime.now().format(TS));
            ps.setString(3, datasetCode);
            ps.setString(4, granteeType);
            ps.setString(5, grantee);
            n = ps.executeUpdate();
        } catch (SQLException | IllegalStateException e) {
            return err("撤销失败：" + e.getMessage());
        }
        if (n == 0) {
            return err("没有这条授权记录");
        }
        audit.write(actor, null, "ACL_REVOKE", "DATASET", datasetCode,
                granteeType + "=" + grantee, ip, AuditService.SUCCESS);
        return ok("已撤销授权");
    }

    // ================================================================
    // 访问判定
    // ================================================================

    /**
     * 某账号对某数据集的访问级别。
     *
     * @return EDIT / EXPORT / READ，无权限返回 null
     *
     * <p><b>判定顺序（三层，后层只在前层没有结论时才生效）：</b>
     * <ol>
     *   <li>ADMIN 直接 EDIT；</li>
     *   <li>数据集显式授权（先 USER 后 ROLE）—— 授权是加法，不会被下层覆盖；</li>
     *   <li>按所属课题的成员角色继承：PI/CO_PI→EDIT，RA/ANALYST→EXPORT，VIEWER→READ；</li>
     *   <li>数据集无所属课题、或课题尚未配置成员 → 对已登录用户开放 READ。</li>
     * </ol>
     * 第 4 条是存量兼容：升级前所有数据集都没有 ACL，也没有成员表。
     * 若默认拒绝，升级当天全部数据集对所有人消失。
     */
    public String datasetAccess(String datasetCode, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) {
            return "EDIT";
        }
        try (Connection c = registry.getResearch().getConnection()) {
            String acl = "SELECT grantee_type, grantee, access_level FROM "
                    + db + ".research_dataset_acl WHERE dataset_code = ? AND del_flag = '0'";
            String best = null;
            try (PreparedStatement ps = c.prepareStatement(acl)) {
                ps.setString(1, datasetCode);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String type = rs.getString("grantee_type");
                        String who = rs.getString("grantee");
                        boolean hit = ("USER".equals(type) && username != null && username.equals(who))
                                || ("ROLE".equals(type) && RolePolicy.normalize(role).equals(who));
                        if (hit) {
                            best = maxLevel(best, rs.getString("access_level"));
                        }
                    }
                }
            }
            if (best != null) {
                return best;
            }

            String prj = "SELECT project_code FROM " + db + ".research_dataset"
                    + " WHERE dataset_code = ? AND del_flag = '0'";
            String projectCode = null;
            try (PreparedStatement ps = c.prepareStatement(prj)) {
                ps.setString(1, datasetCode);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        projectCode = rs.getString(1);
                    }
                }
            }
            if (projectCode == null || projectCode.isBlank()) {
                return "READ";
            }
            String member = "SELECT member_role FROM " + db + ".research_project_member"
                    + " WHERE project_code = ? AND username = ? AND del_flag = '0'";
            try (PreparedStatement ps = c.prepareStatement(member)) {
                ps.setString(1, projectCode);
                ps.setString(2, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return levelOfMember(rs.getString(1));
                    }
                }
            }
            String any = "SELECT COUNT(*) FROM " + db + ".research_project_member"
                    + " WHERE project_code = ? AND del_flag = '0'";
            try (PreparedStatement ps = c.prepareStatement(any)) {
                ps.setString(1, projectCode);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        // 未配置成员的课题：对已登录用户开放只读
                        return "READ";
                    }
                }
            }
            return null;
        } catch (SQLException | IllegalStateException e) {
            // 判定不了就放行读、拒绝写：读不到是「页面空白」，判错方向是「数据外泄」，
            // 两者的代价不对等
            log.warn("数据集访问判定失败，降级为只读（dataset={}）：{}", datasetCode, e.getMessage());
            return "READ";
        }
    }

    /** 是否至少具备某级别。EDIT > EXPORT > READ */
    public static boolean atLeast(String actual, String required) {
        return rank(actual) >= rank(required) && rank(actual) > 0;
    }

    private static int rank(String level) {
        if (level == null) {
            return 0;
        }
        return switch (level.toUpperCase()) {
            case "EDIT" -> 3;
            case "EXPORT" -> 2;
            case "READ" -> 1;
            default -> 0;
        };
    }

    private static String maxLevel(String a, String b) {
        return rank(a) >= rank(b) ? a : b;
    }

    private static String levelOfMember(String memberRole) {
        if (memberRole == null) {
            return "READ";
        }
        return switch (memberRole.toUpperCase()) {
            case "PI", "CO_PI" -> "EDIT";
            case "RA", "ANALYST" -> "EXPORT";
            default -> "READ";
        };
    }

    // ================================================================
    // 内部
    // ================================================================

    private Map<String, Object> loadUser(String username) {
        String sql = "SELECT username, display_name, role, status FROM " + db + ".job_sys_user"
                + " WHERE username = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("username", rs.getString("username"));
                m.put("displayName", rs.getString("display_name"));
                m.put("role", RolePolicy.normalize(rs.getString("role")));
                m.put("status", rs.getString("status"));
                return m;
            }
        } catch (SQLException | IllegalStateException e) {
            return null;
        }
    }

    private boolean exists(String username) {
        String sql = "SELECT 1 FROM " + db + ".job_sys_user WHERE username = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException | IllegalStateException e) {
            return false;
        }
    }

    private int activeAdmins() {
        String sql = "SELECT COUNT(*) FROM " + db + ".job_sys_user"
                + " WHERE role = 'ADMIN' AND status = 'ACTIVE' AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException | IllegalStateException e) {
            return 0;
        }
    }

    private static boolean isDuplicate(SQLException e) {
        // MySQL 1062 / DM -6602。按 SQLState 判更稳，但两库的 state 不一致，
        // 故这里退到「消息里含 duplicate/unique」，仅用于给出更友好的提示，
        // 判错时仍会落到通用错误分支，不会误报成功
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        return e.getErrorCode() == 1062 || msg.contains("duplicate") || msg.contains("unique");
    }

    private static Map<String, Object> ok(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("message", msg);
        return m;
    }

    private static Map<String, Object> err(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("message", msg);
        return m;
    }

    /**
     * 已配置成员的课题编码集合。
     *
     * <p>「未配置成员 = 全员可见」这条兼容规则要落地，必须知道哪些课题
     * 压根没配过 —— 只看「我是不是成员」无法区分「我不在这个课题」
     * 与「这个课题还没配成员」。两者的处置完全相反。
     */
    public Set<String> configuredProjects() {
        Set<String> codes = new LinkedHashSet<>();
        String sql = "SELECT DISTINCT project_code FROM " + db + ".research_project_member"
                + " WHERE del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                codes.add(rs.getString(1));
            }
        } catch (SQLException | IllegalStateException e) {
            // 查不到就当作「全部未配置」：宁可多给可见性，也不要一次查询失败
            // 让所有课题对所有人消失
            return new LinkedHashSet<>();
        }
        return codes;
    }

    /** 供其他服务判断课题可见性：返回 null 表示不限制（ADMIN） */
    public Set<String> visibleProjects(String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) {
            return null;
        }
        Set<String> codes = new LinkedHashSet<>();
        String sql = "SELECT DISTINCT project_code FROM " + db + ".research_project_member"
                + " WHERE username = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    codes.add(rs.getString(1));
                }
            }
        } catch (SQLException | IllegalStateException e) {
            return null;
        }
        return codes;
    }
}
