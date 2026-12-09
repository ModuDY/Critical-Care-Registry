package com.ccr.web.auth;

import com.ccr.web.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@Controller
public class ResearchEntryController {
    private final ResearchEntryService entries;

    public ResearchEntryController(ResearchEntryService entries) { this.entries = entries; }

    @GetMapping("/api/projects/{code}/entries")
    @ResponseBody
    public Map<String, Object> list(@PathVariable String code,
                                    @RequestParam(defaultValue = "50") int limit, HttpServletRequest req) {
        return entries.list(code, session(req), limit);
    }

    @PostMapping("/api/projects/{code}/entries/{recordCode}")
    @ResponseBody
    public Map<String, Object> create(@PathVariable String code, @PathVariable String recordCode,
                                      @RequestBody Map<String, Object> body, HttpServletRequest req) {
        return entries.save(code, recordCode, body, session(req), req.getRemoteAddr(), true);
    }

    @PutMapping("/api/projects/{code}/entries/{recordCode}")
    @ResponseBody
    public Map<String, Object> update(@PathVariable String code, @PathVariable String recordCode,
                                      @RequestBody Map<String, Object> body, HttpServletRequest req) {
        return entries.save(code, recordCode, body, session(req), req.getRemoteAddr(), false);
    }

    private AuthService.Session session(HttpServletRequest req) {
        if (req.getAttribute("ccr.session") instanceof AuthService.Session s) return s;
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
    }
}
