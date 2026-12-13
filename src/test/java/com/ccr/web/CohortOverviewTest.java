package com.ccr.web;

import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CohortOverviewTest {
    @Test
    void groupsAllEligibleRowsBeyondTheDetailLimit() throws Exception {
        try (var c = DriverManager.getConnection("jdbc:h2:mem:overview;MODE=MySQL");
             var statement = c.createStatement()) {
            statement.execute("CREATE TABLE dim_patient(id INT, gender VARCHAR, birth_year INT)");
            statement.execute("CREATE TABLE dim_stay(patient_id INT, in_depart_time TIMESTAMP,"
                    + " out_depart_time TIMESTAMP, los_hours DECIMAL(10,2), outcome VARCHAR, ward INT)");
            statement.execute("INSERT INTO dim_patient VALUES (1,'M',1990),(2,'2',1930)");
            statement.execute("INSERT INTO dim_stay SELECT 1, DATE '2020-01-01', NULL,"
                    + " 72, 'discharge', 1 FROM SYSTEM_RANGE(1, 201)");
            statement.execute("INSERT INTO dim_stay VALUES"
                    + " (2, DATE '2020-01-01', DATE '2020-01-08', NULL, 'death', 1),"
                    + " (NULL, NULL, NULL, NULL, NULL, 1), (1, NULL, NULL, NULL, NULL, 2)");
            for (boolean mysql : List.of(true, false)) {
                var result = ResearchQueryService.cohortOverview(c, mysql,
                        " FROM dim_stay s LEFT JOIN dim_patient p ON p.id=s.patient_id WHERE s.ward=?",
                        List.of(1));
                assertEquals(203, result.count());
                assertArrayEquals(new long[]{0,0,0,201,0,0,0,0,0,1,1}, result.age());
                assertArrayEquals(new long[]{0,201,1,0,0,1}, result.los());
                assertEquals(Map.of("男", 201L, "女", 1L, "未知", 1L), result.sex());
                assertEquals(Map.of("discharge", 201L, "death", 1L, "未知", 1L), result.outcome());
            }
        }
    }
}
