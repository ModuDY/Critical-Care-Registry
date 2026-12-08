package com.ccr.web.topic;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 标签与三类对象（主题 / 课题 / 数据集）的统一绑定。
 *
 * <p><b>为什么要有这一层，而不是继续用 {@code research_topic_tag_rel}</b>：
 * 批次 2 的要求是「标签能打在主题、课题、数据集三种对象上」。老表只有
 * {@code topic_code} 一列，把它复用到课题/数据集上，列名立刻失真
 * （数据集的编码叫 {@code dataset_code}）。故新建
 * {@code research_tag_bind(obj_type, obj_code, tag_code)}：一张表、
 * 一个唯一键、一句 {@code GROUP BY obj_type} 就能算出「这个标签被多少对象用着」——
 * 而两张表要写 UNION，以后加第四类对象还要再改一次 SQL。
 *
 * <p><b>老表不删，只读保留</b>：035 的迁移 INSERT 把存量行搬成
 * {@code obj_type='TOPIC'}，老表本身留着做回滚依据。本类<b>只写新表</b>，
 * 与 {@link TopicService} 读新表的口径一致——两边都写会让「同一标签有几条记录」
 * 变成两个答案。
 *
 * <p><b>{@code obj_type} 三值封闭但不建 CHECK</b>：MySQL 5.7 会忽略 CHECK、
 * DM8 会真拦，两端行为不一致比不拦更糟。故校验在应用层
 * {@link #normalizeType(String)} 一处做，两个方言脚本都不写 CHECK。
 *
 * <p><b>软删不进唯一键</b>（028 起的既有惯例）：{@code uq(obj_type,obj_code,tag_code)}
 * 不含 {@code del_flag}。于是「移除后再打回来」不能直接 INSERT——
 * 那会撞唯一键。正确写法是<b>先 UPDATE 复活，影响 0 行才 INSERT</b>，
 * 见 {@link #bind}。这正是批次 1 在 {@code research_topic_tag_rel} 上
 * 修掉的那个坑，本次在新表上一次做对。
 */
@Service
public class TagBindService {

    private static final Logger log = LoggerFactory.getLogger(TagBindService.class);

    /**
     * 合法对象类型，顺序即前端下拉顺序。
     *
     * <p>刻意写成常量而不是在各 Controller 里散落字符串：这个值同时是
     * 「唯一键的第一列」与「校验的允许集合」，散开写必然出现
     * 「校验放行了 DATASET、SQL 却按 TOPIC 拼」的错配。
     */
    public static final List<String> OBJ_TYPES = List.of("TOPIC", "PROJECT", "DATASET");

    private final DataSourceRegistry registry;
    private final String db;

    public TagBindService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 校验
    // ================================================================

    /** 归一化对象类型；不合法返回 {@code null}（由调用方转成 {@code ok:false}） */
    public static String normalizeType(String objType) {
        if (objType == null || objType.isBlank()) {
            return null;
        }
        String t = objType.trim().toUpperCase(Locale.ROOT);
        return OBJ_TYPES.contains(t) ? t : null;
    }

    // ================================================================
    // 写：打标 / 移除
    // ================================================================

    /**
     * 打标（幂等）。
     *
     * <p>三步，顺序不能换：
     * <ol>
     *   <li>标签本身必须存在且未删——否则会绑出一个「查不到名字」的孤儿绑定，
     *       页面上表现为一行空白标签，比报错更难查；</li>
     *   <li><b>先 UPDATE 复活</b>：命中 {@code del_flag='1'} 的行就把它改回
     *       {@code '0'}。软删的行仍占着唯一键，不先复活直接 INSERT 会撞键；</li>
     *   <li>复活 0 行时再确认是否已有效存在（有效则幂等返回），最后才 INSERT。</li>
     * </ol>
     *
     * @param objType TOPIC / PROJECT / DATASET（大小写不敏感）
     * @param objCode 对象编码
     * @param tagCode 标签编码
     * @param actor   操作人，写审计列
     * @return {@code {ok,message}}；表缺失时附 {@code degraded/note}
     */
    public Map<String, Object> bind(String objType, String objCode, String tagCode, String actor) {
        String type = normalizeType(objType);
        if (type == null) {
            return fail("对象类型不合法，允许：" + String.join(" / ", OBJ_TYPES));
        }
        String obj = trimToNull(objCode);
        if (obj == null) {
            return fail("对象编码不能为空");
        }
        String tag = trimToNull(tagCode);
        if (tag == null) {
            return fail("标签编码不能为空");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            JdbcTemplate j = jdbc();
            String target = switch (type) {
                case "TOPIC" -> "research_topic WHERE topic_code = ?";
                case "PROJECT" -> "research_project WHERE project_code = ?";
                case "DATASET" -> "research_dataset WHERE dataset_code = ?";
                default -> throw new IllegalStateException("未知标签对象类型：" + type);
            };
            Integer targetCount = j.queryForObject("SELECT COUNT(*) FROM " + db + "." + target
                    + " AND del_flag = '0'", Integer.class, obj);
            if (targetCount == null || targetCount == 0) {
                return fail("标签对象不存在：" + obj);
            }
            Integer tagExists = j.queryForObject("SELECT COUNT(*) FROM " + db
                    + ".research_topic_tag WHERE del_flag = '0' AND tag_code = ?", Integer.class, tag);
            if (tagExists == null || tagExists == 0) {
                return fail("标签不存在：" + tag);
            }
            int revived = j.update("UPDATE " + db + ".research_tag_bind"
                            + " SET del_flag = '0', del_time = NULL, del_by = NULL,"
                            + " update_by = ?, update_time = ?"
                            + " WHERE obj_type = ? AND obj_code = ? AND tag_code = ? AND del_flag = '1'",
                    actor, now, type, obj, tag);
            if (revived > 0) {
                Map<String, Object> ok = ok("已恢复标签");
                ok.put("revived", true);
                ok.put("objType", type);
                ok.put("objCode", obj);
                return ok;
            }
            Integer active = j.queryForObject("SELECT COUNT(*) FROM " + db + ".research_tag_bind"
                    + " WHERE obj_type = ? AND obj_code = ? AND tag_code = ? AND del_flag = '0'",
                    Integer.class, type, obj, tag);
            if (active != null && active > 0) {
                Map<String, Object> ok = ok("该对象已有此标签");
                ok.put("revived", false);
                return ok;
            }
            j.update("INSERT INTO " + db + ".research_tag_bind"
                            + " (obj_type, obj_code, tag_code, del_flag, create_by, create_time)"
                            + " VALUES (?,?,?,'0',?,?)",
                    type, obj, tag, actor, now);
            Map<String, Object> ok = ok("已打标");
            ok.put("revived", false);
            ok.put("objType", type);
            ok.put("objCode", obj);
            return ok;
        } catch (Exception e) {
            return degrade(e, "标签绑定表不可读");
        }
    }

    /** 移除打标（软删）。对象本来就没这个标签也返回成功——重复点「移除」不该报错 */
    public Map<String, Object> unbind(String objType, String objCode, String tagCode) {
        String type = normalizeType(objType);
        if (type == null) {
            return fail("对象类型不合法，允许：" + String.join(" / ", OBJ_TYPES));
        }
        String obj = trimToNull(objCode);
        if (obj == null) {
            return fail("对象编码不能为空");
        }
        String tag = trimToNull(tagCode);
        if (tag == null) {
            return fail("标签编码不能为空");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            int n = jdbc().update("UPDATE " + db + ".research_tag_bind"
                            + " SET del_flag = '1', del_time = ? WHERE obj_type = ? AND obj_code = ?"
                            + " AND tag_code = ? AND del_flag = '0'",
                    now, type, obj, tag);
            Map<String, Object> ok = ok("已移除标签");
            ok.put("removed", n);
            return ok;
        } catch (Exception e) {
            return degrade(e, "标签绑定表不可读");
        }
    }

    // ================================================================
    // 读
    // ================================================================

    /**
     * 引用计数：这个标签被多少个对象用着（三类合计 + 分类型）。
     *
     * <p>三类同表，故一句 {@code GROUP BY obj_type} 就够；两张表要写 UNION，
     * 且以后加第四类对象要再改一次。返回 {@code byType} 里三个键恒定存在
     * （没有的补 0）——页面直接遍历渲染，不必判空。
     */
    public Map<String, Object> usage(String tagCode) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Integer> byType = new LinkedHashMap<>();
        for (String t : OBJ_TYPES) {
            byType.put(t, 0);
        }
        out.put("tagCode", trimToNull(tagCode));
        int total = 0;
        try {
            JdbcTemplate j = jdbc();
            List<Map<String, Object>> rows = j.queryForList("SELECT obj_type, COUNT(*) c FROM " + db
                    + ".research_tag_bind WHERE del_flag = '0' AND tag_code = ? GROUP BY obj_type",
                    trimToNull(tagCode));
            for (Map<String, Object> r : rows) {
                String type = String.valueOf(r.get("obj_type"));
                int c = num(r.get("c"));
                byType.put(type, byType.getOrDefault(type, 0) + c);
                total += c;
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("标签引用计数读取失败：{}", e.getMessage());
            Map<String, Object> d = degrade(e, "标签绑定表不可读");
            out.put("degraded", true);
            out.put("note", d.get("note"));
        }
        out.put("total", total);
        out.put("byType", byType);
        return out;
    }

    /** 某标签的有效引用总数（三类合计）。{@link TopicService#deleteTag} 用它判能否删 */
    public int activeCount(String tagCode) {
        try {
            Integer n = jdbc().queryForObject("SELECT COUNT(*) FROM " + db + ".research_tag_bind"
                    + " WHERE del_flag = '0' AND tag_code = ?", Integer.class, trimToNull(tagCode));
            return n == null ? 0 : n;
        } catch (Exception e) {
            // 表缺失时按「无人使用」处理会放开删除，那是不可逆的误操作；故抛给调用方判定。
            // 这里只记录，由调用方先探测表是否存在（deleteTag 里做）。
            log.warn("标签引用计数读取失败：{}", e.getMessage());
            throw new IllegalStateException("标签绑定表不可读：" + e.getMessage(), e);
        }
    }

    /**
     * 一次性取出某类型全部对象的标签，按对象编码分组。
     *
     * <p>做成批量而不是「按对象逐个查」：主题树一次要渲染二十来个节点，
     * 逐个查是 N+1 次往返，在院内网络上是可感知的 2–3 秒。
     *
     * <p><b>本方法不对外暴露，勿删</b>：{@code GET /tags/objects} 的全量形态已移除
     * （任何登录用户都能拿到全院标签清单，是 ACL 绕过），单对象读取走
     * {@link #tagsOf} 并由 {@code TopicService.tagsOfVisible} 按可见范围过滤。
     * 但本方法仍被 {@code TopicService.tagsByTopic()} 内部调用以渲染主题树 ——
     * 那里是主题口径（全院可见），不构成泄露。清理「无调用方法」时别误删。
     */
    public Map<String, List<Map<String, Object>>> tagsByObj(String objType) {
        Map<String, List<Map<String, Object>>> map = new LinkedHashMap<>();
        String type = normalizeType(objType);
        if (type == null) {
            return map;
        }
        try {
            List<Map<String, Object>> rows = jdbc().queryForList("SELECT b.obj_code,"
                    + " t.tag_code, t.tag_name, t.tag_color FROM " + db + ".research_tag_bind b"
                    + " JOIN " + db + ".research_topic_tag t ON t.tag_code = b.tag_code AND t.del_flag = '0'"
                    + " WHERE b.del_flag = '0' AND b.obj_type = ? ORDER BY t.sort_no, t.tag_code", type);
            for (Map<String, Object> r : rows) {
                String code = String.valueOf(r.get("obj_code"));
                Map<String, Object> tag = new LinkedHashMap<>();
                tag.put("tagCode", r.get("tag_code"));
                tag.put("tagName", r.get("tag_name"));
                tag.put("tagColor", r.get("tag_color"));
                map.computeIfAbsent(code, k -> new ArrayList<>()).add(tag);
            }
        } catch (Exception e) {
            log.warn("按类型读取标签失败 objType={}：{}", type, e.getMessage());
        }
        return map;
    }

    /** 单个对象的标签（主题详情、数据集详情用） */
    public List<Map<String, Object>> tagsOf(String objType, String objCode) {
        String type = normalizeType(objType);
        if (type == null) {
            return List.of();
        }
        try {
            return jdbc().queryForList("SELECT t.tag_code, t.tag_name, t.tag_color FROM " + db
                            + ".research_tag_bind b JOIN " + db + ".research_topic_tag t"
                            + " ON t.tag_code = b.tag_code AND t.del_flag = '0'"
                            + " WHERE b.del_flag = '0' AND b.obj_type = ? AND b.obj_code = ?"
                            + " ORDER BY t.sort_no, t.tag_code", type, objCode).stream().map(r -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("tagCode", r.get("tag_code"));
                        m.put("tagName", r.get("tag_name"));
                        m.put("tagColor", r.get("tag_color"));
                        return m;
                    }).toList();
        } catch (Exception e) {
            log.warn("读取对象标签失败 {}/{}：{}", type, objCode, e.getMessage());
            return List.of();
        }
    }

    /**
     * 软删某对象的全部绑定（主题被删时调用）。
     *
     * <p>不做物理删除：绑定行的 {@code create_time} 是「什么时候打的这个标签」
     * 的唯一记录，主题软删后仍可能被恢复，那时这些行要能一起回来。
     *
     * @return 受影响行数
     */
    public int softDeleteAll(String objType, String objCode) {
        String type = normalizeType(objType);
        if (type == null) {
            return 0;
        }
        try {
            return jdbc().update("UPDATE " + db + ".research_tag_bind SET del_flag = '1', del_time = ?"
                            + " WHERE obj_type = ? AND obj_code = ? AND del_flag = '0'",
                    Timestamp.valueOf(LocalDateTime.now()), type, objCode);
        } catch (Exception e) {
            log.warn("软删对象标签失败 {}/{}：{}", type, objCode, e.getMessage());
            return 0;
        }
    }

    /** 表是否可用（供上层决定是否降级提示）。探测一次即可，不缓存：脚本可能刚被执行 */
    public boolean available() {
        try {
            jdbc().queryForList("SELECT 1 FROM " + db + ".research_tag_bind WHERE 1 = 0");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ================================================================
    // 工具
    // ================================================================

    /**
     * 把异常翻译成降级响应。
     *
     * <p>表缺失时给 200 + {@code degraded:true} 而不是 500：脚本漏跑是部署问题，
     * 显示成「系统坏了」会让人从错误的方向排查。
     */
    private Map<String, Object> degrade(Exception e, String what) {
        if (missingTable(e)) {
            log.warn("{}（请确认 035_tags.sql 已执行）：{}", what, e.getMessage());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("message", what + "（请确认 035_tags.sql 已执行）");
            m.put("degraded", true);
            m.put("note", what + "（请确认 035_tags.sql 已执行）");
            return m;
        }
        log.error("{}", what, e);
        return fail(what + "：" + e.getMessage());
    }

    /** MySQL 42S02/1146、DM8 42000/-2101，兼容两端的「表不存在」 */
    private static boolean missingTable(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.sql.SQLException se) {
                String state = se.getSQLState();
                int code = se.getErrorCode();
                if ("42S02".equals(state) || code == 1146 || code == -2101) {
                    return true;
                }
            }
            String msg = t.getMessage();
            if (msg != null) {
                String m = msg.toLowerCase(Locale.ROOT);
                if (m.contains("doesn't exist") || m.contains("表或视图不存在")
                        || m.contains("invalid object name")) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String v = s.trim();
        return v.isEmpty() ? null : v;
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
