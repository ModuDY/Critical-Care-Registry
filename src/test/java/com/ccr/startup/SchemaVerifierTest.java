package com.ccr.startup;

import com.ccr.dialect.Dialect;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchemaVerifierTest {

    @Test
    void mysqlReadsCatalogsInsteadOfSchemas() throws Exception {
        Connection conn = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet catalogs = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getCatalogs()).thenReturn(catalogs);
        when(catalogs.next()).thenReturn(true, false);
        when(catalogs.getString("TABLE_CAT")).thenReturn("zing_icu_db_prod");

        List<String> missing = SchemaVerifier.missingSchemas(
                conn, Dialect.MYSQL, List.of("ZING_ICU_DB_PROD"));

        assertTrue(missing.isEmpty());
        verify(metadata).getCatalogs();
    }

    @Test
    void dmReadsSchemasAndReportsEveryMissingTarget() throws Exception {
        Connection conn = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        ResultSet schemas = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getSchemas()).thenReturn(schemas);
        when(schemas.next()).thenReturn(true, true, false);
        when(schemas.getString("TABLE_SCHEM")).thenReturn("icu_stg", "icu_core");

        List<String> missing = SchemaVerifier.missingSchemas(
                conn, Dialect.DM, List.of("icu_stg", "icu_core", "icu_derived", "icu_research"));

        assertEquals(List.of("icu_derived", "icu_research"), missing);
        verify(metadata).getSchemas();
    }
}
