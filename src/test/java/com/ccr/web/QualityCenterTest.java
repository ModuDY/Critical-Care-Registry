package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.derived.SofaItemCodes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QualityCenterTest {
    private final JdbcDataSource source = new JdbcDataSource();
    private final ObjectMapper json = new ObjectMapper();
    private final ResearchQueryService query;

    QualityCenterTest() {
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        DataSourceRegistry registry = mock(DataSourceRegistry.class);
        when(registry.getResearch()).thenReturn(source);
        var props = new DataSourceProperties();
        props.getResearch().getSchemas().setCore("PUBLIC");
        props.getResearch().getSchemas().setStg("TASKS");
        query = new ResearchQueryService(registry, props);
    }

    @Test
    void classifiesOnlySchedulerEvidenceInTheSameBatchAndRedactsOtherMessages() throws Exception {
        try (var c = source.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE SCHEMA TASKS");
            st.execute("CREATE TABLE TASKS.job_etl_task(id INT,task_code VARCHAR,load_batch VARCHAR,run_status VARCHAR,"
                    + "end_time TIMESTAMP,last_error VARCHAR,del_flag CHAR)");
            st.execute("""
                    INSERT INTO TASKS.job_etl_task VALUES
                    (1,'etl_core_dims','z-old','success','2026-01-01 08:20:00',NULL,'0'),
                    (2,'etl_stg_observe_module_item_record','B','failed',NULL,
                    '对账未通过（etl_stg_observe_module_item_record/B）：有 2 行去向不明：SECRET（源 140 / 入仓 135 / 过滤 1 / 隔离 2）','0'),
                    (3,'etl_core_dims','B','failed',NULL,
                    '前置通道未成功，跳过执行（批次 B）：etl_stg_observe_module_item_record（失败）、etl_secret（SECRET）','0'),
                    (4,'etl_fact_lab','B','failed',NULL,'前置通道未成功，跳过执行（批次 A）：SECRET','0'),
                    (5,'etl_fact_score','B','failed',NULL,'SECRET','0'),
                    (6,'etl_fact_bloodgas','B','ready',NULL,'SECRET','0'),
                    (7,'etl_core_dims','deleted','success','2026-01-02 09:50:00',NULL,'1')
                    """);
            JsonNode result = json.valueToTree(query.qualityPipeline());
            assertEquals("B", result.at("/batches/0/batch").asText());
            JsonNode tasks = result.at("/batches/0/tasks");
            assertEquals("blocked", tasks.at("/etl_core_dims/status").asText());
            assertTrue(tasks.at("/etl_core_dims/detail").asText().contains("观测"));
            assertEquals("未解释差额 2 行", tasks.at("/etl_stg_observe_module_item_record/detail").asText());
            assertEquals("源有效 140 · 入仓 135 · 过滤 1 · 隔离 2",
                    tasks.at("/etl_stg_observe_module_item_record/counts").asText());
            assertEquals("failed", tasks.at("/etl_fact_lab/status").asText());
            assertEquals("failed", tasks.at("/etl_fact_score/status").asText());
            assertEquals("ready", tasks.at("/etl_fact_bloodgas/status").asText());
            assertEquals("2026-01-01 08:20:00", result.at("/lastSuccess/etl_core_dims").asText());
            assertFalse(result.toString().contains("SECRET"));
            assertFalse(result.toString().contains("etl_secret"));
            assertEquals(6, result.get("sources").size());
        }
    }

    @Test
    void repeatedStaysAndZerosAreDistinctFromMismatchAndMissingSnapshots() throws Exception {
        try (var c = source.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TABLE dim_stay(id INT,patient_id INT,encounter_id INT,del_flag CHAR)");
            st.execute("INSERT INTO dim_stay VALUES(1,1,2,'0'),(2,1,2,'0'),(3,9,3,'0'),(4,9,2,'1')");
            st.execute("CREATE TABLE dim_encounter(id INT,patient_id INT,del_flag CHAR)");
            st.execute("INSERT INTO dim_encounter VALUES(2,1,'0'),(3,2,'0')");
            st.execute("CREATE TABLE fact_score(stay_id INT,patient_id INT,parse_status VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_score VALUES(1,1,'coded','0'),(2,1,NULL,'0'),(3,9,'empty','1')");
            st.execute("CREATE TABLE fact_lab(encounter_id INT,patient_id INT,item_value INT,del_flag CHAR)");
            st.execute("CREATE TABLE fact_diagnosis(encounter_id INT,patient_id INT,del_flag CHAR)");
            st.execute("INSERT INTO fact_diagnosis VALUES(2,1,'0'),(3,1,'0')");
            st.execute("CREATE TABLE dim_item(id INT,item_code VARCHAR,source_module VARCHAR,io_type CHAR,del_flag CHAR)");
            st.execute("INSERT INTO dim_item VALUES(1,'" + SofaItemCodes.PAO2 + "','abs',NULL,'0'),"
                    + "(2,'" + SofaItemCodes.FIO2_BLOODGAS + "','abs',NULL,'0')");
            st.execute("CREATE TABLE fact_bloodgas(stay_id INT,patient_id INT,item_time INT,item_id INT,item_value INT,del_flag CHAR)");
            st.execute("INSERT INTO fact_bloodgas VALUES(1,1,10,1,20,'0'),(1,1,10,2,15,'0'),"
                    + "(1,1,11,1,30,'0'),(1,1,11,2,NULL,'0'),(1,1,11,2,15,'1')");
            for (String table : com.ccr.web.cohort.DerivedSnapshot.keyToTable().values()) {
                st.execute("CREATE TABLE " + table + "(stay_id INT, load_batch VARCHAR,create_time TIMESTAMP,"
                        + "missing_item_count INT,temp_value INT,map_value INT,hr_value INT,rr_value INT,del_flag CHAR)");
                st.execute("INSERT INTO " + table + " VALUES(1,'older','2026-01-01',0,1,1,1,1,'0'),"
                        + "(1,'new','2026-01-02',2,1,1,1,NULL,'0'),(2,'new','2026-01-02',0,1,1,1,1,'1')");
            }
            JsonNode result = json.valueToTree(query.quality());
            assertFalse(result.get("degraded").asBoolean(), result.toString());
            assertEquals("new", result.get("derivedBatch").asText());
            assertCounts(result, "停留与住院关联", 2, 1);
            assertCounts(result, "评分解析成功率", 1, 1);
            assertCounts(result, "检验数值解析率", 0, 0);
            assertCounts(result, "PaO2/FiO2 配对率", 1, 1);
            assertCounts(result, "SOFA 完整性", 0, 1);
            assertCounts(result, "APACHE II 体征完整度", 0, 1);
            st.execute("UPDATE derived_fluid SET del_flag='1'");
            JsonNode missing = json.valueToTree(query.quality());
            assertFalse(missing.has("derivedBatch"));
            assertTrue(missing.get("degraded").asBoolean());
            assertFalse(rule(missing, "SOFA 完整性").has("passed"));
            assertTrue(rule(missing, "APACHE II 体征完整度").has("note"));
            JsonNode coverage = json.valueToTree(query.sourceCoverage(true));
            assertTrue(coverage.at("/rows/3/note").isTextual());
            assertEquals(1, coverage.at("/rows/4/covered").asInt());
            assertEquals(2, coverage.at("/rows/4/total").asInt());
            assertEquals(2, coverage.at("/rows/5/covered").asInt());
            assertEquals(3, coverage.at("/rows/5/total").asInt());
        }
    }

    @Test
    void labSampleSeparatesLateLinksFromAlreadyLoadedAmbiguousAndDeletedRows() throws Exception {
        try (var c = source.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE SCHEMA TASKS");
            st.execute("CREATE TABLE TASKS.job_etl_task(task_code VARCHAR,load_batch VARCHAR,run_status VARCHAR,"
                    + "end_time TIMESTAMP,del_flag CHAR)");
            st.execute("INSERT INTO TASKS.job_etl_task VALUES('etl_fact_lab','20260101','success','2026-01-02','0')");
            st.execute("CREATE TABLE TASKS.stg_patient_info_lis_item(id INT,load_batch VARCHAR,src_record_id VARCHAR,"
                    + "in_hospital_serial_no VARCHAR,lis_item_code VARCHAR,check_time INT,src_del_flag CHAR,"
                    + "lis_item_unit VARCHAR,lis_item_result VARCHAR)");
            st.execute("""
                    INSERT INTO TASKS.stg_patient_info_lis_item VALUES
                    (1,'20260101@s0','A','PRIVATE','L',10,'0',NULL,'12'),
                    (2,'20260101@s0','B','PRIVATE','L',11,'0',NULL,'12'),
                    (3,'20260101@s1','C','MULTIPLE','L',10,'0',NULL,'12'),
                    (4,'20260101@s1','D','PRIVATE','L',10,'1',NULL,'12'),
                    (5,'20260101@s2@s0','E','PRIVATE','X',10,'0',NULL,'12')
                    """);
            st.execute("CREATE TABLE map_encounter(patient_id INT,in_hospital_serial_no VARCHAR,match_status VARCHAR,"
                    + "del_flag CHAR,create_time TIMESTAMP)");
            st.execute("INSERT INTO map_encounter VALUES(1,'PRIVATE','matched','0','2026-01-03'),"
                    + "(2,'MULTIPLE','matched','0','2026-01-03'),(3,'MULTIPLE','matched','0','2026-01-03')");
            st.execute("CREATE TABLE dim_encounter(id INT,patient_id INT,in_hospital_serial_no VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO dim_encounter VALUES(11,1,'PRIVATE','0'),(12,2,'MULTIPLE','0'),(13,3,'MULTIPLE','0')");
            st.execute("CREATE TABLE dim_item(id INT,item_code VARCHAR,source_module VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO dim_item VALUES(10,'L','lab','0'),(11,'X','lab','1')");
            st.execute("CREATE TABLE fact_lab(encounter_id INT,patient_id INT,item_id INT,check_time INT,"
                    + "src_record_id VARCHAR,source_type VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_lab VALUES(11,1,10,10,'A','lis','0'),(11,2,10,11,'B','lis','0')");
            st.execute("ALTER TABLE TASKS.stg_patient_info_lis_item ADD del_flag CHAR DEFAULT '0'");
            var result = query.labCoverageReview();
            assertEquals(5L, result.get("sampled"), result.toString());
            assertEquals(3, result.get("groups"));
            assertEquals(2L, result.get("candidates"));
            assertEquals(1L, result.get("matched"));
            assertEquals(1L, result.get("lateUnmatched"));
            assertEquals(2L, result.get("conflicts"));
            assertEquals(0L, result.get("gaps"));
            assertEquals(1L, result.get("unlinked"));
            assertEquals(1L, result.get("excluded"));
            assertFalse(result.toString().contains("PRIVATE"));
            st.execute("UPDATE TASKS.job_etl_task SET run_status='failed'");
            assertFalse(query.labCoverageReview().containsKey("lateUnmatched"));
            st.execute("INSERT INTO TASKS.stg_patient_info_lis_item SELECT X,'20260102','K','PRIVATE','L',"
                    + "10,'0',NULL,'12','0' FROM SYSTEM_RANGE(6,506)");
            assertEquals(500L, query.labCoverageReview().get("sampled"));
        }
    }

    @Test
    void historyPreviewSeparatesBatchFailuresDuplicatesAndLateStayLinks() throws Exception {
        try (var c = source.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE SCHEMA TASKS");
            st.execute("CREATE TABLE TASKS.job_etl_task(task_code VARCHAR,load_batch VARCHAR,run_status VARCHAR,"
                    + "end_time TIMESTAMP,del_flag CHAR)");
            st.execute("""
                    INSERT INTO TASKS.job_etl_task VALUES
                    ('etl_fact_observation','B1','success','2026-01-02','0'),
                    ('etl_fact_observation','B2','failed','2026-01-02','0'),
                    ('etl_fact_medication','B1','success','2026-01-02','0')
                    """);
            st.execute("CREATE TABLE dim_stay(id INT,patient_id INT,encounter_id INT,src_stay_id VARCHAR,"
                    + "in_depart_time INT,out_depart_time INT,create_time TIMESTAMP,del_flag CHAR)");
            st.execute("""
                    INSERT INTO dim_stay VALUES
                    (21,1,11,'101',10,20,'2026-01-03','0'),
                    (22,1,11,'102',10,NULL,NULL,'0'),
                    (23,3,13,'103',10,30,'2026-01-01','0'),
                    (24,3,13,'103',20,40,'2026-01-01','0')
                    """);
            st.execute("CREATE TABLE dim_item(id INT,item_code VARCHAR,source_module VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO dim_item VALUES(41,'O','observe','0')");
            st.execute("CREATE TABLE TASKS.stg_observe_module_item_record(id INT,load_batch VARCHAR,src_record_id VARCHAR,"
                    + "src_patient_id VARCHAR,item_time INT,src_del_flag CHAR DEFAULT '0',del_flag CHAR DEFAULT '0',"
                    + "is_auto CHAR DEFAULT '1',item_code VARCHAR DEFAULT 'O',item_unit VARCHAR,item_value VARCHAR DEFAULT 'value',"
                    + "item_json_value VARCHAR)");
            st.execute("""
                    INSERT INTO TASKS.stg_observe_module_item_record(id,load_batch,src_record_id,src_patient_id,item_time) VALUES
                    (1,'B1','A','101',10),(2,'B1','B','101',20),(3,'B1','C','101',21),(4,'B1','D','102',30),
                    (5,'B1','repeat','101',18),(6,'B2','repeat','101',18),(7,'B2','new','101',12),
                    (8,'B1','overlap','103',25),(9,'B1','wrong','101',11),(10,'B1','found','101',19),
                    (11,'B1','invalid','UUID',19)
                    """);
            st.execute("CREATE TABLE fact_observation(stay_id INT,patient_id INT,encounter_id INT,item_id INT,"
                    + "item_time INT,src_record_id VARCHAR,source_type VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_observation VALUES(21,99,11,41,11,'wrong','device','0'),"
                    + "(21,1,11,41,19,'found','device','0')");
            var result = query.historyGaps("observe", "earliest");
            assertEquals(11L, result.get("sampled"), result.toString());
            assertEquals(3L, result.get("gaps"));
            assertEquals(2L, result.get("affected"));
            assertEquals(2L, result.get("late"));
            assertEquals(1L, result.get("undated"));
            assertEquals(2L, result.get("repeated"));
            assertEquals(2L, result.get("conflicts"));
            assertEquals(1L, result.get("matched"));
            assertEquals(1L, result.get("pending"));
            assertEquals(1L, result.get("unlinked"));
            assertEquals(1L, result.get("excluded"));
            assertFalse(result.containsKey("batch"));
            assertFalse(result.toString().contains("UUID"));

            st.execute("CREATE TABLE TASKS.stg_advice_execute(id INT,load_batch VARCHAR,src_record_id VARCHAR,"
                    + "src_patient_id VARCHAR,start_time INT,drug_speed_unit VARCHAR,src_del_flag CHAR,del_flag CHAR)");
            st.execute("""
                    INSERT INTO TASKS.stg_advice_execute VALUES
                    (1,'B1','a','101',11,NULL,'0','0'),(2,'B1','b','999',12,NULL,'0','0'),
                    (3,'B1','c','101',13,NULL,'0','0'),(4,'B0','c','101',14,NULL,'0','0'),
                    (5,'B1','d','101',11,NULL,'0','0'),(6,'B1','e','101',NULL,NULL,'0','0')
                    """);
            st.execute("CREATE TABLE TASKS.stg_advice_execute_drug(id INT,load_batch VARCHAR DEFAULT 'B1',src_record_id VARCHAR,"
                    + "src_execute_id VARCHAR,src_patient_id VARCHAR DEFAULT '101',drug_code VARCHAR DEFAULT 'test',"
                    + "drug_name VARCHAR,drug_dose VARCHAR,drug_dose_unit VARCHAR,src_del_flag CHAR DEFAULT '0',del_flag CHAR DEFAULT '0')");
            st.execute("INSERT INTO TASKS.stg_advice_execute_drug(id,src_record_id,src_execute_id) VALUES "
                    + "(1,'A','a'),(2,'B','b'),(3,'C','c'),(4,'D','d'),(5,'E','e'),(6,'F','missing')");
            st.execute("CREATE TABLE fact_medication(stay_id INT,patient_id INT,encounter_id INT,execute_id VARCHAR,"
                    + "execute_time INT,src_record_id VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_medication VALUES(21,1,11,'d',11,'D','0')");
            var medication = query.historyGaps("drug", "recent");
            assertEquals(6L, medication.get("sampled"), medication.toString());
            assertEquals(1L, medication.get("gaps"));
            assertEquals(1L, medication.get("late"));
            assertEquals(1L, medication.get("matched"));
            assertEquals(2L, medication.get("unlinked"));
            assertEquals(2L, medication.get("conflicts"));
            st.execute("INSERT INTO TASKS.stg_advice_execute_drug(id,src_record_id,src_execute_id) "
                    + "SELECT X,'R'||X,'missing' FROM SYSTEM_RANGE(7,506)");
            assertEquals(500L, query.historyGaps("drug","recent").get("unlinked"));
            assertEquals(1L, query.historyGaps("drug","earliest").get("gaps"));
            assertThrows(IllegalArgumentException.class, () -> query.historyGaps("other", "recent"));
            assertThrows(IllegalArgumentException.class, () -> query.historyGaps("drug", "other"));
        }
    }

    private static JsonNode rule(JsonNode data, String name) {
        for (JsonNode row : data.get("rules")) {
            if (name.equals(row.get("name").asText())) return row;
        }
        throw new AssertionError(name);
    }

    private static void assertCounts(JsonNode data, String name, int passed, int failed) {
        JsonNode rule = rule(data, name);
        assertEquals(passed, rule.get("passed").asInt());
        assertEquals(failed, rule.get("failed").asInt());
    }
}
