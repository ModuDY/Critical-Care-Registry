package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.web.stats.ExampleStudies;
import com.ccr.web.stats.ExampleStudyController;
import com.ccr.web.stats.Table1Service;
import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.pack.ExamplePackService;
import com.ccr.web.stats.pack.PackBuilder;
import com.ccr.web.stats.pack.PackTextWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.UUID;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ExampleStudyTest {
    private Cookie login(AuthService auth, String role) {
        String user = role.toLowerCase(java.util.Locale.ROOT);
        String secret = UUID.randomUUID().toString();
        auth.addForTest(user, secret, user, role);
        return new Cookie("ccr_token", auth.login(user, secret).token());
    }

    @Test
    void installerSeedsOnlyNewProjectsAndCanRunTwice() throws Exception {
        Path sql = Path.of("deploy/sql/dm");
        String seed = Files.readString(sql.resolve("054_study_examples.sql"));
        assertEquals(seed, Files.readString(Path.of("deploy/sql/mysql/054_study_examples.sql")));
        var tables = java.util.regex.Pattern.compile("CREATE TABLE zing_ccr_db_prod\\.research_(topic|topic_achievement|project|project_member|topic_project|project_step) \\([\\s\\S]*?\\n\\);");
        try (var db = java.sql.DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
             var st = db.createStatement()) {
            st.execute("CREATE SCHEMA zing_ccr_db_prod");
            st.execute("CREATE TABLE zing_ccr_db_prod.job_sys_user(username VARCHAR, role VARCHAR, del_flag VARCHAR)");
            st.execute("INSERT INTO zing_ccr_db_prod.job_sys_user VALUES('admin','ADMIN','0')");
            for (String file : java.util.List.of("015_research_project.sql", "027_rbac.sql", "028_topics.sql", "029_project_step.sql")) {
                var ddl = tables.matcher(Files.readString(sql.resolve(file)).replace("\r", ""));
                while (ddl.find()) st.execute(ddl.group().replace("IDENTITY(1,1)", "AUTO_INCREMENT"));
            }
            for (int run = 0; run < 2; run++) {
                org.h2.tools.RunScript.execute(db, new java.io.StringReader(seed));
                for (String table : java.util.List.of("topic", "topic_achievement", "project", "project_member", "topic_project", "project_step")) {
                    var rs = st.executeQuery("SELECT COUNT(*) FROM zing_ccr_db_prod.research_" + table);
                    assertTrue(rs.next());
                    assertEquals(table.equals("project_step") ? 21 : 3, rs.getInt(1));
                }
            }
            try (var rows = st.executeQuery("SELECT project_code, evidence_json FROM zing_ccr_db_prod.research_project_step")) {
                var examples = new ExampleStudies(new Table1Service(null, new DataSourceProperties()));
                var json = new ObjectMapper();
                while (rows.next()) {
                    var info = json.readTree(rows.getString(2));
                    String code = rows.getString(1);
                    var design = ExampleStudies.DESIGNS.stream()
                        .filter(d -> ("DEMO-" + d.id()).equalsIgnoreCase(code)).findFirst().orElseThrow();
                    var sample = examples.get(design);
                    assertEquals(sample.fingerprint(), info.get("fingerprint").asText());
                    if (info.has("resultFingerprint")) assertEquals(sample.table().get("resultFingerprint"), info.get("resultFingerprint").asText());
                    if (info.has("files")) assertEquals(27, info.get("files").asInt());
                    if (info.has("report")) assertEquals(sample.summary(), info.get("report").asText());
                }
            }
        }
    }

    @Test
    void completeStudiesWithDownloadableEvidence() throws Exception {
        var json = new ObjectMapper();
        var studies = new ExampleStudies(new Table1Service(null, new DataSourceProperties()));
        var packs = new ExamplePackService(new ChartExportService(null), json);
        var auth = new AuthService();
        var mvc = MockMvcBuilders.standaloneSetup(new ExampleStudyController(studies, packs))
            .addInterceptors(new AuthInterceptor(auth)).build();
        var admin = login(auth, "ADMIN");
        var viewer = login(auth, "VIEWER");
        assertEquals(3, ExampleStudies.DESIGNS.size());
        for (var design : ExampleStudies.DESIGNS) {
            var study = studies.get(design);
            String path = "/api/stats/examples/" + design.id();
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path + "/files/study.zip").cookie(viewer)).andExpect(status().isForbidden());
            var detail = mvc.perform(get(path).cookie(admin)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            assertFalse(json.readTree(detail).has("csv"));
            var metadata = mvc.perform(get(path + "/pack").cookie(admin)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            var download = mvc.perform(get(path + "/files/study.zip").cookie(admin)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            assertEquals(json.readTree(metadata).get("sha256").asText(), PackTextWriter.sha256Hex(download));
            var entries = new HashMap<String, byte[]>();
            try (var zip = new ZipInputStream(new ByteArrayInputStream(download))) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    assertNull(entries.put(entry.getName(), zip.readAllBytes()));
                }
            }
            assertTrue(entries.keySet().containsAll(PackBuilder.allPaths()));
            assertEquals(27, entries.size());
            assertEquals(361, new String(entries.get("data/source-encounters.csv"), StandardCharsets.UTF_8).lines().count());
            assertTrue(new String(entries.get("data/source-events.csv"), StandardCharsets.UTF_8).lines().count() > 360);
            assertEquals(study.total(), study.rows().stream().map(java.util.List::getFirst).distinct().count());
            assertTrue(study.rows().stream().allMatch(row -> row.size() == study.headers().size()));
            assertTrue((int) study.steps().getLast().get("excluded") > 0);
            assertEquals(study.total(), new String(entries.get("data/synthetic-stays.csv"), StandardCharsets.UTF_8).lines().count() - 1);
            var hashes = new String(entries.get(PackBuilder.P_SUMS), StandardCharsets.UTF_8).lines()
                .filter(line -> line.matches("[a-f0-9]{64}  .+")).toList();
            assertEquals(entries.size() - 2, hashes.size());
            for (var line : hashes) assertEquals(line.substring(0,64), PackTextWriter.sha256Hex(entries.get(line.substring(66))));
            for (String key : ChartExportService.KEYS) {
                for (String format : java.util.List.of("png","svg","pdf","csv")) {
                    var figure = mvc.perform(get(path + "/files/" + key + "." + format).cookie(admin))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
                    assertArrayEquals(entries.get("figures/" + key + ("csv".equals(format) ? "-data.csv" : "." + format)), figure);
                    if ("png".equals(format)) assertEquals(1200, ImageIO.read(new ByteArrayInputStream(figure)).getWidth());
                }
            }
            String destination = System.getProperty("ccr.example.output");
            if (destination != null) {
                Path dir = Files.createDirectories(Path.of(destination, design.id()));
                Files.write(dir.resolve("study.json"), detail);
                Files.write(dir.resolve("pack.json"), metadata);
                Files.write(dir.resolve(study.code() + ".zip"), download);
                Files.write(dir.resolve("flow.png"), entries.get(PackBuilder.P_STROBE_PNG));
                for (String key : ChartExportService.KEYS) Files.write(dir.resolve(key + ".png"), entries.get("figures/" + key + ".png"));
            }
        }
    }
}
