package com.ccr.web.auth;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.DeploymentProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实 HTTP 映射→会话→资源鉴权→JDBC 写入→审计，使用独立 H2，禁止生产依赖。 */
class PermissionHttpTest {
    MockMvc mvc;
    private AuthService auth;
    private JdbcTemplate db;
    private ProjectService projects;
    private DatasetBuilderService builder;
    private final ObjectMapper json = new ObjectMapper();
    private static final String PASSWORD = "local-test-password";

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:http" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(source);
        String rbac = Files.readString(Path.of("deploy/sql/mysql/027_rbac.sql"))
                .replace("zing_ccr_db_prod.", "PUBLIC.");
        try (var connection = source.getConnection()) {
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.ByteArrayResource(rbac.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        String entry = Files.readString(Path.of("deploy/sql/mysql/046_research_data_entry.sql"))
                .replace("zing_ccr_db_prod.", "PUBLIC.");
        try (var connection = source.getConnection()) {
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.ByteArrayResource(entry.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        db.execute("CREATE TABLE job_sys_user(username VARCHAR(64) PRIMARY KEY,pwd_hash VARCHAR(64),display_name VARCHAR(64),role VARCHAR(32),status VARCHAR(16),del_flag CHAR DEFAULT '0',create_by VARCHAR(32),create_time TIMESTAMP,update_by VARCHAR(32),update_time TIMESTAMP)");
        db.execute("CREATE TABLE research_project(project_code VARCHAR(64),create_by VARCHAR(64),del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE research_dataset(dataset_code VARCHAR(64),project_code VARCHAR(64),del_flag CHAR DEFAULT '0')");
        for (Map.Entry<String, String> user : Map.of("admin", "ADMIN", "chief", "PI", "entry", "ENTERER", "analyst", "ANALYST", "viewer", "VIEWER", "outsider", "PI").entrySet()) {
            db.update("INSERT INTO job_sys_user(username,pwd_hash,display_name,role,status) VALUES(?,?,?,?,'ACTIVE')",
                    user.getKey(), AuthService.hashPassword(PASSWORD), user.getKey(), user.getValue());
        }
        db.update("INSERT INTO research_project VALUES('P1','chief','0')");
        db.update("INSERT INTO research_dataset VALUES('DS1','P1','0')");
        for (String[] member : new String[][]{{"chief", "PI"}, {"entry", "ENTERER"}, {"analyst", "ANALYST"}, {"viewer", "VIEWER"}}) {
            db.update("INSERT INTO research_project_member(project_code,username,member_role) VALUES('P1',?,?)", member[0], member[1]);
        }
        DataSourceProperties props = new DataSourceProperties();
        props.getResearch().getSchemas().setCore("PUBLIC");
        DataSourceRegistry registry = mock(DataSourceRegistry.class);
        when(registry.getResearch()).thenReturn(source);
        auth = new AuthService(registry);
        AuditService audit = new AuditService(registry, props);
        UserService users = new UserService(registry, props, audit);
        var entries = new ResearchEntryController(new ResearchEntryService(registry, props, users, audit, json));
        var userController = new UserController(auth, users, audit);
        projects = mock(ProjectService.class);
        builder = mock(DatasetBuilderService.class);
        var api = new ApiController(auth, new DeploymentProperties(), mock(ResearchQueryService.class), projects,
                mock(DatasetService.class), builder, mock(ExportService.class), mock(VariableService.class), mock(EtlService.class));
        ReflectionTestUtils.setField(api, "access", users);
        var authController = new AuthController(auth);
        ReflectionTestUtils.setField(authController, "audit", audit);
        mvc = MockMvcBuilders.standaloneSetup(entries, userController, api, authController)
                .addInterceptors(new AuthInterceptor(auth), new ResourceAccessInterceptor(users))
                .setControllerAdvice(new DeniedAuditAdvice(audit, null)).build();
    }

    private Cookie login(String user) {
        var result = auth.login(user, PASSWORD);
        assertNotNull(result);
        return new Cookie("ccr_token", result.token());
    }

    private String payload(int revision) throws Exception {
        return json.writeValueAsString(Map.of("subjectCode", "SUBJECT-A", "values", Map.of("research_score", 3), "revision", revision));
    }

    @Test
    void entryCreateUpdateConflictAndAuditTransaction() throws Exception {
        Cookie entry = login("entry");
        mvc.perform(post("/api/projects/P1/entries/REC-A").cookie(entry).contentType("application/json").content(payload(0)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
        mvc.perform(put("/api/projects/P1/entries/REC-A").cookie(entry).contentType("application/json").content(payload(1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
        mvc.perform(put("/api/projects/P1/entries/REC-A").cookie(entry).contentType("application/json").content(payload(1)))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/projects/P1/entries").cookie(entry))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].revision").value(2));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM job_audit_log WHERE action LIKE 'ENTRY_%'", Integer.class));
        assertFalse(db.queryForList("SELECT detail FROM job_audit_log", String.class).toString().contains("research_score"));
        db.execute("DROP TABLE job_audit_log");
        mvc.perform(post("/api/projects/P1/entries/REC-B").cookie(entry).contentType("application/json").content(payload(0)))
                .andExpect(status().isServiceUnavailable());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM research_data_entry", Integer.class));
    }

    @Test
    void dutiesAreSeparatedAndRevokedMemberImmediatelyLosesEntryAccess() throws Exception {
        mvc.perform(post("/api/projects/P1/entries/REC-A").cookie(login("analyst")).contentType("application/json").content(payload(0)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/dashboard/kpis").cookie(login("entry"))).andExpect(status().isForbidden());
        Cookie entry = login("entry");
        mvc.perform(get("/api/projects/P1/entries").cookie(entry)).andExpect(status().isOk());
        mvc.perform(delete("/api/projects/P1/members/entry").cookie(login("chief"))).andExpect(status().isOk());
        mvc.perform(get("/api/projects/P1/entries").cookie(entry)).andExpect(status().isForbidden());
    }

    @Test
    void roleEditorAndDatasetAclCannotExpandTheirOwnAuthority() throws Exception {
        Cookie admin = login("admin");
        mvc.perform(put("/api/users/analyst").cookie(admin).contentType("application/json").content("{\"role\":\"made-up\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false));
        mvc.perform(post("/api/datasets/DS1/acl").cookie(login("chief")).contentType("application/json")
                        .content("{\"granteeType\":\"USER\",\"grantee\":\"analyst\",\"accessLevel\":\"EDIT\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
        mvc.perform(post("/api/datasets/DS1/acl").cookie(login("analyst")).contentType("application/json")
                        .content("{\"granteeType\":\"USER\",\"grantee\":\"viewer\",\"accessLevel\":\"EXPORT\"}"))
                .andExpect(status().isForbidden());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM research_dataset_acl", Integer.class));
    }

    @Test
    void projectReadOnlyCannotWriteAndOutsidersCannotBuildOrReadDetails() throws Exception {
        mvc.perform(put("/api/projects/P1").cookie(login("viewer")).contentType("application/json").content("{\"description\":\"changed\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/projects/P1").cookie(login("outsider"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/datasets/build").cookie(login("outsider")).contentType("application/json").content("{\"projectCode\":\"P1\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/datasets/DS1/baseline").cookie(login("outsider"))).andExpect(status().isForbidden());
        verifyNoInteractions(projects, builder);
    }

    @Test
    void sessionDowngradeDisableAndPasswordResetTakeEffectOnHttp() throws Exception {
        Cookie analyst = login("analyst");
        mvc.perform(put("/api/users/analyst").cookie(login("admin")).contentType("application/json").content("{\"role\":\"VIEWER\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/permissions").cookie(analyst)).andExpect(jsonPath("$.EXPORT").value(false));
        mvc.perform(post("/api/users/analyst/password").cookie(login("admin")).contentType("application/json").content("{\"password\":\"new-test-password\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/permissions").cookie(analyst)).andExpect(status().isUnauthorized());
        Cookie viewer = login("viewer");
        mvc.perform(put("/api/users/viewer").cookie(login("admin")).contentType("application/json").content("{\"status\":\"DISABLED\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/permissions").cookie(viewer)).andExpect(status().isUnauthorized());
    }

    @Test
    void memberDowngradeAndForbiddenActionsAreAudited() throws Exception {
        mvc.perform(put("/api/projects/P1/members/analyst").cookie(login("chief")).contentType("application/json")
                        .content("{\"memberRole\":\"VIEWER\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
        mvc.perform(get("/api/audit-logs").cookie(login("analyst"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/audit-logs").cookie(login("admin"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].action").value("ACCESS_DENIED"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM job_audit_log WHERE action='MEMBER_UPDATE'", Integer.class));
    }

    @Test
    void authorizationChangesRollbackWhenAuditStorageFails() throws Exception {
        Cookie admin = login("admin");
        Cookie chief = login("chief");
        db.execute("DROP TABLE job_audit_log");
        mvc.perform(put("/api/users/analyst").cookie(admin).contentType("application/json").content("{\"role\":\"VIEWER\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false));
        assertEquals("ANALYST", db.queryForObject("SELECT role FROM job_sys_user WHERE username='analyst'", String.class));
        mvc.perform(put("/api/projects/P1/members/analyst").cookie(chief).contentType("application/json").content("{\"memberRole\":\"VIEWER\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false));
        assertEquals("ANALYST", db.queryForObject("SELECT member_role FROM research_project_member WHERE username='analyst'", String.class));
        mvc.perform(post("/api/datasets/DS1/acl").cookie(chief).contentType("application/json")
                        .content("{\"granteeType\":\"USER\",\"grantee\":\"analyst\",\"accessLevel\":\"READ\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM research_dataset_acl", Integer.class));
    }

    @Test
    void malformedEntryAndCrossOriginChangesAreRejected() throws Exception {
        Cookie entry = login("entry");
        mvc.perform(post("/api/projects/P1/entries/REC-A").cookie(entry).contentType("application/json")
                        .content("{\"subjectCode\":\"SUB-A\",\"values\":{}}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/projects/P1/entries/REC-A").cookie(entry).contentType("application/json")
                        .content("{\"subjectCode\":\"SUB-A\",\"values\":{\"field\":{\"nested\":true}}}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/projects/P1/entries/REC-A").cookie(entry).contentType("application/json").content(payload(0)))
                .andExpect(status().isOk());
        mvc.perform(put("/api/projects/P1/entries/REC-A").cookie(entry).contentType("application/json")
                        .content("{\"subjectCode\":\"SUB-A\",\"values\":{\"field\":1},\"revision\":1.5}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/users/analyst").cookie(login("admin")).header("Origin", "https://other.invalid")
                        .contentType("application/json").content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        assertEquals("ANALYST", db.queryForObject("SELECT role FROM job_sys_user WHERE username='analyst'", String.class));
    }

    @Test
    void loginSuccessFailureAndLogoutAreAuditedWithoutCredentials() throws Exception {
        mvc.perform(post("/api/auth/login").contentType("application/json")
                        .content("{\"username\":\"chief\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized());
        var response = mvc.perform(post("/api/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("username", "chief", "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn().getResponse();
        String token = response.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1];
        mvc.perform(post("/api/auth/logout").cookie(new Cookie("ccr_token", token))).andExpect(status().isOk());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM job_audit_log", Integer.class));
        assertFalse(db.queryForList("SELECT detail FROM job_audit_log", String.class).toString().contains(PASSWORD));
        assertNull(auth.verify(token));
    }

    @Test
    void realBrowserCanManagePermissionsAndEnterResearchData() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("permissions.browser"),
                "浏览器验收通过 -Dpermissions.browser=true 单独运行");
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath();
                if (path.startsWith("/api/")) {
                    var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .request(org.springframework.http.HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI())
                            .content(exchange.getRequestBody().readAllBytes()).with(req -> {
                                req.setServerName("127.0.0.1");
                                req.setServerPort(server.getAddress().getPort());
                                return req;
                            });
                    exchange.getRequestHeaders().forEach((key, values) -> request.header(key, values.toArray()));
                    String cookies = exchange.getRequestHeaders().getFirst("Cookie");
                    if (cookies != null) for (String pair : cookies.split(";")) {
                        String[] parts = pair.trim().split("=", 2);
                        if (parts.length == 2) request.cookie(new Cookie(parts[0], parts[1]));
                    }
                    var response = mvc.perform(request).andReturn().getResponse();
                    for (String name : response.getHeaderNames()) exchange.getResponseHeaders().put(name, new java.util.ArrayList<>(response.getHeaders(name)));
                    byte[] body = response.getContentAsByteArray();
                    exchange.sendResponseHeaders(response.getStatus(), body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    String resource = path.startsWith("/app/") && !path.endsWith(".html") ? path + ".html" : path;
                    Path root = Path.of("src/main/resources/static").toAbsolutePath().normalize();
                    Path file = root.resolve(resource.substring(1)).normalize();
                    if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                        exchange.sendResponseHeaders(404, -1);
                    } else {
                        String type = resource.endsWith(".js") ? "application/javascript" : resource.endsWith(".css") ? "text/css" : "text/html";
                        exchange.getResponseHeaders().set("Content-Type", type + ";charset=UTF-8");
                        byte[] body = Files.readAllBytes(file);
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                }
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, -1);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            Path log = Path.of(".workbuddy/tmp/permissions-browser.log");
            var process = new ProcessBuilder("node", "tests/e2e/permissions-browser.js", "http://127.0.0.1:" + server.getAddress().getPort())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            boolean finished = process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            assertTrue(finished, "浏览器验收超时");
            assertEquals(0, process.exitValue(), Files.readString(log));
            assertEquals(2, db.queryForObject("SELECT revision_no FROM research_data_entry WHERE record_code='BROWSER-A'", Integer.class));
        } finally { server.stop(0); }
    }
}
