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

/** 检验字典薄封装：模块固定为 lab，装载逻辑复用通用实现。 */
class DimLabItemLoaderTest {

    @Test
    @DisplayName("检验模块固定为 lab，读 config_lis_item")
    void fixedToLabModule() throws Exception {
        Fixture f = new Fixture(false, false);

        DimItemDictionaryLoader.Result result = f.loader.load();

        assertEquals(DimLabItemLoader.SOURCE_MODULE, f.loader.sourceModule());
        assertEquals(1, result.insertedCount());
        verify(f.insert).setString(1, "lab");
        verify(f.update, never()).executeUpdate();
        verify(f.target).commit();
    }

    @Test
    @DisplayName("已有检验项目按 source_module + item_code 幂等更新")
    void updatesExistingItem() throws Exception {
        Fixture f = new Fixture(true, false);

        f.loader.load();

        verify(f.update).setString(20, "102");
        // 写入走 addBatch/executeBatch 而不是逐行 executeUpdate：
        // 药品字典 8,745 项逐行写实测 2 分钟后连接被服务端切断，
        // 成批提交把往返次数降到 1/500（见 batchWrite 的注释）
        verify(f.update).addBatch();
        verify(f.update).executeBatch();
        verify(f.insert, never()).executeBatch();
    }

    @Test
    @DisplayName("源编码去空格后重复时，在任何目标写入前失败")
    void duplicateSourceCodeFailsBeforeWrite() throws Exception {
        Fixture f = new Fixture(false, true);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load());

        assertTrue(ex.getMessage().contains("重复"));
        verify(f.target, never()).prepareStatement(anyString());
        verify(f.target, never()).commit();
    }

    @Test
    @DisplayName("空源字典失败，不允许形成空科研白名单")
    void emptySourceFails() throws Exception {
        Fixture f = new Fixture(false, false);
        when(f.sourceRows.next()).thenReturn(false);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load());

        assertTrue(ex.getMessage().contains("为空"));
        verify(f.target, never()).commit();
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
