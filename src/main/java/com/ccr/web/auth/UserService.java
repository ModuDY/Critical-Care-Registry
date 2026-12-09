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

    /**
     * 通知引擎。可空（setter 注入）：账号与成员管理与通知是两件事，
     * 没有通知引擎时成员照常能加。
     */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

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
        if (!validRole(role)) {
            return err("角色不合法：" + role);
        }
        String r = RolePolicy.normalize(role);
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
            change(c, ps::executeUpdate, actor, "USER_CREATE", "USER", name,
                    "角色=" + r, ip);
        } catch (SQLException | IllegalStateException e) {
            log.error("建账号失败 {}：{}", name, e.getMessage());
            return err("写入失败：" + e.getMessage());
        }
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
        if (role != null && !role.isBlank() && !validRole(role)) {
            return err("角色不合法：" + role);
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
            change(c, ps::executeUpdate, actor, "ACTIVE".equals(newStatus) ? "USER_UPDATE" : "USER_DISABLE",
                    "USER", name, "角色 " + current.get("role") + " -> " + newRole
                            + "，状态 " + current.get("status") + " -> " + newStatus, ip);
        } catch (SQLException | IllegalStateException e) {
            return err("更新失败：" + e.getMessage());
        }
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
            change(c, ps::executeUpdate, actor, "PASSWORD_RESET", "USER", name, null, ip);
        } catch (SQLException | IllegalStateException e) {
            return err("重置失败：" + e.getMessage());
        }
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
        // 包含已移除成员的历史；撤销全部成员不等于从未配置过权限。
        m.put("configured", configuredProjects().contains(projectCode));
        return m;
    }

    public Map<String, Object> addMember(String projectCode, String username, String memberRole,
                                         String actor, String ip) {
        if (!resourceExists("research_project", "project_code", projectCode)) return err("课题不存在或已删除");
        String role = memberRole == null || memberRole.isBlank() ? "RA" : memberRole.trim().toUpperCase();
        if (!List.of("PI", "CO_PI", "RA", "ANALYST", "VIEWER", "ENTERER").contains(role)) {
            return err("项目角色不合法：" + memberRole);
        }
        // 前后空白一律在入口去掉：下面既要按它做唯一键查找，又要把它写进
        // 通知正文（#username#）。两处用同一个值，才不会出现「库里是 a，
        // 通知里是 ' a'」这种看着一样却查不到的差异。
        String who = username == null ? "" : username.trim();
        if (loadUser(who) == null) {
            // 成员必须是已有账号：允许挂一个不存在的登录名，等于埋一条
            // 「永远登录不上」的授权记录，事后没人能解释它是谁
            return err("账号不存在：" + who);
        }
        // 唯一键 uq_research_project_member(project_code, username) **不含 del_flag**，
        // 所以「移除成员 → 再加回来」如果走纯 INSERT 必然撞 1062，然后被下面的
        // isDuplicate 翻译成「该账号已是本项目成员，如需改角色请先移除再添加」——
        // 而用户刚刚就是移除了才来加的，这句提示自相矛盾。
        //
        // 做法与 grantAcl / ProjectService.markStep 同一套：先 SELECT 探存在性，
        // 再决定 INSERT 还是 UPDATE。不用「影响 0 行就 INSERT」：重复提交同一个
        // 角色时内容没变、返回 0，会被误判成「不存在」再撞 1062。
        // SELECT 不加 {@code del_flag='0'}：已撤销的行必须看得见，否则绕回原点。
        //
        // 复活时**必须把 member_role 一并更新成本次提交的角色**：
        // 「移除（RA）→ 作为 PI 加回来」如果行复活了但角色还停在 RA，
        // 页面显示的是 PI、库里是 RA，这种不一致比直接报错难查得多。
        String sel = "SELECT del_flag, member_role FROM " + db + ".research_project_member"
                + " WHERE project_code = ? AND username = ?";
        String upd = "UPDATE " + db + ".research_project_member"
                + " SET member_role = ?, del_flag = '0', del_by = NULL, del_time = NULL,"
                + " update_by = ?, update_time = ?"
                + " WHERE project_code = ? AND username = ?";
        String sql = "INSERT INTO " + db + ".research_project_member"
                + " (project_code, username, member_role, del_flag, create_by, create_time)"
                + " VALUES (?,?,?,'0',?,?)";
        String when = LocalDateTime.now().format(TS);
        try (Connection c = registry.getResearch().getConnection()) {
            boolean exists = false;
            boolean active = false;
            String oldRole = null;
            try (PreparedStatement q = c.prepareStatement(sel)) {
                q.setString(1, projectCode);
                q.setString(2, who);
                try (ResultSet rs = q.executeQuery()) {
                    if (rs.next()) {
                        exists = true;
                        active = !"1".equals(rs.getString(1));
                        oldRole = rs.getString(2);
                    }
                }
            }
            if (exists && active) {
                // 真·重复添加。这里才该提示，而不是让 1062 去猜。
                return err("该账号已是本项目成员（当前项目角色：" + oldRole
                        + "）。如需改角色请先移除再添加");
            }
            if (exists) {
                try (PreparedStatement ps = c.prepareStatement(upd)) {
                    ps.setString(1, role);
                    ps.setString(2, actor);
                    ps.setString(3, when);
                    ps.setString(4, projectCode);
                    ps.setString(5, who);
                    change(c, ps::executeUpdate, actor, "MEMBER_ADD", "PROJECT", projectCode,
                            "成员=" + who + " 项目角色=" + role, ip);
                }
            } else {
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, projectCode);
                    ps.setString(2, who);
                    ps.setString(3, role);
                    ps.setString(4, actor);
                    ps.setString(5, when);
                    change(c, ps::executeUpdate, actor, "MEMBER_ADD", "PROJECT", projectCode,
                            "成员=" + who + " 项目角色=" + role, ip);
                }
            }
        } catch (SQLException e) {
            // 走到这里基本只剩「两个实例同时首次添加同一个人」这一种可能：
            // 那确实是重复，提示里说清楚即可，不要再把它当成"已存在"的常规路径。
            if (isDuplicate(e)) {
                return err("该账号已被同时加入本项目（并发重复提交），请刷新后确认当前角色");
            }
            return err("写入失败：" + e.getMessage());
        }
        // 成员新增 → 通知。接收人由规则决定（030 里没有为此事件种规则，
        // 需要"新人进组告诉 PI"的院方在页面上加一条即可，不必改代码）。
        // bizCode 用「课题+成员」：同一个人被移除再加回来应当再通知一次，
        // 而同一课题里加不同人不能被去重吞掉。
        // 注意 bizCode 里的成员名必须与库里同一个值（who）：否则「移除再加回」
        // 会因空白差异被当成不同的人，去重窗口就白开了。
        // 整块 try/catch：通知失败不许让"成员已加成功"变成报错。
        try {
            if (notifyEngine != null) {
                java.util.Map<String, Object> ctx = new java.util.LinkedHashMap<>();
                ctx.put("bizType", "PROJECT");
                ctx.put("bizCode", projectCode + "#" + who);
                ctx.put("projectCode", projectCode);
                ctx.put("actor", actor);
                java.util.Map<String, Object> vars = new java.util.LinkedHashMap<>();
                vars.put("projectCode", projectCode);
                vars.put("username", who);
                vars.put("memberRole", role);
                vars.put("actor", actor);
                ctx.put("vars", vars);
                notifyEngine.emit("MEMBER_ADDED", ctx);
            }
        } catch (Exception ignored) {
            log.warn("成员新增通知未发出（成员已加成功）: project={}, user={}", projectCode, who);
        }
        return ok("已添加成员 " + who);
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
            n = change(c, ps::executeUpdate, actor, "MEMBER_REMOVE", "PROJECT", projectCode,
                    "成员=" + username, ip);
        } catch (SQLException | IllegalStateException e) {
            return err("移除失败：" + e.getMessage());
        }
        if (n == 0) {
            return err("该账号不是本项目成员");
        }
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
        if (!resourceExists("research_dataset", "dataset_code", datasetCode)) return err("数据集不存在或已删除");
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
        if ("ROLE".equals(type)) {
            if (!validRole(who)) return err("角色不合法：" + who);
            who = RolePolicy.normalize(who);
        }
        // 唯一键 uq_research_dataset_acl(dataset_code, grantee_type, grantee) **不含 del_flag**，
        // 所以不能「先软删再插入」：连接未关自动提交，UPDATE 一提交，旧行仍占着
        // 那个唯一键，随后 INSERT 必然撞 1062（Duplicate entry）。这在「改级别」
        // 与「撤销后再授权」两条路上都是 100% 复现的。
        //
        // 做法与 {@code ProjectService.markStep} 同一套：**先 SELECT 探存在性，
        // 再决定 INSERT 还是 UPDATE**。不能用「UPDATE 影响 0 行就 INSERT」——
        // 驱动返回的是 affected rows 而不是 matched rows，重复授权成同一级别时
        // 内容没变、返回 0，会被误判成「不存在」而走 INSERT，照样撞 1062；
        // 而 affected-rows 语义还受 {@code useAffectedRows} 开关影响，换方言
        // （DM）可能表现不同。（ProjectService 里那段注释记的是同一个坑。）
        //
        // SELECT 不能加 {@code AND del_flag='0'}：加了就看不见已撤销的行，
        // 判定成「无行」→ INSERT → 正好绕回 1062。
        //
        // 副作用（有意接受）：UPDATE 原地改会复用同一行 id，于是「撤销 → 再授权」
        // 在 ACL 表上**看不出痕迹**。那段历史在 job_audit_log 里（ACL_REVOKE / ACL_GRANT
        // 各一条，带操作人与级别），不是丢了。要查「某人什么时候被撤过权」请看审计，不要看本表。
        String sel = "SELECT del_flag FROM " + db + ".research_dataset_acl"
                + " WHERE dataset_code = ? AND grantee_type = ? AND grantee = ?";
        String upd = "UPDATE " + db + ".research_dataset_acl"
                + " SET access_level = ?, granted_by = ?, granted_time = ?,"
                + " del_flag = '0', del_by = NULL, del_time = NULL,"
                + " update_by = ?, update_time = ?"
                + " WHERE dataset_code = ? AND grantee_type = ? AND grantee = ?";
        String ins = "INSERT INTO " + db + ".research_dataset_acl"
                + " (dataset_code, grantee_type, grantee, access_level, granted_by, granted_time,"
                + "  del_flag, create_by, create_time) VALUES (?,?,?,?,?,?,'0',?,?)";
        String now = LocalDateTime.now().format(TS);
        try (Connection c = registry.getResearch().getConnection()) {
            // ① 无行 → INSERT；② 有行（含已撤销的）→ UPDATE 改级别并把 del_flag 复位。
            // ② 一条 UPDATE 同时覆盖「改级别」与「复活」，不分支只为少写一条 SQL。
            boolean exists = false;
            try (PreparedStatement q = c.prepareStatement(sel)) {
                q.setString(1, datasetCode);
                q.setString(2, type);
                q.setString(3, who);
                try (ResultSet rs = q.executeQuery()) {
                    exists = rs.next();
                }
            }
            if (exists) {
                try (PreparedStatement ps = c.prepareStatement(upd)) {
                    ps.setString(1, level);
                    ps.setString(2, actor);
                    ps.setString(3, now);
                    ps.setString(4, actor);
                    ps.setString(5, now);
                    ps.setString(6, datasetCode);
                    ps.setString(7, type);
                    ps.setString(8, who);
                    change(c, ps::executeUpdate, actor, "ACL_GRANT", "DATASET", datasetCode,
                            type + "=" + who + " 级别=" + level, ip);
                }
            } else {
                // 走到这里说明这个键从来没被授予过。两个实例同时首次授予同一个键
                // 仍可能各自 INSERT 一次而让后者撞 1062 —— 单实例部署不会出现，
                // 且失败方拿到的是明确的"授权失败：Duplicate entry"，不会静默。
                try (PreparedStatement ps = c.prepareStatement(ins)) {
                    ps.setString(1, datasetCode);
                    ps.setString(2, type);
                    ps.setString(3, who);
                    ps.setString(4, level);
                    ps.setString(5, actor);
                    ps.setString(6, now);
                    ps.setString(7, actor);
                    ps.setString(8, now);
                    change(c, ps::executeUpdate, actor, "ACL_GRANT", "DATASET", datasetCode,
                            type + "=" + who + " 级别=" + level, ip);
                }
            }
        } catch (SQLException | IllegalStateException e) {
            return err("授权失败：" + e.getMessage());
        }
        return ok("已授权 " + who + " 为 " + level);
    }

    public Map<String, Object> revokeAcl(String datasetCode, String granteeType, String grantee,
                                         String actor, String ip) {
        String type = granteeType == null ? "" : granteeType.trim().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("USER", "ROLE").contains(type)) return err("授权对象类型只能是 USER 或 ROLE");
        if (grantee == null || grantee.isBlank()) return err("授权对象不能为空");
        String who = "ROLE".equals(type) ? RolePolicy.normalize(grantee) : grantee.trim();
        String sql = "UPDATE " + db + ".research_dataset_acl SET del_flag = '1',"
                + " del_by = ?, del_time = ? WHERE dataset_code = ?"
                + " AND grantee_type = ? AND grantee = ? AND del_flag = '0'";
        int n;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, actor);
            ps.setString(2, LocalDateTime.now().format(TS));
            ps.setString(3, datasetCode);
            ps.setString(4, type);
            ps.setString(5, who);
            n = change(c, ps::executeUpdate, actor, "ACL_REVOKE", "DATASET", datasetCode,
                    type + "=" + who, ip);
        } catch (SQLException | IllegalStateException e) {
            return err("撤销失败：" + e.getMessage());
        }
        if (n == 0) {
            return err("没有这条授权记录");
        }
        return ok("已撤销授权");
    }

    // ================================================================
    // 访问判定
    // ================================================================

    /**
     * 显式 ACL 优先；有 ACL 历史但无有效匹配即拒绝。
     * 无 ACL 历史时按所属项目继承。独立数据集默认私有，权限库异常拒绝访问。
     * 录入员不能读取分析资产；角色能力还需由调用入口独立校验。
     */
    public String datasetAccess(String datasetCode, String username, String role) {
        if (datasetCode == null || datasetCode.isBlank()) return null;
        if ("ADMIN".equals(RolePolicy.normalize(role))) {
            return "EDIT";
        }
        // 录入能力与读取分析资产分离，ACL 也不能提升角色的操作上限。
        if ("ENTERER".equals(RolePolicy.normalize(role))) return null;
        try (Connection c = registry.getResearch().getConnection()) {
            String projectCode;
            try (PreparedStatement ps = c.prepareStatement("SELECT project_code FROM " + db
                    + ".research_dataset WHERE dataset_code = ? AND del_flag = '0'")) {
                ps.setString(1, datasetCode);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    projectCode = rs.getString(1);
                }
            }
            String acl = "SELECT grantee_type, grantee, access_level FROM "
                    + db + ".research_dataset_acl WHERE dataset_code = ? AND del_flag = '0'";
            String userLevel = null;
            String roleLevel = null;
            try (PreparedStatement ps = c.prepareStatement(acl)) {
                ps.setString(1, datasetCode);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String type = rs.getString("grantee_type");
                        String who = rs.getString("grantee");
                        if ("USER".equals(type) && username != null && username.equals(who)) {
                            userLevel = maxLevel(userLevel, rs.getString("access_level"));
                        } else if ("ROLE".equals(type) && RolePolicy.normalize(role).equals(who)) {
                            roleLevel = maxLevel(roleLevel, rs.getString("access_level"));
                        }
                    }
                }
            }
            if (userLevel != null) return userLevel;
            if (roleLevel != null) return roleLevel;
            // 配置过 ACL 即进入显式授权模式；撤销最后一条也不能恢复继承。
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM " + db
                    + ".research_dataset_acl WHERE dataset_code = ?")) {
                ps.setString(1, datasetCode);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return null;
                }
            }
            if (projectCode == null || projectCode.isBlank()) {
                return null;
            }
            // 第 4 条：课题已删就直接拒绝，不往第 5 条「未配置成员即开放只读」落。
            // 判据是「数据集挂着的那个课题还在不在」——课题目录是这张表的
            // 授权依据的根，根没了，整条继承链就不该再产出任何级别。
            // 不用 JOIN 一次取回（下面成员查询还要用 project_code）：
            // 这里只判存在性，多一次按主键的点查比在 SQL 里串三张表更难读错。
            String owner = "SELECT del_flag FROM " + db + ".research_project"
                    + " WHERE project_code = ?";
            boolean projectAlive = false;
            try (PreparedStatement ps = c.prepareStatement(owner)) {
                ps.setString(1, projectCode);
                try (ResultSet rs = ps.executeQuery()) {
                    // 同一编码理论上只有一行（uq_research_project_code），
                    // 软删后编码可复用会短暂有两行 —— 只要有一行活着就算活
                    while (rs.next()) {
                        if (!"1".equals(rs.getString(1))) {
                            projectAlive = true;
                        }
                    }
                }
            }
            if (!projectAlive) {
                log.debug("数据集所属课题已删或不存在，拒绝按课题继承授权：dataset={}, project={}",
                        datasetCode, projectCode);
                return null;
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
                    + " WHERE project_code = ?";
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
            log.warn("数据集访问判定失败，拒绝访问（dataset={}）：{}", datasetCode, e.getMessage());
            return null;
        }
    }

    /** 是否至少具备某级别。EDIT > EXPORT > READ */
    public static boolean atLeast(String actual, String required) {
        return rank(required) > 0 && rank(actual) >= rank(required);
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
                + " WHERE project_code IS NOT NULL";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                codes.add(rs.getString(1));
            }
        } catch (SQLException | IllegalStateException e) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "权限配置暂不可用，请稍后重试");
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
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "权限配置暂不可用，请稍后重试");
        }
        return codes;
    }

    private static boolean validRole(String role) {
        if (role == null) return false;
        String value = role.trim().toUpperCase(java.util.Locale.ROOT);
        return RolePolicy.ROLES.contains(value) || "RESEARCHER".equals(value);
    }

    private boolean resourceExists(String table, String key, String code) {
        // 表名和列名仅来自本类两个固定调用点，用户输入只进入绑定参数。
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT 1 FROM " + db + "." + table
                     + " WHERE " + key + " = ? AND del_flag = '0'")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        } catch (SQLException | IllegalStateException e) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "权限配置暂不可用，请稍后重试");
        }
    }

    /** 项目读兼容存量；写入必须为成员或尚未配置成员的新建项目创建者。 */
    public String projectAccess(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return "EDIT";
        String sql = "SELECT create_by FROM " + db
                + ".research_project WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection()) {
            String creator;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    creator = rs.getString(1);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT member_role FROM " + db
                    + ".research_project_member WHERE project_code = ? AND username = ? AND del_flag = '0'")) {
                ps.setString(1, code);
                ps.setString(2, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return switch (rs.getString(1)) {
                        case "PI", "CO_PI", "RA" -> "EDIT";
                        case "ANALYST" -> "EXPORT";
                        default -> "READ";
                    };
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM " + db
                    + ".research_project_member WHERE project_code = ?")) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return null;
                }
            }
            return username != null && username.equals(creator) ? "EDIT" : "READ";
        } catch (SQLException | IllegalStateException e) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "权限配置暂不可用，请稍后重试");
        }
    }

    public boolean canManageProject(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        if (!RolePolicy.can(role, RolePolicy.Capability.ACL_MANAGE)) return false;
        Map<String, Object> members = listMembers(code);
        if (Boolean.TRUE.equals(members.get("degraded"))) return false;
        Object raw = members.get("rows");
        if (raw instanceof List<?> rows) {
            for (Object item : rows) {
                if (item instanceof Map<?, ?> row && username.equals(row.get("username"))) {
                    return List.of("PI", "CO_PI").contains(row.get("memberRole"));
                }
            }
        }
        // 无任何成员历史的创建者可完成首次配置。
        return !Boolean.TRUE.equals(members.get("configured"))
                && atLeast(projectAccess(code, username, role), "EDIT");
    }

    public boolean canManageDataset(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        String project;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT project_code FROM " + db
                     + ".research_dataset WHERE dataset_code = ? AND del_flag = '0'")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return false;
                project = rs.getString(1);
            }
        } catch (SQLException | IllegalStateException e) {
            return false;
        }
        return project != null && canManageProject(project, username, role);
    }

    /** 原地降权，不需要先移除成员，因此不会出现临时重新公开或失去管理者的窗口。 */
    public Map<String, Object> updateMember(String code, String username, String memberRole,
                                           String actor, String ip) {
        String role = memberRole == null ? "" : memberRole.trim().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("PI", "CO_PI", "RA", "ANALYST", "VIEWER", "ENTERER").contains(role)) {
            return err("项目角色不合法");
        }
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE " + db
                     + ".research_project_member SET member_role = ?, update_by = ?, update_time = ?"
                     + " WHERE project_code = ? AND username = ? AND del_flag = '0'")) {
            ps.setString(1, role);
            ps.setString(2, actor);
            ps.setString(3, LocalDateTime.now().format(TS));
            ps.setString(4, code);
            ps.setString(5, username);
            if (change(c, ps::executeUpdate, actor, "MEMBER_UPDATE", "PROJECT", code,
                    "成员=" + username + " 项目角色=" + role, ip) == 0) return err("该账号不是本项目成员");
        } catch (SQLException | IllegalStateException e) {
            return err("成员权限更新失败");
        }
        return ok("已更新成员权限");
    }

    @FunctionalInterface
    private interface SqlChange { int execute() throws SQLException; }

    /** 权限变更与审计同事务，审计不可写时保留原有授权。 */
    private int change(Connection c, SqlChange mutation, String actor, String action,
                       String kind, String target, String detail, String ip) throws SQLException {
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            int count = mutation.execute();
            if (count > 0) audit.writeRequired(c, actor, null, action, kind, target, detail, ip);
            c.commit();
            return count;
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally { c.setAutoCommit(autoCommit); }
    }
}
