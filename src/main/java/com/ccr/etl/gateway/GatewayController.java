package com.ccr.etl.gateway;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/api/etl/gateway")
public class GatewayController {
    private final ObservationGateway gateway;
    private final AuditService audit;

    public GatewayController(ObservationGateway gateway, AuditService audit) {
        this.gateway = gateway;
        this.audit = audit;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        requireAdmin(request);
        return Map.of("sources", gateway.sources(), "mappings", gateway.mappings(), "published", gateway.lineage());
    }

    @PostMapping("/preview")
    public ObservationGateway.Preview preview(@RequestBody ObservationMapping mapping, HttpServletRequest request) {
        requireAdmin(request);
        return gateway.preview(mapping);
    }

    @GetMapping("/sources/{source}/tables/{table}/columns")
    public Map<String, Object> columns(@PathVariable String source, @PathVariable String table, HttpServletRequest request) {
        requireAdmin(request);
        return Map.of("columns", gateway.columns(source, table));
    }

    @PostMapping("/query")
    public Map<String, GatewaySource.QueryPlan> query(@RequestBody ObservationMapping mapping, HttpServletRequest request) {
        requireAdmin(request);
        return gateway.queries(mapping);
    }

    @PostMapping("/draft")
    public ObservationGateway.Details save(@RequestBody ObservationMapping mapping, HttpServletRequest request) {
        var session = requireAdmin(request);
        var result = gateway.save(mapping, session.user());
        audit.write(session.user(), session.role(), "ETL_GATEWAY_DRAFT", "etl-gateway", mapping.channelCode(),
                "revision=" + result.revision(), request.getRemoteAddr(), "SUCCESS");
        return result;
    }

    @PostMapping("/{channel}/versions/{revision}/publish")
    public ObservationGateway.Details publish(@PathVariable String channel, @PathVariable int revision, HttpServletRequest request) {
        var session = requireAdmin(request);
        var result = gateway.publish(channel, revision, session.user());
        audit.write(session.user(), session.role(), "ETL_GATEWAY_PUBLISH", "etl-gateway", channel,
                "revision=" + revision, request.getRemoteAddr(), "SUCCESS");
        return result;
    }

    @GetMapping("/{channel}/runs")
    public Map<String, Object> history(@PathVariable String channel, HttpServletRequest request) {
        requireAdmin(request);
        return Map.of("rows", gateway.history(channel, 25));
    }

    @GetMapping("/{channel}/versions/{revision}")
    public ObservationGateway.Details version(@PathVariable String channel, @PathVariable int revision, HttpServletRequest request) {
        requireAdmin(request);
        return gateway.version(channel, revision);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail badMapping(IllegalArgumentException error) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, error.getMessage());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ProblemDetail conflictingDraft() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "配置版本已变化，请刷新后重试");
    }

    @ExceptionHandler(DataAccessException.class)
    public ProblemDetail storageUnavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "科研库的抽取配置不可读，请核对 044_etl_gateway.sql");
    }

    private static AuthService.Session requireAdmin(HttpServletRequest request) {
        if (!(request.getAttribute("ccr.session") instanceof AuthService.Session session)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        if (!RolePolicy.can(session.role(), RolePolicy.Capability.ETL_RUN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可以管理抽取通道");
        }
        return session;
    }
}
