package com.ccr.web;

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
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 科研课题管理。
 *
 * <p><b>本类替换掉的是 {@code PlaceholderData.projects()} 里 4 条写死的课题</b>
 * （「脓毒症早期乳酸清除率与预后／张医生／60%」等）。那 4 条的危害在于：
 * 它们看起来像真实在研课题，评审的人会以为平台已经在被使用，
 * 而实际上一个课题都不能创建、不能修改、不能结题。
 *
 * <p><b>为什么课题要存队列快照（{@code cohort_filter} + {@code cohort_size}）：</b>
 * 同样的筛选条件在不同时间跑出的队列不同（新病人入科、结局变化）。
 * 论文发表后若有人想复现，必须能回到「当时那一批患者」，而不是「现在符合条件的患者」。
 * 不存快照的课题管理只是任务清单，不是科研资产管理。
 *
 * <p><b>所有写操作都落 {@code research_project}，不碰任何临床源表。</b>
 */
@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);

    /** 合法阶段。与前端下拉一致；不在集合内的值拒绝写入。 */
    static final List<String> STAGES = List.of("draft", "data_prep", "analysis", "writing", "closed");

    /** 合法状态。 */
    static final List<String> STATUSES = List.of("active", "paused", "closed");

    private final DataSourceRegistry registry;
    private final String db;

    public ProjectService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /**
     * 课题列表。
     *
     * <p>返回 {@code degraded} + {@code note} 的时机：表不存在时给出可执行提示，
     * 而不是返回一个前端无法区分的空数组。空数组会让人以为「还没建课题」，
     * 而真实情况是「表没建、功能不可用」—— 这两种状态必须区分。
     */
    public Map<String, Object> list() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> rows = new ArrayList<>();

        try (Connection c = registry.getResearch().getConnection()) {
            String sql = "SELECT project_code, project_name, owner_name, stage, progress, "
                    + "project_status, cohort_size, ethic_no, description, create_time "
                    + "FROM " + db + ".research_project WHERE del_flag = '0' "
                    + "ORDER BY project_status, create_time DESC";
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("projectCode", rs.getString("project_code"));
                    r.put("projectName", rs.getString("project_name"));
                    r.put("ownerName", rs.getString("owner_name"));
                    r.put("stage", rs.getString("stage"));
                    r.put("progress", rs.getInt("progress"));
                    r.put("projectStatus", rs.getString("project_status"));
                    r.put("cohortSize", rs.getObject("cohort_size"));
                    r.put("ethicNo", rs.getString("ethic_no"));
                    r.put("description", rs.getString("description"));
                    Timestamp t = rs.getTimestamp("create_time");
                    r.put("createTime", t == null ? null : t.toLocalDateTime().toString());
                    rows.add(r);
                }
            }
            m.put("rows", rows);
            m.put("total", rows.size());

            // 摘要：按状态分组计数。前端顶部三个小卡片用它，不必自己遍历
            Map<String, Integer> byStatus = new LinkedHashMap<>();
            for (String s : STATUSES) {
                byStatus.put(s, 0);
            }
            for (Map<String, Object> r : rows) {
                String s = String.valueOf(r.get("projectStatus"));
                byStatus.merge(s, 1, Integer::sum);
            }
            m.put("byStatus", byStatus);
        } catch (SQLException e) {
            // 表不存在（015 脚本未执行）是首次升级最常见的情形，单独给可执行提示
            if (isMissingTable(e)) {
                m.put("degraded", true);
                m.put("note", "课题表尚未创建：请执行 sql 目录下的 015_research_project.sql"
                        + "（install.sh 重跑会自动补上）。在此之前课题功能不可用。");
                m.put("rows", List.of());
            } else {
                log.error("课题列表查询失败", e);
                m.put("error", "数据库查询失败：" + e.getMessage());
                m.put("rows", List.of());
            }
        }
        return m;
    }

    /** 新建课题。返回新课题的编码，供前端跳转或提示。 */
    public Map<String, Object> create(Map<String, String> body) {
        String name = trim(body.get("projectName"));
        if (name == null || name.isEmpty()) {
            return fail("课题名称不能为空");
        }
        String owner = trim(body.get("ownerName"));
        String stage = normalizeStage(body.get("stage"));
        if (stage == null) {
            return fail("阶段取值不合法，允许：" + String.join(" / ", STAGES));
        }
        int progress = clampProgress(body.get("progress"));
        String ethic = trim(body.get("ethicNo"));
        String desc = trim(body.get("description"));
        String filter = trim(body.get("cohortFilter"));

        // 课题编码由名称生成：中文名不适合直接做编码，改用时间戳序号，
        // 保证唯一且可读（PRJ-20261104-001）
        String code = nextProjectCode();

        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + db + ".research_project "
                     + "(project_code, project_name, owner_name, stage, progress, project_status, "
                     + " ethic_no, description, cohort_filter, del_flag, create_by, create_time) "
                     + "VALUES (?,?,?,?,?,?,?,?,?,'0',?,?)")) {
            LocalDateTime now = LocalDateTime.now();
            ps.setString(1, code);
            ps.setString(2, name);
            ps.setString(3, owner);
            ps.setString(4, stage);
            ps.setInt(5, progress);
            ps.setString(6, "active");
            ps.setString(7, ethic);
            ps.setString(8, desc);
            ps.setString(9, filter);
            ps.setString(10, "web");
            ps.setTimestamp(11, Timestamp.valueOf(now));
            ps.executeUpdate();

            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("projectName", name);
            return ok;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return fail("课题表尚未创建，请先执行 015_research_project.sql");
            }
            log.error("新建课题失败", e);
            return fail("新建失败：" + e.getMessage());
        }
    }

    /** 更新课题的阶段与进度。只允许改这两项 + 状态，避免误改编码。 */
    public Map<String, Object> update(String code, Map<String, String> body) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        String stage = body.get("stage") == null ? null : normalizeStage(body.get("stage"));
        String status = body.get("projectStatus");
        if (status != null && !STATUSES.contains(status)) {
            return fail("状态取值不合法，允许：" + String.join(" / ", STATUSES));
        }

        StringBuilder sql = new StringBuilder("UPDATE " + db + ".research_project SET ");
        List<Object> args = new ArrayList<>();
        boolean any = false;
        if (stage != null) {
            sql.append("stage = ?");
            args.add(stage);
            any = true;
        }
        if (body.get("progress") != null) {
            if (any) sql.append(", ");
            sql.append("progress = ?");
            args.add(clampProgress(body.get("progress")));
            any = true;
        }
        if (status != null) {
            if (any) sql.append(", ");
            sql.append("project_status = ?");
            args.add(status);
            any = true;
        }
        if (!any) {
            return fail("没有可更新的字段（stage / progress / projectStatus）");
        }
        sql.append(", update_by = ?, update_time = ? WHERE project_code = ? AND del_flag = '0'");
        args.add("web");
        args.add(Timestamp.valueOf(LocalDateTime.now()));
        args.add(code);

        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            int n = ps.executeUpdate();
            if (n == 0) {
                return fail("未找到课题：" + code);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("updated", n);
            return ok;
        } catch (SQLException e) {
            log.error("更新课题失败", e);
            return fail("更新失败：" + e.getMessage());
        }
    }

    /** 软删课题。不物理删除：历史课题可能已被论文引用，行必须留痕。 */
    public Map<String, Object> delete(String code) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE " + db + ".research_project SET del_flag = '1', "
                     + "del_by = ?, del_time = ? WHERE project_code = ? AND del_flag = '0'")) {
            ps.setString(1, "web");
            ps.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
            ps.setString(3, code);
            int n = ps.executeUpdate();
            if (n == 0) {
                return fail("未找到课题：" + code);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("deleted", n);
            return ok;
        } catch (SQLException e) {
            log.error("删除课题失败", e);
            return fail("删除失败：" + e.getMessage());
        }
    }

    // ---------- 内部 ----------

    /**
     * 生成下一个课题编码：PRJ-yyyyMMdd-NNN，NNN 是当天序号。
     *
     * <p>不用「查最大 id +1」：并发创建时会撞号，而 UNIQUE 约束会让
     * 第二个请求直接失败。这里在 INSERT 失败时由调用方报错即可 ——
     * 单机单用户场景并发建课题极少，为它加分布式锁不值得。
     */
    private String nextProjectCode() {
        String day = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        String prefix = "PRJ-" + day + "-";
        int n = 1;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM " + db + ".research_project WHERE project_code LIKE ?")) {
            ps.setString(1, prefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    n = rs.getInt(1) + 1;
                }
            }
        } catch (SQLException e) {
            // 取不到序号就退回时间戳，宁可编码难看也不要建不了课题
            return "PRJ-" + day + "-" + System.currentTimeMillis() % 10000;
        }
        return String.format("%s%03d", prefix, n);
    }

    private String normalizeStage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "draft";
        }
        String s = raw.trim().toLowerCase();
        return STAGES.contains(s) ? s : null;
    }

    private int clampProgress(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(0, Math.min(100, v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String trim(String s) {
        return s == null ? null : s.trim();
    }

    private Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        return m;
    }

    /** 表不存在（MySQL 1146 / DM8 -2101）判定。取 SQLState 与错误码双判。 */
    static boolean isMissingTable(SQLException e) {
        String state = e.getSQLState();
        int code = e.getErrorCode();
        // MySQL: 42S02 / 1146；DM8: 42000 且 -2101
        return "42S02".equals(state) || code == 1146 || code == -2101
                || (e.getMessage() != null && e.getMessage().toLowerCase().contains("doesn't exist"));
    }
}
