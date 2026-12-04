package com.ccr.web.lineage;

import com.ccr.web.AuthService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 血缘视图接口：端到端「源系统 → STG → 核心 → 派生 → 研究视图」。
 *
 * <p><b>限管理员</b>（与 /api/etl/graph 同一判定）：血缘会暴露
 * 源系统表名与加工口径，属平台内部元数据，不向研究角色开放。
 * 研究员要找「这个变量从哪来」，走变量字典页的来源模块列，
 * 那是面向研究的口径。
 */
@RestController
@RequestMapping("/api/lineage")
public class LineageController {

    private final LineageService lineage;

    public LineageController(LineageService lineage) {
        this.lineage = lineage;
    }

    /**
     * 完整血缘图：节点 + 边 + 图层。
     *
     * <p>全部来自代码元数据（StgMappings 直出 + LineageCatalog 注解），
     * 不查库——库不可读时血缘仍能渲染。
     */
    @GetMapping
    public Map<String, Object> graph(HttpServletRequest req) {
        requireAdmin(req);
        return lineage.graph();
    }

    private AuthService.Session requireAdmin(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.ETL_RUN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "血缘视图限管理员。当前角色：" + RolePolicy.label(s.role()));
        }
        return s;
    }
}
