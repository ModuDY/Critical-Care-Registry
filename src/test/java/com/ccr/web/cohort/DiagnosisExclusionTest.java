package com.ccr.web.cohort;

import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DiagnosisExclusionTest {
    @Test
    void excludesAnyMatchForThatAdmissionAndKeepsMissingRecords() throws Exception {
        var filter = CohortFilterParser.parse("""
                {"excludedDiagnosisKeywords":["甲","乙","乙","50%_!"]}
                """);
        assertFalse(filter.isEmpty());
        assertEquals(List.of("甲", "乙", "50%_!"), filter.withKeyword("x").excludedDiagnosisKeywords());
        assertTrue(filter.describe().get(0).contains("无诊断记录时保留"));
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:exclude;MODE=MySQL");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE dim_stay(encounter_id INT)");
            statement.execute("INSERT INTO dim_stay VALUES (1),(1),(2),(3),(4),(5),(6)");
            statement.execute("CREATE TABLE fact_diagnosis(encounter_id INT, diag_name VARCHAR, del_flag VARCHAR)");
            statement.execute("INSERT INTO fact_diagnosis VALUES (1,'诊断乙','0'),(1,'其他','0'),"
                    + "(2,'甲','1'),(4,'50%_!','0'),(5,'50AB!','0'),(6,'甲','0')");
            for (boolean mysql : List.of(true, false)) {
                var compiled = CohortFilterSql.compile(filter, "PUBLIC", mysql, null);
                try (var ps = connection.prepareStatement("SELECT COUNT(*) FROM dim_stay s WHERE " + compiled.whereClause())) {
                    for (int i = 0; i < compiled.params().size(); i++) ps.setObject(i + 1, compiled.params().get(i));
                    try (var rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(3, rs.getInt(1));
                    }
                }
            }
        }
    }
}
