package com.ccr.web.auth;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.AuthService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 独立研究录入，不修改临床事实表。仅接收研究编号与有限的结构化字段。 */
@Service
public class ResearchEntryService {
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private final DataSourceRegistry registry;
    private final UserService users;
    private final AuditService audit;
    private final ObjectMapper json;
    private final String db;

    public ResearchEntryService(DataSourceRegistry registry, DataSourceProperties props,
                                UserService users, AuditService audit, ObjectMapper json) {
        this.registry = registry;
        this.users = users;
        this.audit = audit;
        this.json = json;
        this.db = props.getResearch().getSchemas().getCore();
    }

    private void requireAccess(String code, AuthService.Session s) {
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.DATA_ENTRY)) deny();
        if ("ADMIN".equals(RolePolicy.normalize(s.role()))) return;
        if (!UserService.atLeast(users.projectAccess(code, s.user(), s.role()), "READ")) deny();
        Map<String, Object> members = users.listMembers(code);
        if (Boolean.TRUE.equals(members.get("degraded"))) unavailable();
        Object raw = members.get("rows");
        if (raw instanceof List<?> rows) {
            for (Object item : rows) {
                if (item instanceof Map<?, ?> row && s.user().equals(row.get("username"))
                        && List.of("PI", "CO_PI", "RA", "ENTERER").contains(row.get("memberRole"))) return;
            }
        }
        deny();
    }

    public Map<String, Object> list(String code, AuthService.Session s, int limit) {
        requireAccess(code, s);
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT record_code, subject_code, values_json, revision_no, update_by, update_time FROM "
                + db + ".research_data_entry WHERE project_code = ? AND del_flag = '0'"
                + " ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 100));
        try (Connection c = registry.getResearch().getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("recordCode", rs.getString(1));
                    row.put("subjectCode", rs.getString(2));
                    row.put("values", json.readValue(rs.getString(3), Map.class));
                    row.put("revision", rs.getInt(4));
                    row.put("updateBy", rs.getString(5));
                    row.put("updateTime", rs.getString(6));
                    rows.add(row);
                }
            }
        } catch (SQLException | JsonProcessingException e) {
            unavailable();
        }
        return Map.of("rows", rows, "limit", Math.max(1, Math.min(limit, 100)));
    }

    public Map<String, Object> save(String code, String recordCode, Map<String, Object> body,
                                    AuthService.Session s, String ip, boolean create) {
        requireAccess(code, s);
        String subject = body.get("subjectCode") instanceof String value ? value : "";
        if (!CODE.matcher(recordCode).matches() || !CODE.matcher(subject).matches()) {
            bad("记录编号和研究对象编号仅限 1–64 位字母、数字、下划线、点和横线");
        }
        Object values = body.get("values");
        if (!(values instanceof Map<?, ?> fields) || fields.isEmpty() || fields.size() > 50) {
            bad("请提供 1–50 个研究字段");
        }
        Map<?, ?> fields = (Map<?, ?>) values;
        for (Map.Entry<?, ?> field : fields.entrySet()) {
            if (!(field.getKey() instanceof String key) || !CODE.matcher(key).matches()) bad("研究字段编码不合法");
            Object value = field.getValue();
            if (value != null && !(value instanceof String) && !(value instanceof Number) && !(value instanceof Boolean)) {
                bad("研究字段只允许文字、数字、布尔值或空值");
            }
            if (value != null && value.toString().length() > 128) bad("单个字段不能超过 128 字符");
        }
        String payload;
        try {
            payload = json.writeValueAsString(values);
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "研究字段格式不合法");
        }
        if (payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4000) bad("研究字段总长度不能超过 4000 字节");
        int revision = 0;
        if (body.get("revision") instanceof Number number) {
            if (number.doubleValue() != number.longValue() || number.longValue() < 0
                    || number.longValue() >= Integer.MAX_VALUE) bad("版本号必须为有效的非负整数");
            revision = number.intValue();
        }
        if (!create && revision < 1) bad("修改必须提供当前版本号");
        String now = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String sql = create ? "INSERT INTO " + db + ".research_data_entry"
                + " (subject_code,values_json,update_by,update_time,project_code,record_code,create_by,create_time,revision_no,del_flag)"
                + " VALUES (?,?,?,?,?,?,?,?,1,'0')"
                : "UPDATE " + db + ".research_data_entry SET subject_code=?,values_json=?,update_by=?,update_time=?,"
                + " revision_no=revision_no+1 WHERE project_code=? AND record_code=? AND revision_no=? AND del_flag='0'";
        try (Connection c = registry.getResearch().getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            c.setAutoCommit(false);
            try {
                ps.setString(1, subject);
                ps.setString(2, payload);
                ps.setString(3, s.user());
                ps.setString(4, now);
                ps.setString(5, code);
                ps.setString(6, recordCode);
                if (create) {
                    ps.setString(7, s.user());
                    ps.setString(8, now);
                } else ps.setInt(7, revision);
                if (ps.executeUpdate() != 1) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "记录已被修改或不存在，请刷新后重试");
                }
                audit.writeRequired(c, s.user(), s.role(), create ? "ENTRY_CREATE" : "ENTRY_UPDATE",
                        "ENTRY", code + "/" + recordCode, "版本=" + (create ? 1 : revision + 1), ip);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState()) || e.getErrorCode() == 1062 || e.getErrorCode() == -6602) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "记录编号已存在，请打开原记录修改");
            }
            unavailable();
        }
        return Map.of("ok", true, "recordCode", recordCode, "revision", create ? 1 : revision + 1);
    }

    private static void bad(String message) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private static void deny() { throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账号无本项目的研究录入权限"); }
    private static void unavailable() { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "研究录入暂不可用，请确认权限和数据库迁移状态"); }
}
