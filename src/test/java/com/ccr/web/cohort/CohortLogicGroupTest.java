package com.ccr.web.cohort;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.ResearchQueryService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CohortLogicGroupTest {
    @Test
    void alternativeBranchesKeepTheirRangesAndOuterExclusions() throws Exception {
        var filter = CohortFilterParser.parse("""
                {"excludedDiagnosisKeywords":["排除"],"logicGroup":{"mode":"ANY","rules":[
                   {"ageMin":18,"ageMax":30},
                   {"logicGroup":{"mode":"ALL","rules":[{"diagnosisKeywords":["甲"]},{"drugKeyword":"用药"}]}}
                ]}}
                """);
        assertFalse(filter.isEmpty());
        assertEquals(filter.logicGroup(), filter.withKeyword("test").logicGroup());
        assertEquals(2, CohortFilterSql.compileSteps(filter,"PUBLIC",false).size());
        var where = CohortFilterSql.compile(filter, "PUBLIC", false);
        assertEquals(List.of("%排除%", 18, 30, "%甲%", "%用药%"), where.params());
        try (var c = DriverManager.getConnection("jdbc:h2:mem:groups;MODE=MySQL"); var st = c.createStatement()) {
            st.execute("CREATE TABLE dim_stay(id INT, encounter_id INT,in_depart_time DATE,birth_year INT)");
            st.execute("INSERT INTO dim_stay VALUES (1,1,'2026-01-01',2000),(2,2,'2026-01-01',2012),"
                    + "(3,3,'2026-01-01',1960),(4,4,'2026-01-01',1960),(5,5,'2026-01-01',2000)");
            st.execute("CREATE TABLE fact_diagnosis(encounter_id INT,diag_name VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_diagnosis VALUES (3,'甲','0'),(4,'甲','0'),(5,'排除','0')");
            st.execute("CREATE TABLE fact_medication(stay_id INT,drug_name VARCHAR,del_flag CHAR)");
            st.execute("INSERT INTO fact_medication VALUES (3,'用药A','0'),(4,'用药B','1')");
            try (var ps = c.prepareStatement("SELECT s.id FROM dim_stay s JOIN dim_stay p ON s.id=p.id WHERE "
                    + where.whereClause() + " ORDER BY s.id")) {
                for (int i = 0; i < where.params().size(); i++) ps.setObject(i+1, where.params().get(i));
                try (var rs = ps.executeQuery()) {
                    List<Integer> rows = new ArrayList<>();
                    while (rs.next()) rows.add(rs.getInt(1));
                    assertEquals(List.of(1, 3), rows);
                }
            }
        }
    }

    @Test
    void nestedItemsReplayInFirstEligibleAndRejectInvalidGroups() {
        String rule = """
                {"logicGroup":{"mode":"ALL","rules":[{"labs":[{"itemCode":"L","withinHours":6,"min":1}]}]}}
                """.trim();
        var filter = CohortFilterParser.parse("{\"analysisUnit\":\"patient\",\"indexCase\":\"first_eligible\"," + rule.substring(1));
        var where = CohortFilterSql.compile(filter, "R", false);
        assertTrue(where.whereClause().contains("DATEADD(HOUR, ?, s2.in_depart_time)"));
        assertTrue(where.whereClause().contains("v.check_time <= s.out_depart_time"));
        assertTrue(where.whereClause().contains("v.comparator IS NULL"));
        assertEquals(List.of("lab", "L", 6, 1.0, "lab", "L", 6, 1.0), where.params());
        for (String bad : List.of("{}", "{\"ageMin\":2,\"drugKeyword\":\"甲乙\"}", "{\"sortDesc\":false}",
                "{\"genders\":[]}", "{\"ageMin\":20,\"ageMax\":10}", "{\"logicGroup\":null}")) {
            assertThrows(CohortFilterParser.InvalidFilterException.class, () -> CohortFilterParser.parse(group(bad)));
        }
        assertThrows(CohortFilterParser.InvalidFilterException.class, () -> CohortFilterParser.parse(group(group(group(rule)))));
        assertThrows(CohortFilterParser.InvalidFilterException.class, () ->
                CohortFilterParser.parse(group(String.join(",", java.util.Collections.nCopies(9, "{\"ageMin\":1}")))));
    }

    private static String group(String child) {
        return "{\"logicGroup\":{\"mode\":\"ANY\",\"rules\":[" + child + "]}}";
    }

    @Test
    void sourceSummaryUsesMatchedEntitiesAndDoesNotTreatFailureAsZero() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var registry = mock(DataSourceRegistry.class);
        when(registry.getResearch()).thenReturn(ds);
        var props = new DataSourceProperties();
        props.getResearch().getSchemas().setCore("PUBLIC");
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TABLE dim_stay(id INT, patient_id INT, encounter_id INT,del_flag CHAR)");
            st.execute("INSERT INTO dim_stay VALUES(1,10,20,'0'),(2,10,20,'0'),(3,11,21,'0')");
            st.execute("CREATE TABLE fact_lab(encounter_id INT, patient_id INT,del_flag CHAR)");
            st.execute("INSERT INTO fact_lab VALUES (20,10,'0'),(20,10,'0'),(21,10,'0')");
            st.execute("CREATE TABLE fact_medication(stay_id INT,patient_id INT,del_flag CHAR)");
            var result = new ResearchQueryService(registry, props).sourceCoverage();
            var rows = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(result).get("rows");
            assertEquals(1, rows.at("/0/covered").intValue());
            assertEquals(2, rows.at("/0/total").intValue());
            assertEquals(0, rows.at("/1/covered").intValue());
            assertEquals(3, rows.at("/1/total").intValue());
            assertFalse(rows.get(2).has("covered"));
            assertTrue(rows.get(2).has("note"));
        }
    }
}
