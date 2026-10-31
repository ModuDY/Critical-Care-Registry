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

/**
 * 参数化字典装载器：同一套逻辑服务检验与血气两个模块。
 *
 * <p><b>重点防的是「模块串味」：</b>若装载器把模块名写死成 {@code lab}，
 * 血气字典会覆盖检验白名单，{@code fact_lab} 的映射随之错位，
 * 而两个通道各自的对账依然「平衡」——这类错误只能靠断 SQL 里的模块与源表名发现。
 */
class DimItemDictionaryLoaderTest {

    @Test
    @DisplayName("血气球字典读 config_abs_item，并写入 source_module='abs'")
    void absModuleUsesAbsDictionary() throws Exception {
        Fixture f = new Fixture("abs", false, false);

        DimItemDictionaryLoader.Result result = f.loader.load();

        assertEquals(1, result.sourceCount());
        assertEquals(1, result.insertedCount());
        assertTrue(result.balanced());
        assertTrue(f.sourceSql.get(0).contains("config_abs_item"),
                "血气模块必须读 config_abs_item，实际: " + f.sourceSql.get(0));
        verify(f.insert).setString(1, "abs");
        verify(f.target).commit();
    }

    @Test
    @DisplayName("检验字典仍读 config_lis_item，写入 source_module='lab'")
    void labModuleUsesLisDictionary() throws Exception {
        Fixture f = new Fixture("lab", false, false);

        f.loader.load();

        assertTrue(f.sourceSql.get(0).contains("config_lis_item"),
                "检验模块必须读 config_lis_item，实际: " + f.sourceSql.get(0));
        verify(f.insert).setString(1, "lab");
    }

    @Test
    @DisplayName("未登记模块启动期即失败，不能拼任意源表名进 SQL")
    void unknownModuleRejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new DimItemDictionaryLoader(() -> null, () -> null,
                        "icu", "research", "fake_module"));

        assertTrue(ex.getMessage().contains("未登记"), ex.getMessage());
        assertTrue(DimItemDictionaryLoader.registeredModules().containsAll(List.of("lab", "abs")),
                "已登记模块应含 lab 与 abs，实际: " + DimItemDictionaryLoader.registeredModules());
    }

    @Test
    @DisplayName("已有项目按 source_module + item_code 幂等更新，不跨模块覆盖")
    void updatesOnlySameModule() throws Exception {
        Fixture f = new Fixture("abs", true, false);

        f.loader.load();

        String updateSql = f.targetSql.stream().filter(s -> s.startsWith("UPDATE"))
                .findFirst().orElseThrow();
        assertTrue(updateSql.contains("source_module = 'abs'"),
                "更新必须限定在本模块，否则会改掉检验白名单，实际: " + updateSql);
        verify(f.update).executeUpdate();
        verify(f.insert, never()).executeUpdate();
    }

    @Test
    @DisplayName("源编码去空格后重复时在任何目标写入前失败")
    void duplicateSourceCodeFails() throws Exception {
        Fixture f = new Fixture("abs", false, true);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load());

        assertTrue(ex.getMessage().contains("重复"));
        verify(f.target, never()).prepareStatement(anyString());
        verify(f.target).rollback();
        verify(f.target, never()).commit();
    }

    @Test
    @DisplayName("空源字典失败，不允许形成空的白名单")
    void emptySourceFails() throws Exception {
        Fixture f = new Fixture("abs", false, false);
        when(f.sourceRows.next()).thenReturn(false);

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load());

        assertTrue(ex.getMessage().contains("为空"));
        verify(f.target, never()).commit();
    }

    @Test
    @DisplayName("del_flag 出现非 0/1 值时失败，不能静默当作未删除")
    void invalidDelFlagFails() throws Exception {
        Fixture f = new Fixture("abs", false, false);
        when(f.sourceRows.getString("del_flag")).thenReturn("2");

        SQLException ex = assertThrows(SQLException.class, () -> f.loader.load());

        assertTrue(ex.getMessage().contains("del_flag"), ex.getMessage());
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
        private final List<String> sourceSql = new ArrayList<>();
        private final List<String> targetSql = new ArrayList<>();
        private final DimItemDictionaryLoader loader;

        private Fixture(String module, boolean existing, boolean duplicate) throws SQLException {
            DataSource sourceDs = mock(DataSource.class);
            DataSource targetDs = mock(DataSource.class);
            when(sourceDs.getConnection()).thenReturn(source);
            when(targetDs.getConnection()).thenReturn(target);

            if (duplicate) {
                when(sourceRows.next()).thenReturn(true, true, false);
                when(sourceRows.getString("item_code")).thenReturn("502842", " 502842 ");
            } else {
                when(sourceRows.next()).thenReturn(true, false);
                when(sourceRows.getString("item_code")).thenReturn("502842");
            }
            when(sourceRows.getString("item_name")).thenReturn("PO2ct");
            when(sourceRows.getString("item_unit")).thenReturn("mmHg");
            when(sourceRows.getString("status")).thenReturn("1");
            when(sourceRows.getString("del_flag")).thenReturn("0");
            when(sourceRows.getString("tenant_id")).thenReturn("1");
            when(sourceRows.wasNull()).thenReturn(true);
            when(sourceQuery.executeQuery()).thenReturn(sourceRows);
            when(source.prepareStatement(anyString())).thenAnswer(invocation -> {
                sourceSql.add(invocation.getArgument(0));
                return sourceQuery;
            });

            if (existing) {
                when(existingRows.next()).thenReturn(true, false);
                when(existingRows.getString("item_code")).thenReturn("502842");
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
            loader = new DimItemDictionaryLoader(() -> sourceDs, () -> targetDs,
                    "icu_test", "research_test", module);
        }
    }
}
