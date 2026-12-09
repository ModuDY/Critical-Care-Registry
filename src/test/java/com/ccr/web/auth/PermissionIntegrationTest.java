package com.ccr.web.auth;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.AuthService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PermissionIntegrationTest {
    private UserService users;
    private JdbcTemplate db;
    private AuthService auth;
    private ResourceAccessInterceptor guard;

    @BeforeEach
    void setUp() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:permissions" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE research_project(project_code VARCHAR(64),create_by VARCHAR(64),del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE research_project_member(id BIGINT AUTO_INCREMENT PRIMARY KEY,project_code VARCHAR(64),username VARCHAR(64),member_role VARCHAR(32),del_flag CHAR DEFAULT '0', create_time TIMESTAMP)");
        db.execute("CREATE TABLE research_dataset(dataset_code VARCHAR(64),project_code VARCHAR(64),del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE research_dataset_acl(dataset_code VARCHAR(64),grantee_type VARCHAR(32),grantee VARCHAR(64),access_level VARCHAR(32),del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE job_sys_user(username VARCHAR(64),pwd_hash VARCHAR(64),display_name VARCHAR(64),role VARCHAR(32),status VARCHAR(16),del_flag CHAR DEFAULT '0')");
        db.update("INSERT INTO research_project VALUES('P1','chief','0')");
        db.update("INSERT INTO research_project_member(project_code,username,member_role,del_flag) VALUES('P1','chief','PI','0'),('P1','reader','VIEWER','0')");
        db.update("INSERT INTO research_dataset VALUES('DS1','P1','0'),('DS2',NULL,'0')");
        db.update("INSERT INTO job_sys_user VALUES('chief',?,'负责人','PI','ACTIVE','0')", AuthService.hashPassword("test-password"));
        DataSourceRegistry registry = mock(DataSourceRegistry.class);
        when(registry.getResearch()).thenReturn(source);
        DataSourceProperties props = new DataSourceProperties();
        props.getResearch().getSchemas().setCore("PUBLIC");
        users = new UserService(registry, props, mock(AuditService.class));
        auth = new AuthService(registry);
        guard = new ResourceAccessInterceptor(users);
    }

    @Test
    void projectReadDoesNotConferWrite() {
        assertEquals("READ", users.projectAccess("P1", "reader", "RA"));
        assertNull(users.projectAccess("P1", "outsider", "PI"));
        assertFalse(users.canManageProject("P1", "reader", "PI"));
        assertTrue(users.canManageProject("P1", "chief", "PI"));
    }

    @Test
    void removingLastMemberNeverMakesProjectPublic() {
        db.update("UPDATE research_project_member SET del_flag='1'");
        assertTrue(users.configuredProjects().contains("P1"));
        assertNull(users.projectAccess("P1", "outsider", "RA"));
        assertNull(users.datasetAccess("DS1", "outsider", "RA"));
    }

    @Test
    void explicitDatasetAclReplacesInheritanceAndRevocationPersists() {
        assertEquals("EDIT", users.datasetAccess("DS1", "chief", "PI"));
        db.update("INSERT INTO research_dataset_acl VALUES('DS1','USER','reader','READ','0')");
        assertEquals("READ", users.datasetAccess("DS1", "reader", "RA"));
        assertNull(users.datasetAccess("DS1", "chief", "PI"));
        assertTrue(users.canManageDataset("DS1", "chief", "PI"));
        db.update("UPDATE research_dataset_acl SET del_flag='1'");
        assertNull(users.datasetAccess("DS1", "reader", "RA"));
        assertNull(users.datasetAccess("DS1", "chief", "PI"));
    }

    @Test
    void datasetEditorCannotManagePermissionsAndStandaloneIsPrivate() {
        db.update("INSERT INTO research_dataset_acl VALUES('DS1','USER','reader','EDIT','0')");
        assertEquals("EDIT", users.datasetAccess("DS1", "reader", "PI"));
        assertFalse(users.canManageDataset("DS1", "reader", "PI"));
        assertNull(users.datasetAccess("DS2", "reader", "RA"));
        assertNull(users.datasetAccess("missing", "reader", "RA"));
        assertNull(users.datasetAccess("DS1", "reader", "ENTERER"));
        assertFalse(UserService.atLeast("READ", "typo"));
    }

    @Test
    void userSpecificPermissionCanNarrowRolePermission() {
        db.update("INSERT INTO research_dataset_acl VALUES('DS1','ROLE','RA','EXPORT','0'),('DS1','USER','reader','READ','0')");
        assertEquals("READ", users.datasetAccess("DS1", "reader", "RA"));
        assertEquals("EXPORT", users.datasetAccess("DS1", "other", "RA"));
    }

    @Test
    void permissionStorageFailureNeverGrantsAccess() {
        db.execute("DROP TABLE research_dataset_acl");
        assertNull(users.datasetAccess("DS1", "chief", "PI"));
        db.execute("DROP TABLE research_project_member");
        assertThrows(ResponseStatusException.class, () -> users.visibleProjects("reader", "RA"));
        assertThrows(ResponseStatusException.class, users::configuredProjects);
    }

    @Test
    void existingSessionObservesRoleChangeAndDisable() {
        var login = auth.login("chief", "test-password");
        assertNotNull(login);
        db.update("UPDATE job_sys_user SET role='VIEWER'");
        assertEquals("VIEWER", auth.verify(login.token()).role());
        db.update("UPDATE job_sys_user SET status='DISABLED'");
        assertNull(auth.verify(login.token()));
    }

    @Test
    void allResourceRoutesCheckScopeBeforeCallingBusinessCode() {
        for (String path : new String[]{"/api/projects/P1", "/api/datasets/DS1/manifest", "/api/datasets/DS1/preview"}) {
            MockHttpServletRequest req = request("GET", path, "outsider", "RA");
            req.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                    Map.of("code", path.contains("projects") ? "P1" : "DS1"));
            assertThrows(ResponseStatusException.class, () -> guard.preHandle(req, new MockHttpServletResponse(), null));
        }
        MockHttpServletRequest req = request("PUT", "/api/projects/P1", "reader", "RA");
        req.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("code", "P1"));
        assertThrows(ResponseStatusException.class, () -> guard.preHandle(req, new MockHttpServletResponse(), null));
    }

    @Test
    void entererCannotReadAnalysisAndCrossOriginWritesAreRejected() {
        MockHttpServletRequest req = request("GET", "/api/stats/table1", "reader", "ENTERER");
        assertThrows(ResponseStatusException.class, () -> guard.preHandle(req, new MockHttpServletResponse(), null));
        MockHttpServletRequest crossSite = request("POST", "/api/projects", "chief", "ADMIN");
        crossSite.addHeader("Origin", "https://evil.invalid");
        assertThrows(ResponseStatusException.class, () -> guard.preHandle(crossSite, new MockHttpServletResponse(), null));
    }

    private MockHttpServletRequest request(String method, String path, String user, String role) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setAttribute("ccr.session", new AuthService.Session(user, user, role, Long.MAX_VALUE));
        return req;
    }
}
