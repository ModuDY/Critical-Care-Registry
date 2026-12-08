package com.ccr.web.topic;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.auth.RolePolicy;
import com.ccr.web.auth.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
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
import java.util.Set;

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

    /**
     * 主题↔数据集的关系类型。
     *
     * <p>三值封闭，与 {@code 035_tags.sql} 的列注释逐字一致。放常量而不是
     * 在 Controller 里散写：这个值决定详情页的阅读顺序（CORE 在前），
     * 散开写必然出现「脚本写 REFERENCE、代码校验只认 REFER」的错配。
     */
    private static final List<String> DATASET_RELATIONS = List.of("CORE", "RELATED", "REFERENCE");

    private final DataSourceRegistry registry;
    private final String db;

    /**
     * 标签绑定（三类对象统一表）。构造注入而不是 setter：
     * 它与主题模块同属「研究侧元数据」，没有它主题详情就读不出标签，
     * 不存在「没有它也要能用」的场景，故不给可空分支。
     */
    private final TagBindService tagBind;

    /** 数据集可见性判定。用于主题详情里的「数据集」块（无 READ 不给行数） */
    private final com.ccr.web.auth.UserService users;

    /**
     * 通知引擎。可空（setter 注入）：主题模块与通知是两件事，
     * 没有通知引擎时主题页必须照常可用；既有测试也不因为多一个构造参数而改。
     */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

    public TopicService(DataSourceRegistry registry, DataSourceProperties props,
                        TagBindService tagBind, com.ccr.web.auth.UserService users) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
        this.tagBind = tagBind;
        this.users = users;
    }

    /** 惰性构造：无库启动（skip-db-checks）时不在容器启动阶段就碰连接池 */
    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 查询
    // ================================================================

    /**
     * 按调用者的可见范围<b>读取</b>单个对象的标签。
     *
     * <p><b>为什么权限判定放在 Service 而不是 Controller</b>：「标签该按谁的可见范围给」
     * 是业务规则，不是表现层的参数校验。Controller 只管取 session；判定收在这里，
     * 将来另一个入口要同样的口径时不必再写一遍。
     *
     * <p><b>三类对象的口径不同，这是有依据的区分而非遗漏</b>：
     * <ul>
     *   <li>{@code TOPIC} —— 不过滤。主题树（{@link #tree()}）本身只校验登录、全院可见，
     *       主题标签挂在主题上，与主题同口径。若这里反而过滤，会出现「看得见主题、
     *       看不见它的标签」的自相矛盾。</li>
     *   <li>{@code DATASET} —— 走 {@link com.ccr.web.auth.UserService#datasetAccess}。
     *       返回 null（无任何权限）时给空列表。</li>
     *   <li>{@code PROJECT} —— 走 {@link #canReadProjectTags}：课题已配置成员则必须是成员，
     *       未配置成员则全员可读（对齐 {@code ApiController} 课题总览与访问校验的既有口径）。</li>
     * </ul>
     *
     * <p><b>无权限返回空列表而不是抛 403</b>：403 会让前端显示「读取失败」，
     * 而正确表现是「这个资源你没有标签可看」—— 两者对用户的含义完全不同。
     *
     * <p><b>读侧判定失败时放行（fail-open），与 {@code datasetAccess} 同向</b>：
     * 读不到是「标签区空白」，判错方向是「数据外泄」，两者的代价不对等。
     * <b>但写侧相反，见 {@link #canEditProjectTags}。</b>
     *
     * @return 该对象的标签；无权限或类型非法时为空列表
     */
    public List<Map<String, Object>> tagsOfVisible(String objType, String objCode,
                                                   String username, String role) {
        if (objType == null || objCode == null || objCode.isBlank()) {
            return List.of();
        }
        String type = TagBindService.normalizeType(objType);
        if (type == null) {
            return List.of();
        }
        String code = objCode.trim();
        if ("DATASET".equals(type)) {
            if (users.datasetAccess(code, username, role) == null) {
                return List.of();
            }
        } else if ("PROJECT".equals(type) && !canReadProjectTags(code, username, role)) {
            return List.of();
        }
        // TOPIC 不过滤：主题树全院可见，主题标签与主题同口径。
        return tagBind.tagsOf(type, code);
    }

    /**
     * 能否<b>改</b>某个对象的标签。
     *
     * <p><b>读写必须分开判，这是本方法存在的唯一理由</b>：读侧「未配置成员的课题全员可读」
     * 若原样当成写权限，任何 WRITE 角色（PI/RA/ANALYST）都能改这类课题的标签 ——
     * 标签会被前端当分类筛选器用，写错标签会让别人按错的研究方向找到数据。
     *
     * <p>既有口径只说「未配置成员的课题开放<b>只读</b>」（{@code datasetAccess} 那边
     * 未配置成员只有 {@code "READ"}，写操作过不了 {@code atLeast(level, "EXPORT")}），
     * 故 PROJECT 写侧要求高于 READ，未配置成员按只读处理。
     */
    boolean canEditResourceTags(String objType, String objCode, String username, String role) {
        String type = TagBindService.normalizeType(objType);
        if (type == null || objCode == null || objCode.isBlank()) return false;
        String code = objCode.trim();
        return switch (type) {
            case "TOPIC" -> RolePolicy.can(role, RolePolicy.Capability.PROJECT_WRITE);
            case "PROJECT" -> canEditProjectTags(code, username, role);
            case "DATASET" -> canEditDatasetTags(code, username, role);
            default -> false;
        };
    }

    /**
     * 课题标签的<b>读</b>权限：已配置成员则必须是成员，未配置成员则全员可读。
     *
     * <p>口径对齐两处既有实现：课题总览过滤（{@code ApiController} 里
     * {@code memberOf.contains(code) || !configured.contains(code)}）与课题访问校验
     * （未配置成员直接放行）。
     *
     * <p><b>判定失败时放行（fail-open）</b>：与 {@code datasetAccess} 同向 ——
     * 读不到是「标签区空白」，判错方向是「数据外泄」，代价不对等。
     * <b>写侧必须 fail-closed，见 {@link #canEditProjectTags}。</b>
     */
    private boolean canReadProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        String members = db + ".research_project_member";
        try {
            Integer matched = jdbc().queryForObject("SELECT COUNT(*) FROM " + db + ".research_project p"
                    + " WHERE p.project_code = ? AND p.del_flag = '0'"
                    + " AND (NOT EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))",
                    Integer.class, code, username);
            return matched != null && matched > 0;
        } catch (DataAccessException | IllegalStateException e) {
            log.warn("无法判定课题标签读权限 code={}：{}", code, e.getMessage());
            return true;
        }
    }

    /**
     * 课题标签的<b>写</b>权限：必须是成员，未配置成员的课题<b>不可写</b>。
     *
     * <p><b>为什么与读侧不用同一条 SQL</b>：读侧那条 SQL 里的
     * {@code NOT EXISTS(该课题任何有效成员)} 分支正是「未配置成员 → 全员可读」的写法，
     * 写侧若照抄，洞就还在。两者必须是<b>结构性的差别</b>，不是 catch 方向的差别。
     *
     * <p><b>为什么写侧走 Java 侧判定而不走内联 SQL</b>：内联 SQL 在无库环境
     * 无法用替身测试（{@link #jdbc()} 直连连接池，无库时抛
     * {@code IllegalStateException}），守卫只能退化成「grep SQL 文本里有/没有
     * NOT EXISTS」这类脆断言 —— SQL 换个换行、拆成变量、改大小写就误红或漏红。
     * 而「新接口零测试就上线」是本项目的验收红线，守卫必须测得到行为。
     *
     * <p><b>与读侧的三处差别，缺一不可</b>：
     * <ol>
     *   <li>未配置成员 → {@code false}（读侧是 true）。既有口径只给只读，
     *       写要求高于 READ。</li>
     *   <li>本人行已软删 → {@code false}（收权立即生效）。</li>
     *   <li><b>判定失败时拒绝（fail-closed）</b>：与读侧相反。写错标签会让别人按错的
     *       研究方向找到数据，而标签区暂时空白只是需要重试，两者代价不对等。</li>
     * </ol>
     *
     * <p><b>{@code configuredProjects()} 返回空集时写侧一律 false</b>：空集有两个来源
     * （真未配置、查询异常），写侧<b>不区分</b>这两者 —— 方向天然 fail-closed，
     * 不会有洞。而读侧对同一份空集是放行的（全员可读），因为读错了只是标签区空白。
     *
     * <p><b>{@code visibleProjects()} 的 null 必须用 {@code != null} 判，不能用 isEmpty()</b>：
     * 该方法返回 null 有两个来源（ADMIN 不限制、查询异常），而正常路径返回的可能是一个
     * <b>空集</b> —— 空集是「你确实一个课题都看不到」，null 是「不限制或判不了」。
     * 三者语义完全不同，写成 {@code isEmpty()} 会把「无权限」与「ADMIN」判成同一件事。
     * <b>而写侧对 null 一律拒绝</b>（不限制的是读，写不该跟着放行）。
     *
     * <p><b>{@code username} 为空时拒绝</b>：读侧 SQL 在 {@code username=null} 时
     * 会因 {@code NOT EXISTS} 分支返回 true（未配置成员的课题谁都读得到），
     * 写侧不能如此 —— 空用户名不可能是任何课题的成员。
     */
    private boolean canEditProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        if (username == null || username.isBlank()) return false;
        try {
            // 未配置成员的课题：全员只读，写要求高于 READ
            if (!users.configuredProjects().contains(code)) {
                return false;
            }
            // 已配置成员：必须是本人且成员行未软删（visibleProjects 只返回有效成员）
            Set<String> visible = users.visibleProjects(username, role);
            return visible != null && visible.contains(code);
        } catch (RuntimeException e) {
            log.warn("无法判定课题标签写权限 code={}：{}", code, e.getMessage());
            return false;
        }
    }

    /**
     * 数据集标签的<b>写</b>权限：要求 {@code EXPORT} 级。
     *
     * <p><b>为什么不再有「本人是创建者」兜底</b>：那条兜底把「READ 级 + 本人是创建者」
     * 变成可写，而按 {@code datasetAccess} 口径 READ 不该能写标签 —— 那是未经裁决的
     * 口径变更，且在无库环境无法验证。删掉它比保留一个未验证的口径变更更安全：
     * 创建者若需要改标签，走正常的授权路径拿到 EXPORT 级。
     */
    private boolean canEditDatasetTags(String code, String username, String role) {
        String level = users.datasetAccess(code, username, role);
        return UserService.atLeast(level, "EXPORT");
    }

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
        // 批次 2 新增的两处关联：标签绑定（新表）与数据集。
        // 不级联删数据集本身——数据集是独立资产，主题分类错了不该让数据集消失，
        // 只解除「这个主题引用它」这一层关系。
        tagBind.softDeleteAll("TOPIC", code);
        try {
            j.update("UPDATE " + db + ".research_topic_dataset SET del_flag = '1', del_time = ?"
                    + " WHERE topic_code = ?", now, code);
        } catch (Exception e) {
            // 035 未执行时这行会失败；主题删除本身不该因此失败
            log.warn("主题数据集关联软删失败（不影响删除结果）: topicCode={}, {}", code, e.getMessage());
        }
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
        // 批次 2 起标签可打在主题/课题/数据集三类对象上，计数必须跨三类。
        // 只数主题会放过「正被 5 个数据集用着」的标签，删完之后数据集详情
        // 只剩一行空白——比删不掉更难查。
        int used;
        try {
            used = tagBind.activeCount(tagCode);
        } catch (RuntimeException e) {
            // 表不可读时不放行删除：按「无人使用」处理会做出不可逆的误删
            Map<String, Object> m = fail("标签绑定表不可读，暂不能删除标签（请确认 035_tags.sql 已执行）");
            m.put("degraded", true);
            m.put("note", "标签绑定表不可读，暂不能删除标签（请确认 035_tags.sql 已执行）");
            return m;
        }
        if (used > 0) {
            Map<String, Object> m = fail("该标签正被 " + used + " 个对象使用，请先移除后再删");
            m.put("refCount", used);
            return m;
        }
        j.update("UPDATE " + db + ".research_topic_tag SET del_flag = '1', del_time = ?"
                + " WHERE tag_code = ?", now, tagCode);
        // 老表里的存量行一并软删：035 的迁移只搬过一次，之后老表不再被写，
        // 但回滚时若老表仍留着 del_flag='0' 的行，会「删掉的标签在回滚后复活」。
        try {
            j.update("UPDATE " + db + ".research_topic_tag_rel SET del_flag = '1', del_time = ?"
                    + " WHERE tag_code = ? AND del_flag = '0'", now, tagCode);
        } catch (Exception ignored) {
            log.warn("老标签关联表软删失败（不影响删除结果）: tagCode={}", tagCode);
        }
        return ok("已删除标签：" + tagCode);
    }

    /**
     * 打标（主题，兼容批次 1 的路径 {@code POST /api/topics/{code}/tags}）。
     *
     * <p>实现下沉到 {@link TagBindService#bind}：三类对象共用同一套
     * 「先复活再插入」逻辑。老写法在这里重复一遍，就必然出现
     * 「主题上修好了、数据集上还留着 bug」的分叉。
     */
    public Map<String, Object> addTag(String topicCode, String tagCode) {
        return tagBind.bind("TOPIC", topicCode, tagCode, "web");
    }

    /** 打标（通用：三类对象一个入口）。{@code objType} 由 {@link TagBindService#OBJ_TYPES} 校验 */
    public Map<String, Object> addTag(String objType, String objCode, String tagCode, String actor) {
        return tagBind.bind(objType, objCode, tagCode, actor);
    }

    public Map<String, Object> removeTag(String topicCode, String tagCode) {
        return tagBind.unbind("TOPIC", topicCode, tagCode);
    }

    /** 移除打标（通用：三类对象一个入口） */
    public Map<String, Object> removeTag(String objType, String objCode, String tagCode) {
        return tagBind.unbind(objType, objCode, tagCode);
    }

    /** 某标签的引用计数（三类合计），供页面显示「被 N 个对象使用」 */
    public Map<String, Object> tagUsage(String tagCode) {
        return tagBind.usage(tagCode);
    }

    // ================================================================
    // 主题 ↔ 数据集（批次 2）
    // ================================================================

    /**
     * 主题下的数据集清单。
     *
     * <p><b>无 READ 权限时不给行数</b>：{@code rowCount=null} + {@code accessible=false}。
     * 行数本身就是「这批人有多大」的样本量信息，对无权访问的人披露它，
     * 等于用一行数字绕过了 ACL。故不是「显示了但灰掉」，而是根本不下发。
     *
     * <p>关联存在但数据集被软删时仍列出（{@code accessible=false}、名称置「已删除」），
     * 而不是静默过滤：主题页写着「关联了 4 个数据集」、下面只列 3 个，
     * 是让人反复追问的那类不一致。
     */
    public Map<String, Object> datasets(String topicCode, String username, String role) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("topicCode", topicCode);
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            JdbcTemplate j = jdbc();
            String linksSql = "SELECT td.dataset_code, td.relation_type FROM " + db
                    + ".research_topic_dataset td WHERE td.del_flag = '0' AND td.topic_code = ?"
                    + " UNION ALL SELECT d.dataset_code, 'PROJECT' AS relation_type"
                    + " FROM " + db + ".research_dataset d"
                    + " WHERE d.del_flag = '0' AND EXISTS (SELECT 1 FROM " + db + ".research_topic_project tp"
                    + " JOIN " + db + ".research_project p ON p.project_code = tp.project_code"
                    + " AND p.del_flag = '0' WHERE tp.del_flag = '0' AND tp.topic_code = ?"
                    + " AND tp.project_code = d.project_code)"
                    // A removed explicit link stays withdrawn even if the project still belongs to the topic.
                    + " AND NOT EXISTS (SELECT 1 FROM " + db + ".research_topic_dataset explicit_link"
                    + " WHERE explicit_link.topic_code = ? AND explicit_link.dataset_code = d.dataset_code)";
            List<Map<String, Object>> links = j.queryForList("SELECT linked.dataset_code,"
                    + " linked.relation_type, d.dataset_name, d.row_count, d.column_count,"
                    + " d.build_status, d.last_build_time, d.del_flag AS ds_del_flag"
                    + " FROM (" + linksSql + ") linked LEFT JOIN " + db + ".research_dataset d"
                    + " ON d.dataset_code = linked.dataset_code"
                    + " ORDER BY CASE linked.relation_type WHEN 'CORE' THEN 0 WHEN 'RELATED' THEN 1"
                    + " WHEN 'REFERENCE' THEN 2 ELSE 3 END, linked.dataset_code",
                    topicCode, topicCode, topicCode);
            for (Map<String, Object> r : links) {
                String datasetCode = str(r.get("dataset_code"));
                String relation = str(r.get("relation_type"));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("datasetCode", datasetCode);
                m.put("relationType", relation);
                boolean deleted = "1".equals(str(r.get("ds_del_flag"))) || r.get("dataset_name") == null;
                String level = deleted ? null : users.datasetAccess(datasetCode, username, role);
                boolean accessible = level != null;
                if ("PROJECT".equals(relation) && !accessible) continue;
                m.put("datasetName", deleted ? "（数据集已删除）" : r.get("dataset_name"));
                m.put("buildStatus", deleted ? "deleted" : r.get("build_status"));
                m.put("rowCount", accessible ? r.get("row_count") : null);
                m.put("columnCount", accessible ? r.get("column_count") : null);
                m.put("lastBuildTime", accessible ? ts(r.get("last_build_time")) : null);
                m.put("accessible", accessible);
                m.put("accessLevel", level);
                rows.add(m);
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("主题数据集读取失败：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", "主题数据集关联表不可读：" + e.getMessage()
                    + "（请确认 035_tags.sql 已执行）");
        }
        out.put("rows", rows);
        return out;
    }

    /**
     * 关联数据集到主题。
     *
     * <p>用「先复活再插入」而不是「先查后插」：{@code uq(topic_code,dataset_code)}
     * 不含 {@code del_flag}（028 惯例），解除过关联再关联回来时，
     * 「先查 del_flag='0' 是否存在」会把已软删的行判成不存在而去 INSERT，
     * 直接撞唯一键。
     */
    public Map<String, Object> linkDataset(String topicCode, Map<String, Object> body, String actor) {
        String datasetCode = trim(str(body, "datasetCode"));
        if (datasetCode == null || datasetCode.isEmpty()) {
            return fail("数据集编码不能为空");
        }
        String relationType = coalesce(trim(str(body, "relationType")), "CORE");
        if (!DATASET_RELATIONS.contains(relationType)) {
            return fail("关系类型不合法，允许：" + String.join(" / ", DATASET_RELATIONS));
        }
        JdbcTemplate j = jdbc();
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            Integer ds = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_dataset"
                    + " WHERE del_flag = '0' AND dataset_code = ?", Integer.class, datasetCode);
            if (ds == null || ds == 0) {
                return fail("数据集不存在：" + datasetCode);
            }
            int revived = j.update("UPDATE " + db + ".research_topic_dataset"
                            + " SET del_flag = '0', del_time = NULL, relation_type = ?,"
                            + " update_by = ?, update_time = ?"
                            + " WHERE topic_code = ? AND dataset_code = ? AND del_flag = '1'",
                    relationType, actor, now, topicCode, datasetCode);
            if (revived > 0) {
                return ok("已恢复关联：" + datasetCode);
            }
            Integer dup = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_topic_dataset"
                    + " WHERE topic_code = ? AND dataset_code = ? AND del_flag = '0'",
                    Integer.class, topicCode, datasetCode);
            if (dup != null && dup > 0) {
                return fail("该数据集已关联到此主题");
            }
            j.update("INSERT INTO " + db + ".research_topic_dataset"
                            + " (topic_code, dataset_code, relation_type, create_by, create_time, del_flag)"
                            + " VALUES (?,?,?,?,?,'0')",
                    topicCode, datasetCode, relationType, actor, now);
            return ok("已关联数据集：" + datasetCode);
        } catch (Exception e) {
            log.warn("关联主题数据集失败：{}", e.getMessage());
            Map<String, Object> m = fail("关联失败：" + e.getMessage());
            m.put("degraded", true);
            m.put("note", "主题数据集关联表不可读（请确认 035_tags.sql 已执行）");
            return m;
        }
    }

    public Map<String, Object> unlinkDataset(String topicCode, String datasetCode) {
        try {
            jdbc().update("UPDATE " + db + ".research_topic_dataset SET del_flag = '1', del_time = ?"
                            + " WHERE topic_code = ? AND dataset_code = ?",
                    Timestamp.valueOf(LocalDateTime.now()), topicCode, datasetCode);
            return ok("已解除关联");
        } catch (Exception e) {
            Map<String, Object> m = fail("解除关联失败：" + e.getMessage());
            m.put("degraded", true);
            m.put("note", "主题数据集关联表不可读（请确认 035_tags.sql 已执行）");
            return m;
        }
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
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        String relation = coalesce(str(body, "relationType"), "CORE");
        int restored = j.update("UPDATE " + db + ".research_topic_project"
                        + " SET del_flag = '0', del_time = NULL, relation_type = ?"
                        + " WHERE topic_code = ? AND project_code = ? AND del_flag = '1'",
                relation, topicCode, projectCode);
        if (restored > 0) {
            return ok("已恢复关联：" + projectCode);
        }
        Integer dup = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_topic_project"
                        + " WHERE topic_code = ? AND project_code = ? AND del_flag = '0'",
                Integer.class, topicCode, projectCode);
        if (dup != null && dup > 0) {
            return fail("该课题已关联到此主题");
        }
        j.update("INSERT INTO " + db + ".research_topic_project"
                        + " (topic_code, project_code, relation_type, create_time, del_flag)"
                        + " VALUES (?,?,?,?,'0')",
                topicCode, projectCode, relation, now);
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
        // 成果登记 → 通知关注该主题的人。
        // 【为什么 bizCode 用 achieve_code】一篇论文只登记一次，按它去重正好；
        // 用 topic_code 会把同一主题下的两篇论文当成"重复触发"吞掉第二篇。
        // 整块 try/catch：通知失败不许让一次成功的成果登记变成失败。
        try {
            if (notifyEngine != null) {
                Map<String, Object> ctx = new LinkedHashMap<>();
                ctx.put("bizType", "TOPIC");
                ctx.put("bizCode", code);
                ctx.put("topicCode", topicCode);
                ctx.put("actor", actor);
                Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("achieveCode", code);
                vars.put("title", title);
                vars.put("achieveType", coalesce(str(body, "achieveType"), "PAPER"));
                vars.put("journal", trim(str(body, "journal")));
                ctx.put("vars", vars);
                notifyEngine.emit("TOPIC_ACHIEVEMENT", ctx);
            }
        } catch (Exception ignored) {
            log.warn("成果登记通知未发出（不影响登记结果）: achieveCode={}", code);
        }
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

    /**
     * 按主题分组的标签。
     *
     * <p><b>批次 2 起改读 {@code research_tag_bind}（{@code obj_type='TOPIC'}）</b>：
     * 标签不再只打在主题上，课题与数据集也共用同一张绑定表。若这里继续读老表，
     * 就会出现「在课题页打的标签，主题页看不到；而主题页打的标签，删标签时的
     * 引用计数少算」——两份口径。035 的迁移 INSERT 已把老表存量搬成
     * {@code obj_type='TOPIC'}，故读新表不会丢历史数据。
     *
     * <p>老表 {@code research_topic_tag_rel} 只读保留（回滚依据），代码不再写它。
     */
    private Map<String, List<Map<String, Object>>> tagsByTopic(JdbcTemplate j) {
        return tagBind.tagsByObj("TOPIC");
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
