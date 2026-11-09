package com.ccr.web.topic;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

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
 */
@RestController
@RequestMapping("/api")
public class TopicController {

    private final AuthService auth;
    private final TopicService topics;
    private final AuditService audit;

    public TopicController(AuthService auth, TopicService topics, AuditService audit) {
        this.auth = auth;
        this.topics = topics;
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

    @PostMapping("/topics/{code}/tags")
    public Map<String, Object> addTag(@PathVariable String code, @RequestBody Map<String, Object> body,
                                      HttpServletRequest req) {
        requireWriter(req);
        return topics.addTag(code, String.valueOf(body.get("tagCode")));
    }

    @DeleteMapping("/topics/{code}/tags/{tagCode}")
    public Map<String, Object> removeTag(@PathVariable String code, @PathVariable String tagCode,
                                         HttpServletRequest req) {
        requireWriter(req);
        return topics.removeTag(code, tagCode);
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

    // ---------------- 鉴权 ----------------

    private AuthService.Session requireWriter(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.PROJECT_WRITE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "主题维护限管理员或首席研究员。当前角色：" + RolePolicy.label(s.role()));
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
}
