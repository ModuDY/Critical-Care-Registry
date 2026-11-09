package com.ccr.web.topic;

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

/**
 * 科研主题：树、标签、课题关联、成果。
 *
 * <p><b>为什么这一层必须有</b>：平台原先只有「课题」。一个课题做完就结束了，
 * 但临床研究的真实形态是主题式的 —— 「脓毒症早期识别」下面挂着 3 个课题、
 * 5 篇论文，跨年延续，而且论文常常同时支撑两个课题。没有主题层，
 * 「树形分类 / 标签 / 跨项目聚合 / 成果展示」四项验收要求都没有落点。
 *
 * <p><b>关于用 {@link JdbcTemplate} 而不是裸 JDBC</b>：平台既有代码是裸 JDBC
 * （Connection/PreparedStatement/ResultSet 三段式），好处是零抽象、坏处是
 * 每个查询都要写 20 行样板，且 {@code rs.getXxx} 的列名拼错只在运行时暴露。
 * 本模块新增 6 个端点、二十余条语句，样板量会盖过业务逻辑；
 * 故改用 JdbcTemplate —— 它仍是同一个连接池、同一套 SQL，只是去掉样板。
 * 这是新增模块的局部选择，不回头改造既有代码（那会把一次功能开发变成重构）。
 *
 * <p><b>时间字段的写法</b>：统一取 {@code Timestamp.valueOf(LocalDateTime.now())}
 * 显式写入，不用数据库的 {@code NOW()}。两种库的时区处理不同（MySQL 受
 * connectionTimeZone 影响，DM8 取服务器本地时间），显式传值才能保证
 * 「界面看到的时间」与「审计记的时间」是同一个时刻。
 */
@Service
public class TopicService {

    private static final Logger log = LoggerFactory.getLogger(TopicService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 层级上限。超过三级时树在 1280px 画布上已经缩进到无空间可用 */
    private static final int MAX_LEVEL = 3;

    private final DataSourceRegistry registry;
    private final String db;

    public TopicService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /** 惰性构造：无库启动（skip-db-checks）时不在容器启动阶段就碰连接池 */
    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 查询
    // ================================================================

    /**
     * 主题树 + 标签字典 + 汇总。
     *
     * <p>一次返回三块而不是分三个接口：页面首屏三者都要用，分三次请求
     * 会出现「树已经出来、标签还没到」的半渲染状态 —— 而标签是树节点上
     * 的颜色块，晚到会让整行按钮左右跳一次。
     */
    public Map<String, Object> tree() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> topics = new ArrayList<>();
        List<Map<String, Object>> tags = new ArrayList<>();
        try {
            JdbcTemplate j = jdbc();
            Map<String, List<Map<String, Object>>> tagsByTopic = tagsByTopic(j);

            String sql = "SELECT topic_code, topic_name, parent_code, topic_level, topic_path,"
                    + " topic_desc, research_field, owner_username, start_year, status, sort_no, create_time"
                    + " FROM " + db + ".research_topic WHERE del_flag = '0'"
                    + " ORDER BY topic_level, sort_no, topic_code";
            List<Map<String, Object>> rows = j.queryForList(sql);

            // 计数一次取完再回填。逐个主题查 count 会是 N+1 次往返：
            // 二十个主题就是二十次网络往返，在院内网络上是可感知的 2–3 秒
            Map<String, Integer> childCount = countBy(j,
                    "SELECT parent_code k, COUNT(*) c FROM " + db + ".research_topic"
                            + " WHERE del_flag = '0' AND parent_code IS NOT NULL GROUP BY parent_code");
            Map<String, Integer> projectCount = countBy(j,
                    "SELECT topic_code k, COUNT(*) c FROM " + db + ".research_topic_project"
                            + " WHERE del_flag = '0' GROUP BY topic_code");
            Map<String, Integer> achieveCount = countBy(j,
                    "SELECT topic_code k, COUNT(*) c FROM " + db + ".research_topic_achievement"
                            + " WHERE del_flag = '0' GROUP BY topic_code");

            for (Map<String, Object> r : rows) {
                String code = str(r.get("topic_code"));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("topicCode", code);
                m.put("topicName", r.get("topic_name"));
                m.put("parentCode", r.get("parent_code"));
                m.put("topicLevel", num(r.get("topic_level")));
                m.put("topicPath", r.get("topic_path"));
                m.put("topicDesc", r.get("topic_desc"));
                m.put("researchField", r.get("research_field"));
                m.put("ownerUsername", r.get("owner_username"));
                m.put("startYear", r.get("start_year"));
                m.put("status", r.get("status"));
                m.put("sortNo", r.get("sort_no"));
                m.put("createTime", ts(r.get("create_time")));
                m.put("tags", tagsByTopic.getOrDefault(code, List.of()));
                m.put("childCount", childCount.getOrDefault(code, 0));
                m.put("projectCount", projectCount.getOrDefault(code, 0));
                m.put("achievementCount", achieveCount.getOrDefault(code, 0));
                topics.add(m);
            }

            tags = j.queryForList("SELECT tag_code, tag_name, tag_color, tag_desc, status, sort_no"
                    + " FROM " + db + ".research_topic_tag WHERE del_flag = '0'"
                    + " ORDER BY sort_no, tag_code").stream().map(r -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("tagCode", r.get("tag_code"));
                        m.put("tagName", r.get("tag_name"));
                        m.put("tagColor", r.get("tag_color"));
                        m.put("tagDesc", r.get("tag_desc"));
                        m.put("status", r.get("status"));
                        return m;
                    }).toList();

            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("total", topics.size());
            stats.put("roots", topics.stream().filter(t -> t.get("parentCode") == null).count());
            stats.put("active", topics.stream().filter(t -> "ACTIVE".equals(t.get("status"))).count());
            stats.put("projectLinks", projectCount.values().stream().mapToInt(Integer::intValue).sum());
            stats.put("achievements", achieveCount.values().stream().mapToInt(Integer::intValue).sum());
            out.put("stats", stats);
            out.put("degraded", false);
        } catch (Exception e) {
            // 表不存在时返回空树而不是 500：主题模块是新增的，
            // 脚本漏跑时整页 500 会把「少跑一份脚本」显示成「系统坏了」
            log.warn("科研主题读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", "主题表不可读：" + e.getMessage() + "（请确认 028_topics.sql 已执行）");
            out.put("stats", Map.of("total", 0, "roots", 0, "active", 0,
                    "projectLinks", 0, "achievements", 0));
        }
        out.put("topics", topics);
        out.put("tags", tags);
        return out;
    }

    /** 单个主题的详情：关联课题与成果。点开树节点时才取，不必放进首屏 */
    public Map<String, Object> detail(String code) {
        Map<String, Object> out = new LinkedHashMap<>();
        JdbcTemplate j = jdbc();
        List<Map<String, Object>> t = j.queryForList("SELECT topic_code, topic_name, parent_code, topic_level,"
                + " topic_path, topic_desc, research_field, owner_username, start_year, status, sort_no"
                + " FROM " + db + ".research_topic WHERE del_flag = '0' AND topic_code = ?", code);
        if (t.isEmpty()) {
            out.put("found", false);
            return out;
        }
        Map<String, Object> r = t.get(0);
        Map<String, Object> topic = new LinkedHashMap<>();
        topic.put("topicCode", r.get("topic_code"));
        topic.put("topicName", r.get("topic_name"));
        topic.put("parentCode", r.get("parent_code"));
        topic.put("topicLevel", num(r.get("topic_level")));
        topic.put("topicPath", r.get("topic_path"));
        topic.put("topicDesc", r.get("topic_desc"));
        topic.put("researchField", r.get("research_field"));
        topic.put("ownerUsername", r.get("owner_username"));
        topic.put("startYear", r.get("start_year"));
        topic.put("status", r.get("status"));
        topic.put("sortNo", r.get("sort_no"));
        out.put("topic", topic);

        // 关联课题带上课题名与阶段：只给编码的话，页面要再查一次课题列表。
        // 注意课题表的负责人列是 owner_name（不是 owner_username）——
        // 与账号表的 username 同名不同义，这里写成 owner_name 才对得上 015 脚本。
        out.put("projects", j.queryForList(
                "SELECT tp.project_code, tp.relation_type, p.project_name, p.stage, p.owner_name"
                        + " FROM " + db + ".research_topic_project tp"
                        + " LEFT JOIN " + db + ".research_project p"
                        + "   ON p.project_code = tp.project_code AND p.del_flag = '0'"
                        + " WHERE tp.del_flag = '0' AND tp.topic_code = ?"
                        + " ORDER BY CASE tp.relation_type WHEN 'CORE' THEN 0 WHEN 'RELATED' THEN 1 ELSE 2 END,"
                        + " tp.project_code", code).stream().map(x -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("projectCode", x.get("project_code"));
                            m.put("projectName", x.get("project_name"));
                            m.put("stage", x.get("stage"));
                            m.put("ownerUsername", x.get("owner_name"));
                            m.put("relationType", x.get("relation_type"));
                            return m;
                        }).toList());

        out.put("achievements", j.queryForList(
                "SELECT achieve_code, achieve_type, title, authors, journal, publish_date, doi,"
                        + " impact_factor, note FROM " + db + ".research_topic_achievement"
                        + " WHERE del_flag = '0' AND topic_code = ?"
                        + " ORDER BY publish_date DESC, achieve_code DESC", code).stream().map(x -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("achieveCode", x.get("achieve_code"));
                            m.put("achieveType", x.get("achieve_type"));
                            m.put("title", x.get("title"));
                            m.put("authors", x.get("authors"));
                            m.put("journal", x.get("journal"));
                            m.put("publishDate", date(x.get("publish_date")));
                            m.put("doi", x.get("doi"));
                            m.put("impactFactor", x.get("impact_factor"));
                            m.put("note", x.get("note"));
                            return m;
                        }).toList());
        out.put("found", true);
        return out;
    }

    // ================================================================
    // 主题增删改
    // ================================================================

    public Map<String, Object> create(Map<String, Object> body, String actor) {
        String name = trim(str(body, "topicName"));
        if (name == null || name.isEmpty()) {
            return fail("主题名称不能为空");
        }
        String parentCode = trim(str(body, "parentCode"));
        JdbcTemplate j = jdbc();
        String code = nextCode(j, "research_topic", "topic_code", "T-");
        int level = 1;
        String path = "/" + code + "/";
        if (parentCode != null && !parentCode.isEmpty()) {
            List<Map<String, Object>> p = j.queryForList("SELECT topic_level, topic_path, status"
                    + " FROM " + db + ".research_topic WHERE del_flag = '0' AND topic_code = ?", parentCode);
            if (p.isEmpty()) {
                return fail("上级主题不存在：" + parentCode);
            }
            level = num(p.get(0).get("topic_level")) + 1;
            if (level > MAX_LEVEL) {
                return fail("主题层级最多 " + MAX_LEVEL + " 级");
            }
            path = str(p.get(0).get("topic_path")) + code + "/";
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        j.update("INSERT INTO " + db + ".research_topic"
                        + " (topic_code, topic_name, parent_code, topic_level, topic_path, topic_desc,"
                        + " research_field, owner_username, start_year, status, create_by, create_time, sort_no)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                code, name, emptyToNull(parentCode), level, path, trim(str(body, "topicDesc")),
                trim(str(body, "researchField")), trim(str(body, "ownerUsername")),
                intOrNull(body.get("startYear")),
                str(body, "status") == null ? "ACTIVE" : str(body, "status"), actor, now,
                intOr(body.get("sortNo"), 100));
        Map<String, Object> ok = ok("已创建主题：" + code);
        ok.put("topicCode", code);
        return ok;
    }

    /**
     * 改主题。
     *
     * <p><b>改父节点要重算整棵子树的 path</b>，否则「取子孙」的
     * {@code LIKE '/A/%'} 会把已经搬走的节点继续算进来 —— 那是一个
     * 静默的数据错误：列表看着对，统计多算了一批人。
     * 这里只处理三级以内的树，直接广度遍历重写，不做递归 CTE
     * （MySQL 5.7 与 DM8 对递归 CTE 的支持不一致）。
     */
    public Map<String, Object> update(String code, Map<String, Object> body, String actor) {
        JdbcTemplate j = jdbc();
        List<Map<String, Object>> cur = j.queryForList("SELECT topic_code, parent_code, topic_level,"
                + " topic_path FROM " + db + ".research_topic WHERE del_flag = '0' AND topic_code = ?", code);
        if (cur.isEmpty()) {
            return fail("主题不存在：" + code);
        }
        String oldParent = str(cur.get(0).get("parent_code"));
        String newParent = trim(str(body, "parentCode"));
        boolean parentChanged = !equalsNullSafe(oldParent, newParent);

        int level = num(cur.get(0).get("topic_level"));
        String path = str(cur.get(0).get("topic_path"));
        if (parentChanged) {
            if (code.equals(newParent)) {
                return fail("上级主题不能是自己");
            }
            // 不能挂到自己的后代下：那会形成环，树渲染直接死循环
            String oldPath = path == null ? "" : path;
            if (newParent != null && !newParent.isEmpty()) {
                List<Map<String, Object>> p = j.queryForList("SELECT topic_level, topic_path"
                        + " FROM " + db + ".research_topic WHERE del_flag = '0' AND topic_code = ?", newParent);
                if (p.isEmpty()) {
                    return fail("上级主题不存在：" + newParent);
                }
                String parentPath = str(p.get(0).get("topic_path"));
                if (parentPath != null && parentPath.contains("/" + code + "/")) {
                    return fail("不能把主题挂到自己的子主题下");
                }
                level = num(p.get(0).get("topic_level")) + 1;
                if (level > MAX_LEVEL) {
                    return fail("主题层级最多 " + MAX_LEVEL + " 级");
                }
                path = parentPath + code + "/";
            } else {
                level = 1;
                path = "/" + code + "/";
            }
        }

        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        j.update("UPDATE " + db + ".research_topic SET topic_name = ?, parent_code = ?, topic_level = ?,"
                        + " topic_path = ?, topic_desc = ?, research_field = ?, owner_username = ?,"
                        + " start_year = ?, status = ?, sort_no = ?, update_by = ?, update_time = ?"
                        + " WHERE topic_code = ?",
                coalesce(str(body, "topicName"), str(cur.get(0).get("topic_name"))),
                emptyToNull(newParent), level, path,
                trim(str(body, "topicDesc")), trim(str(body, "researchField")),
                trim(str(body, "ownerUsername")), intOrNull(body.get("startYear")),
                coalesce(str(body, "status"), "ACTIVE"),
                intOr(body.get("sortNo"), 100), actor, now, code);

        if (parentChanged) {
            rewriteDescendantPaths(j, code, path, level, actor, now);
        }
        return ok("已保存");
    }

    /** 逐层重写子孙的 path / level（最多三级，两层循环即可） */
    private void rewriteDescendantPaths(JdbcTemplate j, String code, String path, int level,
                                        String actor, Timestamp now) {
        List<Map<String, Object>> children = j.queryForList("SELECT topic_code FROM "
                + db + ".research_topic WHERE del_flag = '0' AND parent_code = ?", code);
        int childLevel = level + 1;
        for (Map<String, Object> c : children) {
            String childCode = str(c.get("topic_code"));
            String childPath = path + childCode + "/";
            j.update("UPDATE " + db + ".research_topic SET topic_path = ?, topic_level = ?,"
                    + " update_by = ?, update_time = ? WHERE topic_code = ?",
                    childPath, childLevel, actor, now, childCode);
            if (childLevel < MAX_LEVEL) {
                rewriteDescendantPaths(j, childCode, childPath, childLevel, actor, now);
            }
        }
    }

    /**
     * 删主题。
     *
     * <p>有子主题时拒绝，而不是级联删：一次误点删掉整棵子树，
     * 连同挂在下面的成果一起消失，是没有撤销键的系统里最贵的一种操作。
     * 成果不随主题删除而删除 —— 论文是真的，主题分类错了不该让论文消失，
     * 故只把成果移到「未归类」（topic_code 置空），由人工重新归属。
     */
    public Map<String, Object> delete(String code) {
        JdbcTemplate j = jdbc();
        Integer children = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_topic"
                + " WHERE del_flag = '0' AND parent_code = ?", Integer.class, code);
        if (children != null && children > 0) {
            return fail("该主题下有 " + children + " 个子主题，请先删除或移走子主题");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        j.update("UPDATE " + db + ".research_topic SET del_flag = '1', del_time = ? WHERE topic_code = ?",
                now, code);
        j.update("UPDATE " + db + ".research_topic_tag_rel SET del_flag = '1', del_time = ?"
                + " WHERE topic_code = ?", now, code);
        j.update("UPDATE " + db + ".research_topic_project SET del_flag = '1', del_time = ?"
                + " WHERE topic_code = ?", now, code);
        // 成果保留，只解除归属
        j.update("UPDATE " + db + ".research_topic_achievement SET topic_code = '', update_time = ?"
                + " WHERE topic_code = ?", now, code);
        return ok("已删除主题：" + code);
    }

    // ================================================================
    // 标签
    // ================================================================

    public Map<String, Object> createTag(Map<String, Object> body, String actor) {
        String name = trim(str(body, "tagName"));
        if (name == null || name.isEmpty()) {
            return fail("标签名称不能为空");
        }
        JdbcTemplate j = jdbc();
        Integer dup = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_topic_tag"
                + " WHERE del_flag = '0' AND tag_name = ?", Integer.class, name);
        if (dup != null && dup > 0) {
            // 标签名唯一是刻意的：同义标签各建一个，三年后没人知道该用哪个
            return fail("标签「" + name + "」已存在");
        }
        String code = nextCode(j, "research_topic_tag", "tag_code", "TAG-");
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        j.update("INSERT INTO " + db + ".research_topic_tag"
                        + " (tag_code, tag_name, tag_color, tag_desc, status, create_by, create_time, sort_no)"
                        + " VALUES (?,?,?,?,?,?,?,?)",
                code, name, normalizeColor(str(body, "tagColor")), trim(str(body, "tagDesc")),
                "ACTIVE", actor, now, intOr(body.get("sortNo"), 100));
        Map<String, Object> ok = ok("已创建标签：" + code);
        ok.put("tagCode", code);
        return ok;
    }

    public Map<String, Object> deleteTag(String tagCode) {
        JdbcTemplate j = jdbc();
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        Integer used = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_topic_tag_rel"
                + " WHERE del_flag = '0' AND tag_code = ?", Integer.class, tagCode);
        if (used != null && used > 0) {
            return fail("该标签正被 " + used + " 个主题使用，请先移除后再删");
        }
        j.update("UPDATE " + db + ".research_topic_tag SET del_flag = '1', del_time = ?"
                + " WHERE tag_code = ?", now, tagCode);
        return ok("已删除标签：" + tagCode);
    }

    /** 打标。重复打同一个标签不报错（幂等），因为前端是多选，重提一次不该中断 */
    public Map<String, Object> addTag(String topicCode, String tagCode) {
        JdbcTemplate j = jdbc();
        Integer exists = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_topic_tag_rel"
                        + " WHERE topic_code = ? AND tag_code = ? AND del_flag = '0'",
                Integer.class, topicCode, tagCode);
        if (exists != null && exists > 0) {
            return ok("该主题已有此标签");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        j.update("INSERT INTO " + db + ".research_topic_tag_rel"
                + " (topic_code, tag_code, create_time, del_flag) VALUES (?,?,?,'0')",
                topicCode, tagCode, now);
        return ok("已打标");
    }

    public Map<String, Object> removeTag(String topicCode, String tagCode) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        jdbc().update("UPDATE " + db + ".research_topic_tag_rel SET del_flag = '1', del_time = ?"
                + " WHERE topic_code = ? AND tag_code = ?", now, topicCode, tagCode);
        return ok("已移除标签");
    }

    // ================================================================
    // 课题关联（跨项目聚合）
    // ================================================================

    public Map<String, Object> linkProject(String topicCode, Map<String, Object> body) {
        String projectCode = trim(str(body, "projectCode"));
        if (projectCode == null || projectCode.isEmpty()) {
            return fail("课题编码不能为空");
        }
        JdbcTemplate j = jdbc();
        Integer prj = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_project"
                + " WHERE del_flag = '0' AND project_code = ?", Integer.class, projectCode);
        if (prj == null || prj == 0) {
            return fail("课题不存在：" + projectCode);
        }
        Integer dup = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_topic_project"
                        + " WHERE topic_code = ? AND project_code = ? AND del_flag = '0'",
                Integer.class, topicCode, projectCode);
        if (dup != null && dup > 0) {
            return fail("该课题已关联到此主题");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        j.update("INSERT INTO " + db + ".research_topic_project"
                        + " (topic_code, project_code, relation_type, create_time, del_flag)"
                        + " VALUES (?,?,?,?,'0')",
                topicCode, projectCode,
                coalesce(str(body, "relationType"), "CORE"), now);
        return ok("已关联课题：" + projectCode);
    }

    public Map<String, Object> unlinkProject(String topicCode, String projectCode) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        jdbc().update("UPDATE " + db + ".research_topic_project SET del_flag = '1', del_time = ?"
                + " WHERE topic_code = ? AND project_code = ?", now, topicCode, projectCode);
        return ok("已解除关联");
    }

    // ================================================================
    // 成果
    // ================================================================

    public Map<String, Object> createAchievement(String topicCode, Map<String, Object> body, String actor) {
        String title = trim(str(body, "title"));
        if (title == null || title.isEmpty()) {
            return fail("成果标题不能为空");
        }
        JdbcTemplate j = jdbc();
        String code = nextCode(j, "research_topic_achievement", "achieve_code", "A-");
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        j.update("INSERT INTO " + db + ".research_topic_achievement"
                        + " (achieve_code, topic_code, achieve_type, title, authors, journal,"
                        + " publish_date, doi, impact_factor, note, create_by, create_time)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                code, topicCode, coalesce(str(body, "achieveType"), "PAPER"), title,
                trim(str(body, "authors")), trim(str(body, "journal")),
                dateOrNull(str(body, "publishDate")), trim(str(body, "doi")),
                decimalOrNull(body.get("impactFactor")), trim(str(body, "note")), actor, now);
        Map<String, Object> ok = ok("已登记成果：" + code);
        ok.put("achieveCode", code);
        return ok;
    }

    public Map<String, Object> deleteAchievement(String achieveCode) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        jdbc().update("UPDATE " + db + ".research_topic_achievement SET del_flag = '1', del_time = ?"
                + " WHERE achieve_code = ?", now, achieveCode);
        return ok("已删除成果：" + achieveCode);
    }

    // ================================================================
    // 工具
    // ================================================================

    private Map<String, List<Map<String, Object>>> tagsByTopic(JdbcTemplate j) {
        Map<String, List<Map<String, Object>>> map = new LinkedHashMap<>();
        List<Map<String, Object>> rows = j.queryForList(
                "SELECT r.topic_code, t.tag_code, t.tag_name, t.tag_color"
                        + " FROM " + db + ".research_topic_tag_rel r"
                        + " JOIN " + db + ".research_topic_tag t ON t.tag_code = r.tag_code AND t.del_flag = '0'"
                        + " WHERE r.del_flag = '0' ORDER BY t.sort_no, t.tag_code");
        for (Map<String, Object> r : rows) {
            String topic = str(r.get("topic_code"));
            Map<String, Object> tag = new LinkedHashMap<>();
            tag.put("tagCode", r.get("tag_code"));
            tag.put("tagName", r.get("tag_name"));
            tag.put("tagColor", r.get("tag_color"));
            map.computeIfAbsent(topic, k -> new ArrayList<>()).add(tag);
        }
        return map;
    }

    private Map<String, Integer> countBy(JdbcTemplate j, String sql) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (Map<String, Object> r : j.queryForList(sql)) {
            map.put(str(r.get("k")), num(r.get("c")));
        }
        return map;
    }

    /**
     * 生成当天序号编码。
     *
     * <p>用「当天已有条数 +1」再循环探重，不用 {@code MAX(code)}：
     * 后者要做字符串截取与类型转换，MySQL 与 DM8 的写法不一致；
     * 而主题/成果的日增量是个位数，探重的循环最多走两三次。
     */
    private String nextCode(JdbcTemplate j, String table, String column, String prefix) {
        String day = LocalDate.now().format(DAY);
        String head = prefix + day + "-";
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
        // 走到这里说明当天已有 50 个连续占用的编码（人工造号），退化为时间戳后缀保证可用
        return head + System.currentTimeMillis() % 100000;
    }

    private static String normalizeColor(String c) {
        if (c == null) {
            return "gray";
        }
        String v = c.trim().toLowerCase();
        return switch (v) {
            case "blue", "teal", "green", "amber", "red", "gray" -> v;
            default -> "gray";
        };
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

    private static boolean equalsNullSafe(String a, String b) {
        return a == null ? b == null || b.isEmpty() : a.equals(b == null ? "" : b);
    }

    private static int num(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? 0 : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int intOr(Object v, int def) {
        if (v == null || String.valueOf(v).isBlank()) {
            return def;
        }
        return num(v);
    }

    private static Integer intOrNull(Object v) {
        if (v == null || String.valueOf(v).isBlank()) {
            return null;
        }
        return num(v);
    }

    private static java.math.BigDecimal decimalOrNull(Object v) {
        if (v == null || String.valueOf(v).isBlank()) {
            return null;
        }
        try {
            return new java.math.BigDecimal(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static java.sql.Date dateOrNull(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return java.sql.Date.valueOf(s.trim().substring(0, 10));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String date(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v);
        return s.length() >= 10 ? s.substring(0, 10) : s;
    }

    private static String ts(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp t) {
            return t.toLocalDateTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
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
