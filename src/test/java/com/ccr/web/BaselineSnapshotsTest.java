package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.stats.Table1Controller;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ccr.web.cohort.DerivedSnapshot;
import com.ccr.web.stats.Table1Plan;
import com.ccr.web.stats.Table1Service;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BaselineSnapshotsTest {
    @Test
    void refusesInvalidSelections() {
        assertThrows(IllegalArgumentException.class, () -> Table1Plan.select(List.of(), ""));
        assertThrows(IllegalArgumentException.class, () -> Table1Plan.select(List.of("age", "age"), ""));
        assertThrows(IllegalArgumentException.class, () -> Table1Plan.select(List.of("gender"), "gender"));
        assertThrows(IllegalArgumentException.class, () -> Table1Plan.select(List.of("gender"), "age"));
        assertThrows(IllegalArgumentException.class, () -> Table1Plan.select(List.of("age", "unknown"), ""));
        assertThrows(IllegalArgumentException.class, () -> Table1Plan.select(List.of("age", 3), ""));
    }

    @Test
    void freezesSelectedColumnsAndReplaysWithoutSources() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        DataSourceRegistry registry = mock(DataSourceRegistry.class);
        when(registry.getResearch()).thenReturn(source);
        var props = new DataSourceProperties();
        props.getResearch().getSchemas().setCore("public");
        props.getResearch().getSchemas().setStg("public");
        props.getResearch().getSchemas().setResearch("public");
        var tables = new Table1Service(registry, props);
        var builder = new DatasetBuilderService(registry, props, new ManifestService(registry, props), tables);
        try (var c = source.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TABLE dim_patient(id INT, patient_hash VARCHAR, birth_year INT, gender VARCHAR)");
            st.execute("CREATE TABLE dim_stay(id INT, patient_id INT, in_depart_time TIMESTAMP, del_flag CHAR)");
            st.execute("INSERT INTO dim_patient VALUES(1,'a',1980,'女'),(2,'b',1970,NULL),(3,'c',NULL,'男')");
            st.execute("INSERT INTO dim_stay VALUES(1,1,'2026-01-01','0'),(2,2,'2026-01-02','0'),"
                    + "(3,3,'2026-01-03','0'),(4,1,'2026-01-04','1')");
            for (String table : DerivedSnapshot.keyToTable().values()) {
                st.execute("CREATE TABLE " + table + "(stay_id INT, load_batch VARCHAR, del_flag CHAR,"
                        + " create_time TIMESTAMP, algorithm_version VARCHAR, window_rule VARCHAR, baseline_rule VARCHAR)");
                st.execute("INSERT INTO " + table + " VALUES(1,'B01','0',CURRENT_TIMESTAMP,'v1','w','b')");
            }
            st.execute("CREATE TABLE job_etl_watermark(task_code VARCHAR, src_table VARCHAR, watermark VARCHAR,"
                    + " watermark_type VARCHAR, del_flag CHAR)");
            st.execute("CREATE TABLE dim_item(item_code VARCHAR, item_name VARCHAR, item_unit VARCHAR,"
                    + " source_module VARCHAR, update_time TIMESTAMP, del_flag CHAR)");
            st.execute("CREATE TABLE research_dataset(dataset_code VARCHAR PRIMARY KEY, dataset_name VARCHAR,"
                    + " project_code VARCHAR, table_name VARCHAR, row_count INT, column_count INT, build_status VARCHAR,"
                    + " data_layer VARCHAR, cohort_filter VARCHAR, description VARCHAR, del_flag CHAR, create_by VARCHAR,"
                    + " create_time TIMESTAMP, update_time TIMESTAMP, last_build_time TIMESTAMP, last_error VARCHAR,"
                    + " snapshot_batch VARCHAR)");
            st.execute("CREATE TABLE research_dataset_manifest(dataset_code VARCHAR PRIMARY KEY, table_name VARCHAR,"
                    + " cohort_filter VARCHAR, cohort_where_sql VARCHAR, cohort_params VARCHAR, base_row_count INT,"
                    + " source_watermark VARCHAR, load_batches VARCHAR, algorithm_versions VARCHAR, app_version VARCHAR,"
                    + " git_commit VARCHAR, dictionary_version VARCHAR, content_hash VARCHAR, hash_columns VARCHAR,"
                    + " hash_algorithm VARCHAR, build_timezone VARCHAR, build_time TIMESTAMP, build_by VARCHAR,"
                    + " evidence_status VARCHAR, missing_evidence VARCHAR, evidence_note VARCHAR, del_flag CHAR,"
                    + " create_by VARCHAR, create_time TIMESTAMP, snapshot_batch VARCHAR)");
            st.execute(Files.readString(Path.of("deploy/sql/mysql/053_baseline_snapshot.sql"))
                    .replace("zing_ccr_db_prod.", "public."));
            var filter = CohortFilter.empty();
            var keys = List.of("age");
            var live = tables.build(filter, "gender", "B01", keys);
            assertEquals(3, live.get("total"), live::toString);
            assertEquals(1, live.get("columnCount"));
            assertEquals(3, ((List<?>) live.get("groupValues")).size());
            String fingerprint = (String) live.get("resultFingerprint");
            assertNotNull(fingerprint);
            var freeze = new DatasetBuilderService.FreezeRequest(keys, "gender", fingerprint, "test");
            var one = builder.build("A", null, filter, "", "B01", freeze);
            assertEquals(4, one.get("columnCount"), one::toString);
            String code = (String) one.get("datasetCode");
            assertEquals(List.of("stay_id_key", "subject_id", "c_age", "c_gender"),
                    builder.preview(code, 1).get("columns"));
            st.execute("UPDATE dim_patient SET birth_year=1990 WHERE id=1");
            var mismatch = builder.build("B", null, filter, "", "B01", freeze);
            assertTrue(mismatch.containsKey("error"));
            var two = builder.build("C", null, filter, "", "B01",
                    new DatasetBuilderService.FreezeRequest(keys, "gender", null, "test"));
            assertNotEquals(code, two.get("datasetCode"));
            checkProjectVariables(c, tables, builder, new ExportService(registry, props, new ManifestService(registry, props)));
            st.execute("DROP TABLE dim_patient");
            st.execute("DROP TABLE dim_stay");
            Map<String, Object> frozen = builder.frozenBaseline(code);
            assertEquals(fingerprint, frozen.get("resultFingerprint"), frozen::toString);
            String other = (String) two.get("datasetCode");
            var newer = builder.frozenBaseline(other);
            assertNotNull(newer.get("resultFingerprint"), newer::toString);
            assertNotEquals(fingerprint, newer.get("resultFingerprint"));
            st.execute("UPDATE research_baseline_snapshot SET result_json='{}' WHERE dataset_code='" + other + "'");
            assertTrue(builder.frozenBaseline(other).containsKey("error"));
            st.execute("UPDATE " + one.get("tableName") + " SET c_age=0 WHERE stay_id_key=1");
            assertTrue(builder.frozenBaseline(code).containsKey("error"));
        }
    }

    private void checkEventRules(java.sql.Statement st, DatasetBuilderService builder, CohortFilter patient) throws Exception {
        st.execute("ALTER TABLE dim_stay ADD src_stay_id VARCHAR");
        st.execute("UPDATE dim_stay SET src_stay_id=CONCAT('S',id)");
        String common = "(id INT, src_record_id VARCHAR, src_patient_id VARCHAR, load_batch VARCHAR,"
                + " del_flag CHAR, src_del_flag CHAR, ";
        st.execute("CREATE TABLE stg_measure_module_item_record" + common + "item_time TIMESTAMP,item_code VARCHAR)");
        st.execute("CREATE TABLE stg_tube_record" + common + "record_time TIMESTAMP)");
        st.execute("INSERT INTO stg_measure_module_item_record VALUES"
                + "(1,'r','S1','01','0','0','2026-01-01','M'),(2,'r','S1','02','0','1','2026-01-01','M'),"
                + "(3,'s','S5','02','0','0','2026-01-01','M'),(4,'t','S1','02','0','0','2026-01-01','M')");
        st.execute("INSERT INTO stg_tube_record VALUES"
                + "(1,'a','S1','01','0','0','2026-01-01'),(2,'a','S1','02','0','2','2026-01-01'),"
                + "(3,'b','S1','02','0','0','2026-01-02'),(4,'c','S1','02','0','1','2026-01-01')");
        var count = Map.of("aggregation","COUNT","hours",6);
        var rules = List.of(Map.of("module","measure","code","*","analysis",count),
                Map.of("module","tube","code","observations","analysis",count),
                Map.of("module","tube","code","removed","analysis",Map.of("aggregation","USED","hours",6)));
        var result = builder.previewWide(patient, "P", "B01", List.of(), rules);
        var rows = new ObjectMapper().valueToTree(result).path("rows");
        assertEquals(2, rows.size(), result::toString);
        for (int i = 2; i < 5; i++) {
            assertEquals(1, rows.at("/0/" + i).asInt());
            assertEquals(0, rows.at("/1/" + i).asInt(-1));
        }
    }

    private void checkProjectVariables(java.sql.Connection c, Table1Service tables,
                                       DatasetBuilderService builder, ExportService exporter) throws Exception {
        var mapper = new ObjectMapper();
        var api = new Table1Controller(tables, null);
        String evidence = """
                {"selected":[
                  {"module":"lab","code":"L","analysis":{"aggregation":"MAX","hours":6,"unit":"mg/L"}},
                  {"module":"observe","code":"O","analysis":{"aggregation":"AVG","hours":24,"unit":"U"}},
                  {"module":"drug","code":"D","analysis":{"aggregation":"COUNT","hours":0}},
                  {"module":"lab","code":"legacy"}
                ]}
                """;
        try (var st = c.createStatement()) {
            st.execute("ALTER TABLE dim_stay ADD encounter_id INT DEFAULT 10");
            st.execute("ALTER TABLE dim_stay ADD out_depart_time TIMESTAMP");
            st.execute("UPDATE dim_stay SET out_depart_time='2026-01-01 07:00' WHERE id=1");
            st.execute("ALTER TABLE dim_item ADD id INT");
            st.execute("ALTER TABLE dim_item ADD is_number CHAR");
            st.execute("INSERT INTO dim_item(id,source_module,item_code,item_name,item_unit,del_flag) VALUES"
                    + "(31,'lab','L','检验','mg/L','0'),(32,'observe','O','观察','U','0'),(33,'drug','D','执行',NULL,'0')");
            st.execute("CREATE TABLE research_variable_def(id INT,module VARCHAR,var_code VARCHAR,display_name VARCHAR,"
                    + " enabled CHAR,del_flag CHAR)");
            st.execute("CREATE TABLE research_project(project_code VARCHAR,cohort_filter VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO research_project VALUES('P','{\"ageMin\":18}','0')");
            st.execute("CREATE TABLE research_project_step(project_code VARCHAR,step_key VARCHAR,evidence_json VARCHAR,"
                    + " done_time TIMESTAMP,del_flag CHAR)");
            try (var ps = c.prepareStatement("INSERT INTO research_project_step VALUES('P','vars',?,CURRENT_TIMESTAMP,'0')")) {
                ps.setString(1, evidence);
                ps.executeUpdate();
            }
            st.execute("CREATE TABLE fact_lab(patient_id INT,encounter_id INT,item_id INT,check_time TIMESTAMP,"
                    + " item_value DECIMAL,item_unit VARCHAR,parse_status VARCHAR,comparator VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_lab VALUES"
                    + "(1,10,31,'2026-01-01 06:00:00',7,'mg/L','numeric',NULL,'0'),"
                    + "(1,10,31,'2026-01-01 06:00:01',8,'mg/L','numeric',NULL,'0'),"
                    + "(1,10,31,'2025-12-31 23:59:59',9,'mg/L','numeric',NULL,'0'),"
                    + "(1,10,31,'2026-01-01 01:00',10,'g/L','numeric',NULL,'0'),"
                    + "(1,10,31,'2026-01-01 02:00',11,'mg/L','below_limit','<','0'),"
                    + "(2,10,31,'2026-01-01 03:00',12,'mg/L','numeric',NULL,'0'),"
                    + "(1,11,31,'2026-01-01 04:00',13,'mg/L','numeric',NULL,'0')");
            st.execute("CREATE TABLE fact_observation(patient_id INT,encounter_id INT,stay_id INT,item_id INT,"
                    + " item_time TIMESTAMP,item_value DECIMAL,item_unit VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_observation VALUES"
                    + "(1,10,1,32,'2026-01-01 00:00:00',2,'U','0'),(1,10,1,32,'2026-01-01 07:00:00',4,'U','0'),"
                    + "(1,10,1,32,'2026-01-01 07:00:01',99,'U','0'),(1,10,2,32,'2026-01-01 01:00',99,'U','0')");
            st.execute("CREATE TABLE fact_medication(patient_id INT,encounter_id INT,stay_id INT,drug_code VARCHAR,"
                    + " execute_time TIMESTAMP,del_flag CHAR)");
            st.execute("INSERT INTO fact_medication VALUES(1,10,1,'D','2026-01-01 03:00','0'),"
                    + "(1,10,1,'D2','2026-01-01 04:00','0'),(1,10,1,'D','2026-01-01 04:00','1')");
            var options = mapper.valueToTree(api.variables("P")).at("/groups/0/variables");
            assertEquals(3, options.size());
            List<String> keys = new java.util.ArrayList<>();
            options.forEach(v -> keys.add(v.get("key").asText()));
            var filter = CohortFilterParser.parse("{\"ageMin\":18}");
            var live = tables.build(filter, null, "B01", keys, "P");
            assertEquals(2, live.get("total"), live::toString);
            var rows = mapper.valueToTree(live).get("rows");
            assertEquals(7, rows.at("/0/overall/mean").asDouble());
            assertEquals(1, rows.at("/0/overall/missing").asInt());
            assertEquals(3, rows.at("/1/overall/mean").asDouble());
            assertEquals(0.5, rows.at("/2/overall/mean").asDouble());
            assertTrue(tables.build(filter, null, "B01", keys, "OTHER").containsKey("error"));
            var freeze = new DatasetBuilderService.FreezeRequest(keys, "", (String) live.get("resultFingerprint"), "test");
            var version = builder.build("动态", "P", filter, "", "B01", freeze);
            assertEquals(5, version.get("columnCount"), version::toString);
            st.execute("INSERT INTO dim_stay(id,patient_id,in_depart_time,del_flag,encounter_id) VALUES"
                    + "(5,1,'2026-01-01','0',11),(6,1,'2026-03-01','0',12),(7,NULL,'2026-03-02','0',13),"
                    + "(8,1,NULL,'0',14)");
            var patient = CohortFilterParser.parse("""
                    {"analysisUnit":"patient","indexCase":"first_eligible","ageMin":18}
                    """);
            var selected = mapper.readTree(evidence).get("selected");
            List<Object> outputs = new java.util.ArrayList<>();
            for (int i = 0; i < 3; i++) outputs.add(selected.get(i));
            outputs.add(Map.of("module","lab","code","L","analysis", Map.of("aggregation","COUNT","hours",6)));
            var later = CohortFilterParser.parse("""
                    {"analysisUnit":"patient","indexCase":"first_eligible","labs":[{"itemCode":"L","withinHours":6,"min":8}]}
                    """);
            var eligible = mapper.valueToTree(builder.previewWide(later, "P", "B01", List.of("age"), outputs));
            assertEquals(1, eligible.get("rows").size(), eligible::toString);
            assertEquals(5, eligible.at("/rows/0/0").asInt());
            assertEquals(13, eligible.at("/rows/0/3").asDouble());
            var preview = builder.previewWide(patient, "P", "B01", List.of("age"), outputs);
            var detail = mapper.valueToTree(preview).get("rows");
            assertNotNull(detail, preview::toString);
            assertEquals(2, detail.size());
            assertEquals(1, detail.at("/0/0").asInt());
            assertEquals(7, detail.at("/0/3").asDouble());
            assertEquals(3, detail.at("/0/4").asDouble());
            assertEquals(1, detail.at("/0/5").asInt());
            assertEquals(3, detail.at("/0/6").asInt());
            var request = new DatasetBuilderService.FreezeRequest(List.of("age"), "", null, "test", outputs,
                    (String) preview.get("previewKey"));
            assertTrue(builder.build("变化后", "P", filter, "", "B01", request).containsKey("error"));
            var wide = builder.build("患者明细", "P", patient, "", "B01", request);
            assertEquals(2L, wide.get("rowCount"), wide::toString);
            String wideCode = (String) wide.get("datasetCode");
            var prepared = exporter.prepare(wideCode, "test", "test");
            var csv = new java.io.ByteArrayOutputStream();
            assertEquals(2, exporter.writeCsv(c, prepared.tableName(), prepared.columns(), csv, wideCode));
            assertTrue(csv.toString(java.nio.charset.StandardCharsets.UTF_8).contains("检验 · 入科 6h 内最大值"));
            var excel = new java.io.ByteArrayOutputStream();
            assertEquals(2, exporter.writeXlsx(c, prepared.tableName(), prepared.columns(), excel, wideCode));
            assertTrue(excel.size() > 100);
            st.execute("CREATE TABLE fact_diagnosis(patient_id INT,encounter_id INT,diag_name VARCHAR,del_flag CHAR,is_primary_final CHAR)");
            st.execute("INSERT INTO fact_diagnosis VALUES(1,10,'模拟诊断','0','1'),(1,10,'模拟诊断','0','0')");
            st.execute("ALTER TABLE fact_medication ADD drug_dose DECIMAL");
            st.execute("ALTER TABLE fact_medication ADD drug_dose_unit VARCHAR");
            st.execute("UPDATE fact_medication SET drug_dose=2,drug_dose_unit='mg'");
            st.execute("INSERT INTO fact_observation VALUES(1,10,1,32,'2026-01-01 01:00',6,'U','0'),"
                    + "(1,10,1,32,'2026-01-01 02:00',14,'U','0'),(2,10,2,32,'2026-01-03 00:00',55,'U','0')");
            var studyRules = mapper.readTree("""
                    [{"module":"observe","code":"O","analysis":{"aggregation":"MEDIAN","hours":0,"days":[1],"unit":"U"}},
                     {"module":"drug","code":"D","analysis":{"aggregation":"USED","hours":0,"days":[1],"unit":"mg","min":1,"max":2}},
                     {"module":"observe","code":"O","analysis":{"aggregation":"AVG","hours":0,"days":[2],"unit":"U"}}]
                    """);
            var extra = List.of(studyRules.get(0), studyRules.get(1), studyRules.get(2));
            var scope = com.ccr.web.stats.WideScope.parse(Map.of("includeTime",true,"diagnosis",true), false);
            var daily = builder.previewWide(patient, "P", "B01", List.of("age"), extra, scope, 1, 10);
            var dailyJson = mapper.valueToTree(daily);
            assertEquals(5, dailyJson.at("/rows/0/5").asDouble(), daily::toString);
            assertEquals(1, dailyJson.at("/rows/0/6").asInt());
            assertTrue(dailyJson.at("/rows/1/5").isNull());
            assertEquals(55, dailyJson.at("/rows/1/7").asDouble());
            assertEquals("模拟诊断", dailyJson.at("/rows/0/3").asText());
            var subset = new com.ccr.web.stats.WideScope(null, true, true, List.of(1L));
            String previewKey = (String) daily.get("previewKey");
            var matches = builder.queryWide(patient, "P", "B01", List.of("age"), extra, scope,
                    1, 10, "模拟", null, previewKey);
            assertEquals(1, mapper.valueToTree(matches).path("rows").size(), matches::toString);
            var spec = Map.of("group", "", "metric", dailyJson.at("/fields/2/key").asText(), "method", "MEDIAN");
            var chart = builder.queryWide(patient, "P", "B01", List.of("age"), extra, scope, 1, 10, "", spec, previewKey);
            assertEquals(2, chart.get("total"), chart::toString);
            assertEquals(1, chart.get("missing"));
            assertEquals(5, mapper.valueToTree(chart).at("/points/0/value").asDouble());
            assertEquals(1, builder.queryWide(patient, "P", "B01", List.of("age"), extra, subset,
                    1, 10, "", spec, previewKey).get("total"));
            assertTrue(builder.queryWide(patient, "P", "B01", List.of("age"), extra, scope,
                    1, 10, "", spec, "stale").containsKey("error"));
            checkEventRules(st, builder, patient);
            var partial = builder.build("分日取数", "P", patient, "", "B01", new DatasetBuilderService.FreezeRequest(
                    List.of("age"), "", null, "test", extra, (String) daily.get("previewKey"), subset));
            assertEquals(1L, partial.get("rowCount"), partial::toString);
            String partialCode = (String) partial.get("datasetCode");
            var codes = List.of(wideCode, partialCode);
            for (boolean split : List.of(false, true)) {
                var book = exporter.prepareWorkbook(codes, split, "test", "test");
                var output = new java.io.ByteArrayOutputStream();
                assertEquals(Map.of(wideCode, 2L, partialCode, 1L), exporter.writeWorkbook(book, output));
                assertEquals(split ? 5 : 2, book.tabs().size());
                String destination = System.getProperty("ccr.example.output");
                if (destination != null) {
                    Files.write(Files.createDirectories(Path.of(destination)).resolve(
                            split ? "模拟数据-按项目分表.xlsx" : "模拟数据-按数据集合并.xlsx"), output.toByteArray());
                }
                try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(output.toByteArray()))) {
                    int sheets = 0;
                    for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                        byte[] bytes = zip.readAllBytes();
                        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                                .parse(new java.io.ByteArrayInputStream(bytes));
                        if (entry.getName().startsWith("xl/worksheets/")) {
                            if (sheets++ < book.tabs().size()) {
                                String xml = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                                assertTrue(xml.contains("mergeCell ref=") && xml.contains("患者研究编号"));
                            }
                        }
                    }
                    assertEquals(book.tabs().size() + 1, sheets);
                }
            }
            st.execute("UPDATE dim_item SET item_unit='g/L' WHERE id=31");
            assertTrue(tables.build(filter, null, "B01", keys, "P").containsKey("error"));
            assertTrue(api.variables("P").containsKey("projectWarning"));
            var frozen = builder.frozenBaseline((String) version.get("datasetCode"));
            assertEquals(live.get("resultFingerprint"), frozen.get("resultFingerprint"));
        }
    }
}
