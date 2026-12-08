package com.ccr.etl.gateway;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.GatewayProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.web.lineage.LineageService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ObservationGatewayTest {
    private final JdbcDataSource sourceDb = embedded();
    private final JdbcDataSource researchDb = embedded();
    private final JdbcTemplate input = new JdbcTemplate(sourceDb);
    private final JdbcTemplate target = new JdbcTemplate(researchDb);
    private static final String STG = "labtest." + ObservationMapping.TARGET;
    private static final LocalDateTime START = LocalDateTime.parse("2026-12-08T01:00:00");
    private ObservationGateway gateway;
    private DataSourceRegistry registry;
    private DataSourceProperties schemas;

    @BeforeEach
    void prepare() throws Exception {
        target.execute("CREATE SCHEMA labtest");
        String ddl = Files.readString(Path.of("deploy/sql/mysql/044_etl_gateway.sql"))
                .replace("zing_ccr_db_prod", "labtest").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : ddl.split(";")) if (!sql.isBlank()) target.execute(sql);
        target.execute("CREATE TABLE " + STG + " (src_record_id VARCHAR(96) NOT NULL, src_patient_id VARCHAR(96),"
                + " item_code VARCHAR(96), item_value VARCHAR(1500), item_unit VARCHAR(96), item_time TIMESTAMP(6),"
                + " is_auto CHAR(1), src_del_flag CHAR(1), del_flag CHAR(1), load_batch VARCHAR(96), create_time TIMESTAMP,"
                + " UNIQUE (src_record_id, load_batch))");
        target.execute("CREATE TABLE labtest.job_datasource (ds_code VARCHAR(64), ds_name VARCHAR(64), db_type VARCHAR(32),"
                + " db_role VARCHAR(20), enabled CHAR(1), del_flag CHAR(1))");
        target.update("INSERT INTO labtest.job_datasource VALUES ('test-source','模拟源库','MARIADB','SOURCE','1','0')");
        input.execute("CREATE SCHEMA vendor");
        input.execute("CREATE TABLE vendor.observations_a (id INTEGER, patient INTEGER, metric VARCHAR(20),"
                + " reading VARCHAR(20), unit VARCHAR(20), measured TIMESTAMP(6), auto CHAR(1), updated TIMESTAMP(6))");
        input.execute("CREATE TABLE vendor.observations_b (record_no VARCHAR(20), encounter_key INTEGER, metric_code VARCHAR(20),"
                + " value_text VARCHAR(20), unit_code VARCHAR(20), event_time TIMESTAMP(6), input_type CHAR(1), changed TIMESTAMP(6))");
        registry = mock(DataSourceRegistry.class);
        when(registry.getResearch()).thenReturn(researchDb);
        schemas = new DataSourceProperties();
        schemas.getResearch().getSchemas().setCore("labtest");
        schemas.getResearch().getSchemas().setStg("labtest");
        gateway = selectChannel("first");
    }

    private ObservationGateway selectChannel(String channel) {
        var props = new GatewayProperties(channel, Map.of("test-source", new GatewayProperties.Source(
                "jdbc:mariadb://test.invalid:3306/test", "fake-user", "test-value", "vendor", Set.of("observations_a", "observations_b"))));
        var connection = new GatewaySource(props) {
            @Override Connection connect(String url, Properties credentials) throws SQLException {
                return sourceDb.getConnection();
            }
            @Override void setAndVerifyReadOnly(Connection connection, String url, boolean dm) throws SQLException {
                connection.setReadOnly(true);
            }
        };
        return new ObservationGateway(registry, schemas, props, connection);
    }

    @Test
    void mapsTwoVendorShapesAndPublishesRealVersionedLineage() {
        fixtureA(1, "1");
        input.update("INSERT INTO vendor.observations_b VALUES ('xq-7',205,'HR','91','bpm',?, '0', ?)", START, START);
        var first = mappingA();
        var other = new ObservationMapping("second", "test-source", "observations_b", "record_no", "encounter_key",
                "metric_code", "value_text", "unit_code", "event_time", "input_type", "changed", START);
        assertEquals(1, gateway.preview(other).get("sampleRows"));
        gateway.save(other, "tester");
        gateway.publish("second", 1, "tester");
        assertEquals(1, selectChannel("second").execute(task("20261207")).loadedCount());
        assertEquals(List.of("gw:second:xq-7"), target.queryForList("SELECT src_record_id FROM " + STG, String.class));

        gateway.save(first, "tester");
        assertTrue(gateway.lineage().stream().noneMatch(row -> row.mapping().channelCode().equals("first")));
        gateway.publish("first", 1, "tester");
        assertTrue(gateway.execute(task("20261208")).balanced());
        gateway.save(first, "tester");
        gateway.publish("first", 2, "tester");

        var graph = new LineageService();
        ReflectionTestUtils.invokeMethod(graph, "setGateway", gateway);
        var payload = graph.graph();
        @SuppressWarnings("unchecked")
        var nodes = (List<Map<String,Object>>) payload.get("nodes");
        var configured = nodes.stream().filter(n -> "gateway:first".equals(n.get("id"))).findFirst().orElseThrow();
        Map<?, ?> detail = (Map<?, ?>) configured.get("detail");
        assertEquals(2, detail.get("revision"));
        assertEquals(1, detail.get("runRevision"));
        assertEquals("20261208", detail.get("batch"));
        assertFalse(nodes.stream().anyMatch(n -> "src:patient_observe_module_item_record".equals(n.get("id"))));
        @SuppressWarnings("unchecked")
        var edges = (List<Map<String,Object>>) payload.get("edges");
        var edge = edges.stream().filter(e -> "gateway:first".equals(e.get("from"))).findFirst().orElseThrow();
        assertEquals("stg:" + ObservationMapping.TARGET, edge.get("to"));
        assertEquals(first.fields(), edge.get("columns"));
        var otherEdge = edges.stream().filter(e -> "gateway:second".equals(e.get("from"))).findFirst().orElseThrow();
        assertEquals(other.fields(), otherEdge.get("columns"));
        assertEquals("configured", otherEdge.get("kind"));
    }

    @Test
    void retriesSealedBatchAndKeepsCursorAcrossFailedNextBatch() {
        fixtureA(1, "0");
        gateway.save(mappingA(), "tester");
        gateway.publish("first", 1, "tester");
        assertEquals(1, gateway.execute(task("20261208")).loadedCount());

        fixtureA(2, "0"); // Same fractional timestamp, greater numeric ID.
        fixtureA(3, "X");
        assertEquals(1, gateway.execute(task("20261208")).loadedCount());
        assertThrows(IllegalStateException.class, () -> gateway.execute(task("20261209")));
        assertEquals(1, target.queryForObject("SELECT COUNT(*) FROM " + STG, Integer.class));
        assertEquals("FAILED", gateway.history("first", 10).getFirst().status());

        input.update("UPDATE vendor.observations_a SET auto = '1' WHERE id = 3");
        assertEquals(2, gateway.execute(task("20261209")).loadedCount());
        assertEquals(List.of("gw:first:1", "gw:first:2", "gw:first:3"),
                target.queryForList("SELECT src_record_id FROM " + STG + " ORDER BY src_record_id", String.class));
        assertEquals(0, gateway.execute(task("20261210")).loadedCount());
        assertEquals(List.of("SUCCESS", "SUCCESS", "FAILED", "SUCCESS"),
                gateway.history("first", 10).stream().map(ObservationGateway.Run::status).toList());
    }

    @Test
    void refusesUnapprovedObjectsAndUnpublishedActivation() {
        var draft = new ObservationMapping("first", "test-source", "other_table", "id", "patient", "metric",
                "reading", "unit", "measured", "auto", "updated", START);
        assertThrows(IllegalArgumentException.class, () -> gateway.preview(draft));
        gateway.save(mappingA(), "tester");
        assertThrows(IllegalStateException.class, () -> gateway.execute(task("20261208")));
        assertEquals(0, target.queryForObject("SELECT COUNT(*) FROM " + STG, Integer.class));
    }

    @Test
    void rollsBackStageRowsWhenRunAndCursorCannotCommit() {
        fixtureA(1, "1");
        gateway.save(mappingA(), "tester");
        gateway.publish("first", 1, "tester");
        target.execute("ALTER TABLE labtest.job_etl_gateway_run ADD CONSTRAINT fail_test"
                + " CHECK (run_status <> 'SUCCESS' OR load_batch <> '20261208')");

        assertThrows(IllegalStateException.class, () -> gateway.execute(task("20261208")));
        assertEquals(0, target.queryForObject("SELECT COUNT(*) FROM " + STG, Integer.class));
        assertEquals("FAILED", gateway.history("first", 10).getFirst().status());
        assertEquals(1, gateway.execute(task("20261209")).loadedCount());
    }

    private static ObservationMapping mappingA() {
        return new ObservationMapping("first", "test-source", "observations_a", "id", "patient", "metric",
                "reading", "unit", "measured", "auto", "updated", START);
    }

    private static EtlTask task(String date) {
        return new EtlTask(1, ObservationMapping.TASK_CODE, date, EtlTaskStatus.RUNNING, "test", null, 1, null);
    }

    private void fixtureA(int id, String automatic) {
        input.update("INSERT INTO vendor.observations_a VALUES (?,103,'HR','80','bpm',?,?,?)",
                id, START, automatic, START.plusNanos(123_456_000));
    }

    private static JdbcDataSource embedded() {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        return dataSource;
    }
}
