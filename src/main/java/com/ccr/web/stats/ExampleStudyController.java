package com.ccr.web.stats;

import com.ccr.web.AuthService;
import com.ccr.web.auth.RolePolicy;
import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.pack.ExamplePackService;
import com.ccr.web.stats.pack.PackFile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/api/stats/examples")
public class ExampleStudyController {
    private final ExampleStudies studies;
    private final ExamplePackService packs;

    public ExampleStudyController(ExampleStudies studies, ExamplePackService packs) {
        this.studies = studies;
        this.packs = packs;
    }

    private ExampleStudies.Study study(String id) {
        return ExampleStudies.DESIGNS.stream().filter(d -> d.id().equals(id)).findFirst()
            .map(studies::get).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/{id}")
    public ExampleStudies.Study detail(@PathVariable String id) {
        return study(id);
    }

    @GetMapping("/{id}/pack")
    public Map<String, Object> manifest(@PathVariable String id) {
        var archive = packs.archive(study(id));
        return Map.of("id", archive.id(), "sha256", archive.sha256(), "bytes", archive.zip().length,
            "files", archive.files().stream().map(PackFile::path).toList());
    }

    @GetMapping("/{id}/files/{name}")
    public ResponseEntity<byte[]> file(@PathVariable String id, @PathVariable String name,
                                       @RequestAttribute("ccr.session") AuthService.Session session) {
        var s = study(id);
        boolean preview = name.matches("(los|outcome|score|flow)\\.png");
        if (!preview && !RolePolicy.can(session.role(), RolePolicy.Capability.EXPORT)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String path;
        if (name.equals("study.zip")) path = null;
        else if (name.equals("table1.csv")) path = "table1/table1.csv";
        else if (name.equals("flow.png")) path = "strobe/strobe-flow.png";
        else if (name.matches("(los|outcome|score)\\.(png|svg|pdf|csv)")) {
            path = "figures/" + name.replace(".csv", "-data.csv");
        } else throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var archive = packs.archive(s);
        String format = name.substring(name.lastIndexOf('.') + 1);
        String mime = path == null ? "application/zip" : ChartExportService.contentType(format);
        String disposition = preview ? "inline" : "attachment";
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, mime)
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition + "; filename=\"" + s.code() + "-" + name + "\"")
            .header("X-Content-Type-Options", "nosniff").body(path == null ? archive.zip() : archive.file(path));
    }
}
