package com.ccr.web.topic;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 科研主题接口。
 *
 * <p><b>读写分权</b>：读对所有登录用户开放 —— 主题树是「我们科在做什么研究」
 * 的目录，藏起来对协作没有好处。写限 PI/ADMIN（{@link RolePolicy.Capability#PROJECT_WRITE}）：
 * 改主题树等于改一份对外展示的学科方向，不该由任一人随手改。
 *
 * <p><b>为什么每个写操作都记审计</b>：主题树会被截图放进汇报材料。
 * 「这条主题谁建的、什么时候改的名」在出问题时是第一个被问到的，
 * 而这类信息事后补不回来。
 *
 * <p><b>批次 2 新增的两组端点</b>（标签三类对象、主题↔数据集、联合分析）：
 * <ul>
 *   <li>{@code /api/tags/bind}、{@code /api/tags/usage} —— 标签不再只属于主题；</li>
 *   <li>{@code /api/topics/{code}/datasets} —— 详情页「课题 → 数据集 → 成果」三段中的第二段；</li>
 *   <li>{@code /api/topics/{code}/union}、{@code /union/export} —— 跨项目队列合并。</li>
 * </ul>
 * 权限仍然只走 {@link RolePolicy#can}，不在本类里比较角色字符串。
 */
@RestController
@RequestMapping("/api")
public class TopicController {

    private final AuthService auth;
    private final TopicService topics;
    private final TopicUnionService unions;
    private final AuditService audit;

    public TopicController(AuthService auth, TopicService topics, TopicUnionService unions,
                          AuditService audit) {
        this.auth = auth;
        this.topics = topics;
        this.unions = unions;
        this.audit = audit;
    }

    // ---------------- 读 ----------------

    @GetMapping("/topics")
    public Map<String, Object> tree() {
        return topics.tree();
    }

    @GetMapping("/topics/{code}")
    public Map<String, Object> detail(@PathVariable String code) {
        return topics.detail(code);
    }

    // ---------------- 主题 ----------------

    @PostMapping("/topics")
    public Map<String, Object> create(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.create(body, s.user());
        audit.write(s.user(), s.role(), "TOPIC_CREATE", "topic",
                String.valueOf(r.get("topicCode")), String.valueOf(body.get("topicName")),
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @PutMapping("/topics/{code}")
    public Map<String, Object> update(@PathVariable String code,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.update(code, body, s.user());
        audit.write(s.user(), s.role(), "TOPIC_UPDATE", "topic", code,
                String.valueOf(body.get("topicName")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/topics/{code}")
    public Map<String, Object> delete(@PathVariable String code, HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.delete(code);
        audit.write(s.user(), s.role(), "TOPIC_DELETE", "topic", code, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 标签 ----------------

    @PostMapping("/topic-tags")
    public Map<String, Object> createTag(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.createTag(body, s.user());
        audit.write(s.user(), s.role(), "TAG_CREATE", "topic-tag",
                String.valueOf(r.get("tagCode")), String.valueOf(body.get("tagName")),
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/topic-tags/{tagCode}")
    public Map<String, Object> deleteTag(@PathVariable String tagCode, HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.deleteTag(tagCode);
        audit.write(s.user(), s.role(), "TAG_DELETE", "topic-tag", tagCode, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    /**
     * 打标（通用入口：主题 / 课题 / 数据集）。
     *
     * <p>路径独立成 {@code /tags/bind} 而不是 {@code /topics/{code}/tags}：
     * 后者带 {@code {code}} 会把「数据集编码」当成主题编码，且 Spring 不会
     * 在启动时报歧义，只在某个具体请求上 404 —— 排查成本极高。
     *
     * <p>POST 幂等（已存在或已软删都回 ok），DELETE 也幂等。
     * 前端是多选控件，重提一次不该中断整批。
     */
    @PostMapping("/tags/bind")
    public Map<String, Object> bindTag(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireTagWriter(req);
        String objType = String.valueOf(body.get("objType"));
        String objCode = String.valueOf(body.get("objCode"));
        String tagCode = String.valueOf(body.get("tagCode"));
        requireResourceTagAccess(s, objType, objCode);
        Map<String, Object> r = topics.addTag(objType, objCode, tagCode, s.user());
        audit.write(s.user(), s.role(), "TAG_BIND", "tag-bind",
                objType + ":" + objCode, tagCode, clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/tags/bind")
    public Map<String, Object> unbindTag(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireTagWriter(req);
        String objType = String.valueOf(body.get("objType"));
        String objCode = String.valueOf(body.get("objCode"));
        String tagCode = String.valueOf(body.get("tagCode"));
        requireResourceTagAccess(s, objType, objCode);
        Map<String, Object> r = topics.removeTag(objType, objCode, tagCode);
        audit.write(s.user(), s.role(), "TAG_UNBIND", "tag-bind",
                objType + ":" + objCode, tagCode, clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    /**
     * 标签引用计数（三类合计）。
     *
     * <p>页面用它显示「被 3 个主题、1 个数据集使用」，也是删标签前的提示依据。
     * 只读，登录即可。
     */
    @GetMapping("/tags/usage")
    public Map<String, Object> tagUsage(@RequestParam(required = false) String tagCode) {
        return topics.tagUsage(tagCode);
    }

    /**
     * 对象标签读取（主题、课题、数据集）。
     *
     * <p>资源页需要用同一份标签字典显示项目和数据集的标签。{@code objCode} 必填：
     * 不带 objCode 的全量形态会返回「全院所有对象的标签清单」，任何登录用户都能
     * 拿到，无需对任何一个对象有访问权 —— 那等于把科室的研究方向布局泄露出去，
     * 与 {@code TopicService.datasets()}「无 READ 不给行数」的既有口径直接矛盾。
     * 全院清单这种能力要用就该单独设计并明确决策，不该作为批量接口的副产品上线。
     *
     * <p>权限判定在 {@link TopicService#tagsOfVisible} 里做，本方法只管取 session。
     */
    @GetMapping("/tags/objects")
    public Map<String, Object> objectTags(@RequestParam String objType,
                                           @RequestParam String objCode,
                                           HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", topics.tagsOfVisible(objType, objCode, s.user(), s.role()));
        out.put("editable", RolePolicy.can(s.role(), RolePolicy.Capability.WRITE)
                && topics.canEditResourceTags(objType, objCode, s.user(), s.role()));
        out.put("objType", objType);
        out.put("objCode", objCode);
        return out;
    }

    /** 兼容批次 1 的主题打标路径（等价于 {@code objType=TOPIC} 的 {@code /tags/bind}） */
    @PostMapping("/topics/{code}/tags")
    public Map<String, Object> addTag(@PathVariable String code, @RequestBody Map<String, Object> body,
                                      HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.addTag(code, String.valueOf(body.get("tagCode")));
        audit.write(s.user(), s.role(), "TAG_BIND", "topic", code,
                String.valueOf(body.get("tagCode")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/topics/{code}/tags/{tagCode}")
    public Map<String, Object> removeTag(@PathVariable String code, @PathVariable String tagCode,
                                         HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.removeTag(code, tagCode);
        audit.write(s.user(), s.role(), "TAG_UNBIND", "topic", code, tagCode, clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 主题 ↔ 数据集 ----------------

    /**
     * 主题下的数据集。
     *
     * <p>无 READ 权限时返回 {@code accessible=false} 且 {@code rowCount=null} ——
     * 不是把数字灰掉，而是根本不下发。行数本身就是样本量信息。
     */
    @GetMapping("/topics/{code}/datasets")
    public Map<String, Object> datasets(@PathVariable String code, HttpServletRequest req) {
        AuthService.Session s = session(req);
        return topics.datasets(code, s.user(), s.role());
    }

    @PostMapping("/topics/{code}/datasets")
    public Map<String, Object> linkDataset(@PathVariable String code,
                                           @RequestBody Map<String, Object> body,
                                           HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.linkDataset(code, body, s.user());
        audit.write(s.user(), s.role(), "TOPIC_LINK_DATASET", "topic", code,
                String.valueOf(body.get("datasetCode")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/topics/{code}/datasets/{datasetCode}")
    public Map<String, Object> unlinkDataset(@PathVariable String code, @PathVariable String datasetCode,
                                             HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.unlinkDataset(code, datasetCode);
        audit.write(s.user(), s.role(), "TOPIC_UNLINK_DATASET", "topic", code, datasetCode,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 课题关联 ----------------

    @PostMapping("/topics/{code}/projects")
    public Map<String, Object> linkProject(@PathVariable String code,
                                           @RequestBody Map<String, Object> body,
                                           HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.linkProject(code, body);
        audit.write(s.user(), s.role(), "TOPIC_LINK_PROJECT", "topic", code,
                String.valueOf(body.get("projectCode")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/topics/{code}/projects/{projectCode}")
    public Map<String, Object> unlinkProject(@PathVariable String code, @PathVariable String projectCode,
                                             HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.unlinkProject(code, projectCode);
        audit.write(s.user(), s.role(), "TOPIC_UNLINK_PROJECT", "topic", code, projectCode,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 成果 ----------------

    @PostMapping("/topics/{code}/achievements")
    public Map<String, Object> createAchievement(@PathVariable String code,
                                                 @RequestBody Map<String, Object> body,
                                                 HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.createAchievement(code, body, s.user());
        audit.write(s.user(), s.role(), "ACHIEVEMENT_CREATE", "topic", code,
                String.valueOf(body.get("title")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    /**
     * 删成果。
     *
     * <p>路径用独立的 {@code /topic-achievements} 而不是
     * {@code /topics/achievements/{code}}：后者会与 {@code /topics/{code}}
     * 撞车 —— Spring 会把 achievements 当成一个主题编码，而这类冲突
     * 在启动时不报错，只在某个具体请求上 404，排查成本很高。
     */
    @DeleteMapping("/topic-achievements/{achieveCode}")
    public Map<String, Object> deleteAchievement(@PathVariable String achieveCode,
                                                 HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = topics.deleteAchievement(achieveCode);
        audit.write(s.user(), s.role(), "ACHIEVEMENT_DELETE", "achievement", achieveCode, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 跨项目联合分析 ----------------

    /**
     * 主题下的跨课题队列合并。
     *
     * <p>权限用 {@link RolePolicy.Capability#WRITE}（PI/RA/ANALYST + ADMIN）：
     * 合并结果会带出真实患者行，VIEWER 不该看到；而它又不是写操作，
     * 用 PROJECT_WRITE 会把 ANALYST 挡在外面，那正是最需要这个功能的人。
     *
     * <p>请求体可带 {@code projectCodes[]}（只看选中的几个课题）与
     * {@code commonOnly:true}（只输出公共列）。不传则取主题下全部关联课题。
     */
    @PostMapping("/topics/{code}/union")
    public Map<String, Object> union(@PathVariable String code,
                                     @RequestBody(required = false) Map<String, Object> body,
                                     HttpServletRequest req) {
        AuthService.Session s = requireUnionReader(req);
        List<String> projectCodes = stringList(body == null ? null : body.get("projectCodes"));
        boolean commonOnly = body != null && Boolean.TRUE.equals(body.get("commonOnly"));
        return unions.union(code, projectCodes, s.user(), s.role(), commonOnly);
    }

    /**
     * 联合分析结果导出 CSV。
     *
     * <p>走 {@link RolePolicy.Capability#EXPORT}：合并结果是患者行级明细，
     * 「能看」与「能带走」是两件事。审计记 {@code UNION_EXPORT}。
     *
     * <p>CSV 带 UTF-8 BOM 三字节（Excel 打开无 BOM 的 UTF-8 会按 GBK 解，中文全乱），
     * 口径与 {@code ExportService} 一致。
     */
    @GetMapping("/topics/{code}/union/export")
    public void exportUnion(@PathVariable String code,
                            @RequestParam(required = false) String projectCodes,
                            @RequestParam(required = false, defaultValue = "false") boolean commonOnly,
                            HttpServletRequest req, HttpServletResponse resp) throws IOException {
        AuthService.Session s = requireExporter(req);
        List<String> codes = new ArrayList<>();
        if (projectCodes != null && !projectCodes.isBlank()) {
            codes.addAll(Arrays.stream(projectCodes.split(","))
                    .map(String::trim).filter(x -> !x.isEmpty()).toList());
        }
        Map<String, Object> result = unions.union(code, codes, s.user(), s.role(), commonOnly);
        if (!Boolean.TRUE.equals(result.get("ok"))) {
            // 导出失败也走 200 + JSON？不行：浏览器会把它当文件下载。
            // 这里用 400 + JSON，前端 fetch 时先判 content-type 再决定提示。
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            resp.setContentType("application/json;charset=UTF-8");
            String msg = String.valueOf(result.get("message"));
            resp.getOutputStream().write(("{\"ok\":false,\"message\":\"" + jsonEscape(msg) + "\"}")
                    .getBytes(StandardCharsets.UTF_8));
            return;
        }
        String csv = unions.toCsv(result);
        String fileName = "union-" + code + ".csv";
        resp.setContentType("text/csv;charset=UTF-8");
        resp.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
        byte[] body = csv.getBytes(StandardCharsets.UTF_8);
        // 三字节 UTF-8 BOM：EF BB BF。必须逐字节写，不能 OutputStream.write('\uFEFF')
        //（那一步只写低八位 0xFF，落盘是孤立字节，Excel 仍按 GBK 解）
        try (OutputStream out = resp.getOutputStream()) {
            out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
            out.write(body);
            out.flush();
        }
        audit.write(s.user(), s.role(), "UNION_EXPORT", "topic", code,
                "projects=" + result.get("projects") + ",rows=" + result.get("total"),
                clientIp(req), "SUCCESS");
    }

    // ---------------- 鉴权 ----------------

    private AuthService.Session requireWriter(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.PROJECT_WRITE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "主题维护限管理员或首席研究员。当前角色：" + RolePolicy.label(s.role()));
        }
        return s;
    }

    /**
     * 打标的权限。
     *
     * <p>比改主题树宽一档：RA 也要能给自己课题的数据集贴标签（那是日常动作），
     * 但不能改主题树。故用 {@link RolePolicy.Capability#WRITE}（PI/RA/ANALYST + ADMIN），
     * 与 §3.4 的「PI/RA/ADMIN」取交集后再放宽到 ANALYST —— ANALYST 标数据集
     * 是分析过程中的正常动作，挡掉只会让他们改用文件名当标签。
     */
    private AuthService.Session requireTagWriter(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.WRITE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "打标限研究助理、数据分析师、首席研究员或管理员。当前角色："
                            + RolePolicy.label(s.role()));
        }
        return s;
    }

    private void requireResourceTagAccess(AuthService.Session session, String objType, String objCode) {
        if (!topics.canEditResourceTags(objType, objCode, session.user(), session.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权修改该资源的主题标签");
        }
    }

    private AuthService.Session requireUnionReader(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.WRITE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "联合分析限研究助理、数据分析师、首席研究员或管理员。当前角色："
                            + RolePolicy.label(s.role()));
        }
        return s;
    }

    private AuthService.Session requireExporter(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.EXPORT)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "导出限研究助理、数据分析师、首席研究员或管理员。当前角色："
                            + RolePolicy.label(s.role()));
        }
        return s;
    }

    private AuthService.Session session(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        return s;
    }

    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return req.getRemoteAddr();
    }

    /** 请求体里的 {@code projectCodes} 可能是 List，也可能是逗号串（curl 手搓时常见） */
    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) {
                    String v = String.valueOf(o).trim();
                    if (!v.isEmpty()) {
                        out.add(v);
                    }
                }
            }
            return out;
        }
        for (String part : String.valueOf(raw).split(",")) {
            String v = part.trim();
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
}
