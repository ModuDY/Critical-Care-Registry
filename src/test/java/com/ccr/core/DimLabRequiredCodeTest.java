package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 「取数白名单里的编码必须出现在字典」这条约束的测试。
 *
 * <p><b>它防的是一类静默丢数据：</b>实测两院 {@code config_lis_item} 都不完整
 * （A 院缺总胆红素 502330 与肌酐 502338，B 院缺总胆红素 100010），
 * 而 LIS 抽取阶段是按这三项取数的。两者不一致时，数据会被抽进 STG，
 * 却在 {@code fact_lab} 装载时判「非白名单」整片过滤——对账仍平衡、没有报错，
 * 只是 SOFA 肝项与 KDIGO 分期永远缺项。
 *
 * <p>补丁的边界必须钉住两点：
 * <ol>
 *   <li>名称取自 STG 里的真实 {@code lis_item_name}，不许编造；</li>
 *   <li>STG 里也查不到时必须<b>报错</b>，不许静默跳过——否则洞依然存在。</li>
 * </ol>
 */
class DimLabRequiredCodeTest {

    @Test
    @DisplayName("源字典缺的取数编码，按 STG 里的真实名称补入")
    void fillsMissingCodeFromStg() throws Exception {
        Fixture f = new Fixture(true);

        DimItemDictionaryLoader.Result result =
                new DimItemDictionaryLoader(f.sourceSupplier(), f.targetSupplier(),
                        "icu_test", "research_test", "lab",
                        new LinkedHashSet<>(List.of("102", "502330")))
                        .load();

        // 源字典 1 条（102，新增）+ 补入 1 条（502330，也是新增）
        assertEquals(2, result.sourceCount());
        assertEquals(2, result.insertedCount());
        assertEquals(0, result.updatedCount());
        assertTrue(result.balanced());
        // 补入的那条必须用 STG 的名称写入，而不是编码占位
        verify(f.insert).setString(2, "502330");
        verify(f.insert).setString(3, "总胆红素");
    }

    @Test
    @DisplayName("取数编码在源字典与 STG 都查不到时，不失败但必须记入未解析清单")
    void recordsButDoesNotFailWhenCodeExistsNowhere() throws Exception {
        Fixture f = new Fixture(false);

        DimItemDictionaryLoader.Result result =
                new DimItemDictionaryLoader(f.sourceSupplier(), f.targetSupplier(),
                        "icu_test", "research_test", "lab",
                        Set.of("102", "502338"))
                        .load();

        // 【这条断言的方向换过一次，原因必须写清】
        //
        // 旧行为是抛 SQLException（「宁可失败也不留洞」）。
        // 实测证明那个取舍代价太大：B 院 2026-11-25 首轮，一个编码 100010
        // 解析不出，etl_dim_lab_items 直接失败 → fact_lab / kdigo / apache2
        // 三个下游全部「前置未成功」跳过。丢的从「一项」变成「整条实验室链」，
        // 而血小板、肌酐这些能正常解析的项目也一条没进字典。
        //
        // 新契约：不失败，但未解析的编码必须出现在返回值里，由 handler 写进
        // 对账原因与日志——「不静默」这条要求没有放松，只是从「炸掉整条链」
        // 换成「如实记账并继续」。
        assertEquals(List.of("502338"), result.unresolvedCodes(),
                "未解析编码必须逐个报出，否则运维不知道该补哪一项");
        // 能解析的（102）必须照常落库，不被坏编码连累
        assertEquals(1, result.sourceCount());
        assertEquals(1, result.insertedCount());
        assertTrue(result.balanced());
        verify(f.target, times(1)).commit();
    }

    @Test
    @DisplayName("不传取数白名单时不去查 STG（行为保持不变）")
    void noRequiredCodesNoStgQuery() throws Exception {
        Fixture f = new Fixture(false);

        DimItemDictionaryLoader.Result result =
                new DimItemDictionaryLoader(f.sourceSupplier(), f.targetSupplier(),
                        "icu_test", "research_test", "lab").load();

        assertEquals(1, result.sourceCount());
        verify(f.stgQuery, never()).executeQuery();
    }

    private static final class Fixture {
        private final Connection source = mock(Connection.class);
        private final Connection target = mock(Connection.class);
        private final PreparedStatement sourceQuery = mock(PreparedStatement.class);
        private final PreparedStatement existingQuery = mock(PreparedStatement.class);
        private final PreparedStatement stgQuery = mock(PreparedStatement.class);
        private final PreparedStatement insert = mock(PreparedStatement.class);
        private final PreparedStatement update = mock(PreparedStatement.class);
        private final ResultSet sourceRows = mock(ResultSet.class);
        private final ResultSet existingRows = mock(ResultSet.class);
        private final ResultSet stgRows = mock(ResultSet.class);
        private final DataSource sourceDs = mock(DataSource.class);
        private final DataSource targetDs = mock(DataSource.class);

        /**
         * @param stgHasCode STG 里能否查到「502330」的名称
         */
        private Fixture(boolean stgHasCode) throws SQLException {
            when(sourceDs.getConnection()).thenReturn(source);
            when(targetDs.getConnection()).thenReturn(target);

            // 源字典只有 102 一条
            when(sourceRows.next()).thenReturn(true, false);
            when(sourceRows.getString("item_code")).thenReturn("102");
            when(sourceRows.getString("item_name")).thenReturn("pC02");
            when(sourceRows.getString("item_unit")).thenReturn("%");
            when(sourceRows.getString("status")).thenReturn("1");
            when(sourceRows.getString("del_flag")).thenReturn("0");
            when(sourceRows.wasNull()).thenReturn(true);
            when(sourceQuery.executeQuery()).thenReturn(sourceRows);
            when(source.prepareStatement(anyString())).thenReturn(sourceQuery);

            when(existingRows.next()).thenReturn(false);
            when(existingQuery.executeQuery()).thenReturn(existingRows);
            when(insert.executeUpdate()).thenReturn(1);
            when(update.executeUpdate()).thenReturn(1);

            if (stgHasCode) {
                when(stgRows.next()).thenReturn(true, false);
                when(stgRows.getString("lis_item_code")).thenReturn("502330");
                // 新实现按列名直接读（不再用 MAX() 别名），取「出现最多的名称」
                when(stgRows.getString("lis_item_name")).thenReturn("总胆红素");
                when(stgRows.getString("lis_item_unit")).thenReturn("umol/L");
            } else {
                when(stgRows.next()).thenReturn(false);
            }
            when(stgQuery.executeQuery()).thenReturn(stgRows);

            // 目标库连接同时承担 STG 查询（同库），按 SQL 分派
            when(target.prepareStatement(anyString())).thenAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                if (sql.startsWith("SELECT item_code, id")) {
                    return existingQuery;
                }
                if (sql.contains("stg_patient_info_lis_item")) {
                    return stgQuery;
                }
                if (sql.startsWith("INSERT INTO")) {
                    return insert;
                }
                if (sql.startsWith("UPDATE")) {
                    return update;
                }
                return fail("未预期的目标 SQL: " + sql);
            });
        }

        Supplier<DataSource> sourceSupplier() {
            return () -> sourceDs;
        }

        Supplier<DataSource> targetSupplier() {
            return () -> targetDs;
        }
    }
}
