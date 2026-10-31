package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class DimLabItemLoaderTest {

    @Test
    @DisplayName("新检验项目插入 dim_item 并提交")
    void insertsNewItem() throws Exception {
        Fixture f = new Fixture(false, false);

        DimLabItemLoader.Result result = f.loader.load();

        assertEquals(1, result.sourceCount());
        assertEquals(1, result.insertedCount());
        assertEquals(0, result.updatedCount());
        assertTrue(result.balanced());
        verify(f.insert).setString(1, "lab");
        verify(f.insert).setString(2, "102");
        verify(f.insert).executeUpdate();
        verify(f.update, never()).executeUpdate();
        verify(f.target).commit();
    }

    @Test
    @DisplayName("已有检验项目按 source_module + item_code 幂等更新")
    void updatesExistingItem() throws Exception {
        Fixture f = new Fixture(true, false);

        DimLabItemLoader.Result result = f.loader.load();

        assertEquals(1, result.sourceCount());
        assertEquals(0, result.insertedCount());
        assertEquals(1, result.updatedCount());
        verify(f.update).setString(19, "102");
        verify(f.update).executeUpdate();
        verify(f.insert, never()).executeUpdate();
        verify(f.target).commit();
    }

    @Test
    @DisplayName("源项目编码去空格后重复时，在任何目标写入前失败")
    void duplicateSourceCodeFailsBeforeWrite() throws Exception {
        Fixture f = new Fixture(false, true);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load());

        assertTrue(ex.getMessage().contains("重复"));
        verify(f.target, never()).prepareStatement(anyString());
        verify(f.target).rollback();
        verify(f.target, never()).commit();
    }

    @Test
    @DisplayName("空源字典失败，不允许形成空科研白名单")
    void emptySourceFails() throws Exception {
        Fixture f = new Fixture(false, false);
        when(f.sourceRows.next()).thenReturn(false);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load());

        assertTrue(ex.getMessage().contains("为空"));
        verify(f.target, never()).prepareStatement(anyString());
        verify(f.target).rollback();
    }

    private static final class Fixture {
        private final Connection source = mock(Connection.class);
        private final Connection target = mock(Connection.class);
        private final PreparedStatement sourceQuery = mock(PreparedStatement.class);
        private final PreparedStatement existingQuery = mock(PreparedStatement.class);
        private final PreparedStatement insert = mock(PreparedStatement.class);
        private final PreparedStatement update = mock(PreparedStatement.class);
        private final ResultSet sourceRows = mock(ResultSet.class);
        private final ResultSet existingRows = mock(ResultSet.class);
        private final List<String> targetSql = new ArrayList<>();
        private final DimLabItemLoader loader;

        private Fixture(boolean existing, boolean duplicate) throws SQLException {
            DataSource sourceDs = mock(DataSource.class);
            DataSource targetDs = mock(DataSource.class);
            when(sourceDs.getConnection()).thenReturn(source);
            when(targetDs.getConnection()).thenReturn(target);

            if (duplicate) {
                when(sourceRows.next()).thenReturn(true, true, false);
                when(sourceRows.getString("item_code")).thenReturn("102", " 102 ");
            } else {
                when(sourceRows.next()).thenReturn(true, false);
                when(sourceRows.getString("item_code")).thenReturn("102");
            }
            when(sourceRows.getString("item_name")).thenReturn("pC02");
            when(sourceRows.getString("item_unit")).thenReturn("%");
            when(sourceRows.getString("status")).thenReturn("1");
            when(sourceRows.getString("del_flag")).thenReturn("0");
            when(sourceRows.getString("tenant_id")).thenReturn("1");
            when(sourceRows.wasNull()).thenReturn(true);
            when(sourceQuery.executeQuery()).thenReturn(sourceRows);
            when(source.prepareStatement(anyString())).thenReturn(sourceQuery);

            if (existing) {
                when(existingRows.next()).thenReturn(true, false);
                when(existingRows.getString("item_code")).thenReturn("102");
                when(existingRows.getLong("id")).thenReturn(7L);
            } else {
                when(existingRows.next()).thenReturn(false);
            }
            when(existingQuery.executeQuery()).thenReturn(existingRows);
            when(insert.executeUpdate()).thenReturn(1);
            when(update.executeUpdate()).thenReturn(1);
            when(target.prepareStatement(anyString())).thenAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                targetSql.add(sql);
                if (sql.startsWith("SELECT item_code, id")) {
                    return existingQuery;
                }
                if (sql.startsWith("INSERT INTO")) {
                    return insert;
                }
                if (sql.startsWith("UPDATE")) {
                    return update;
                }
                return fail("未预期的目标 SQL: " + sql);
            });
            loader = new DimLabItemLoader(() -> sourceDs, () -> targetDs,
                    "icu_test", "research_test");
        }
    }
}
