package com.ccr.dialect;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模板目录的加载与覆盖语义。
 * <p>
 * 这些断言守的是「两库不会静默跑错」：若 DM 侧缺了 {@code aggregate_concat} 而回退成
 * MySQL 版本，夜间任务会在 DM8 上报 {@code -2207}，且错误信息完全不指向模板。
 */
class SqlTemplateRepositoryTest {

    private final SqlTemplateRepository repo = new SqlTemplateRepository();

    @Test
    @DisplayName("两方言都必须具备 5 类分叉的模板")
    void bothDialectsHaveRequiredTemplates() {
        for (Dialect d : Dialect.values()) {
            for (String name : SqlTemplateRepository.REQUIRED_ALL_DIALECTS) {
                assertTrue(repo.namesFor(d).contains(name), d + " 缺少 " + name);
            }
        }
    }

    @Test
    @DisplayName("分组拼接：DM 用 LISTAGG，MySQL 用 GROUP_CONCAT")
    void aggregateConcatDiffersPerDialect() {
        String dm = repo.get(Dialect.DM, "aggregate_concat").body();
        String my = repo.get(Dialect.MYSQL, "aggregate_concat").body();

        assertTrue(dm.contains("LISTAGG"), "DM8 上 GROUP_CONCAT 实测报 -2207");
        assertFalse(dm.contains("GROUP_CONCAT"));
        assertTrue(my.contains("GROUP_CONCAT"));
        assertFalse(my.contains("LISTAGG"));
    }

    @Test
    @DisplayName("日期加减：DM 用 INTERVAL 字符串字面量，MySQL 用 DATE_ADD")
    void dateShiftDiffersPerDialect() {
        String dm = repo.get(Dialect.DM, "date_shift").body();
        String my = repo.get(Dialect.MYSQL, "date_shift").body();

        assertTrue(dm.contains("INTERVAL '{days}' DAY"), "DM 的 INTERVAL 修饰量是字符串字面量");
        assertFalse(dm.contains("DATE_ADD"), "DM8 上 DATE_ADD 实测报 -2007");
        assertTrue(my.contains("DATE_ADD"));
        // MySQL 的 DATE_ADD 语法本身就含 INTERVAL，所以只能断言「DM 的正则写法不同」
        assertTrue(my.contains("INTERVAL {days} DAY"), "MySQL 的修饰量是裸整数，不带引号");
    }

    @Test
    @DisplayName("Upsert：DM 用 MERGE 且绝不含 IDENTITY 列 id——否则报 -2723")
    void upsertDmNeverTouchesIdentity() {
        String dm = repo.get(Dialect.DM, "upsert").body();

        assertTrue(dm.contains("MERGE INTO"));
        assertFalse(dm.contains("ON DUPLICATE KEY"));
        // §17.7 第 4、6 项：MERGE 写 IDENTITY 列会直接失败
        assertFalse(dm.matches("(?s).*\\bid\\b.*"), "MERGE 模板不得出现 id 列（IDENTITY 不可显式赋值）");
    }

    @Test
    @DisplayName("整行替换两库共用 DELETE+INSERT，不走各自的方言特性")
    void replaceRowIsShared() {
        String dm = repo.get(Dialect.DM, "replace_row").body();
        String my = repo.get(Dialect.MYSQL, "replace_row").body();

        assertEquals(dm, my, "整行替换刻意放在 common/，两库走同一语句以便跨方言复用测试");
        assertTrue(dm.startsWith("DELETE FROM"), "DM 不能 MERGE 写 IDENTITY，只能先删后插");
        assertFalse(my.contains("REPLACE INTO"), "MySQL 的 REPLACE 带级联删除副作用，语义不等价");
    }

    @Test
    @DisplayName("建表：MySQL 允许内联 KEY/ENGINE，DM 必须拆开")
    void ddlDiffersPerDialect() {
        String dm = repo.get(Dialect.DM, "ddl_table").body();
        String my = repo.get(Dialect.MYSQL, "ddl_table").body();

        assertFalse(dm.contains("ENGINE"), "DM8 上 ENGINE 报 -2007");
        assertFalse(dm.contains("KEY "), "DM8 上建表内 KEY 报 -2007");
        assertTrue(my.contains("ENGINE=InnoDB"));
    }

    @Test
    @DisplayName("DM 独立索引与注释语句存在——建表内联写法在 DM 上不可用")
    void dmHasSeparateIndexAndComment() {
        assertTrue(repo.namesFor(Dialect.DM).contains("create_index"));
        assertTrue(repo.namesFor(Dialect.DM).contains("comment_on"));
        assertTrue(repo.get(Dialect.DM, "create_index").body().startsWith("CREATE INDEX"));
    }

    @Test
    @DisplayName("取不存在的模板时报错点明方言与期望路径，而不是返回 null")
    void missingTemplateFailsLoudly() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> repo.get(Dialect.DM, "no_such_template"));

        assertTrue(ex.getMessage().contains("no_such_template"));
        assertTrue(ex.getMessage().contains("dialect/dm"), ex.getMessage());
    }

    @Test
    @DisplayName("模板加载时已剥除注释行，渲染结果不含 --")
    void commentsStripped() {
        for (Dialect d : Dialect.values()) {
            for (String name : repo.namesFor(d)) {
                String body = repo.get(d, name).body();
                assertFalse(body.contains("--"), d + "/" + name + " 仍含注释");
                assertFalse(body.contains("\n"), d + "/" + name + " 应为单行");
            }
        }
    }
}
