package com.ccr.etl.stg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 5 张模块表必须取 {@code _record}、且全库不得再出现 {@code _history} 取数口径。
 *
 * <p><b>这组用例守的是一个「已经被实测否掉、但很诱人」的分支。</b>
 * 曾经有一整套机制（{@code ObserveSource} 枚举 + {@code ObserveSql} 去重生成器 +
 * {@code datasources.icu.observe-source} 配置 + 11 个单测）用来在 record 与
 * dedup 后的 history 之间切换。它看起来完备，却<b>从未接进实际抽取</b>：
 * {@link StgMappings} 一直硬编码取 {@code _record}，那些单测保护的是死代码。
 *
 * <p>2026-11-03 实测否掉了这个分支（详见 {@link StgMappings} 类注释），
 * 机制已删除。此处用结构性断言防止它以「更聪明的形式」回来——
 * 比如有人看到「record 里少了改值前的旧值」，又加一个 history 开关。
 *
 * <p><b>为什么不测行数、只测结构：</b>行数需要连库，而这条约束的本质是
 * 「不允许存在另一条取数路径」，是一件纯粹的代码结构事实。
 */
class ModuleTablesUseRecordTest {

    private static final Path MAIN = Paths.get("src/main/java/com/ccr");
    private static final Path MAPPINGS =
            Paths.get("src/main/java/com/ccr/etl/stg/StgMappings.java");

    /** 5 张模块表：record 与 history 成对存在的那些 */
    private static final List<String> MODULE_BASES = List.of(
            "patient_observe_module_item",
            "patient_measure_module_item",
            "patient_io_module_item",
            "patient_crrt_module_item",
            "patient_ecmo_module_item");

    @Test
    @DisplayName("5 张模块表都必须映射 _record，不得指向 _history")
    void modulesMapToRecord() {
        List<StgMapping> all = StgMappings.all();
        for (String base : MODULE_BASES) {
            String expected = base + "_record";
            StgMapping found = all.stream()
                    .filter(m -> expected.equals(m.srcTable()))
                    .findFirst()
                    .orElse(null);
            assertNotNull(found,
                    "找不到以 " + expected + " 为源的映射。模块表只允许取 _record："
                            + "它带唯一键与 item_unit / del_flag，history 缺这些列且不是全量");
            assertFalse(found.srcTable().endsWith("_history"),
                    found.stgTable() + " 指向了 _history，这是被实测否掉的取数路径");
        }
    }

    @Test
    @DisplayName("源码里不得再出现指向 _history 的源表名")
    void noHistoryAsSourceTable() throws IOException {
        // 扫描范围是整个 src/main，而不是只看 StgMappings：
        // 将来若有人加一个「补历史值」的旁路通道，它同样会绕开唯一键与 del_flag 过滤。
        //
        // 【必须先剥注释】FactObservationMapper 的类注释里<b>刻意</b>写了
        // 「只取 record，不取 history」并列出 history 缺哪四列——那是设计依据，
        // 是要求保留的文档。若不剥注释，这段说明本身会被判成违规，
        // 于是人会把正确的注释删掉来让测试变绿，正好反了。
        List<String> hits = new java.util.ArrayList<>();
        try (var walk = Files.walk(MAIN)) {
            for (Path p : walk.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = stripComments(Files.readString(p, StandardCharsets.UTF_8));
                if (src.contains("_module_item_history")) {
                    hits.add(MAIN.relativize(p).toString());
                }
            }
        }
        assertTrue(hits.isEmpty(),
                "以下文件的<b>代码</b>里仍引用 _module_item_history：" + hits
                        + "。history 缺 item_unit / del_flag（observe、measure 尤甚），"
                        + "且 observe / measure / io 根本没有 computer_record_id，"
                        + "原先的去重键在它们上无法执行。若确需改值历史，"
                        + "应另立「修订层」任务并先补齐列，而不是让它顶替事实取数");
    }

    /** 去掉行注释与块注释，只留可执行代码（字符串常量里的内容保留，那是真正的表名引用） */
    private static String stripComments(String src) {
        return src.replaceAll("(?s)/\\*.*?\\*/", "")
                .replaceAll("(?m)//.*$", "");
    }

    @Test
    @DisplayName("口径开关整体删除：枚举、去重生成器、配置项都不得复活")
    void observeSourceSwitchIsGone() {
        assertFalse(Files.exists(Paths.get("src/main/java/com/ccr/etl/stg/ObserveSource.java")),
                "ObserveSource 已删除。恢复它等于恢复一个只能填一个值的开关——"
                        + "record 与 history 之间不存在二选一的空间");
        assertFalse(Files.exists(Paths.get("src/main/java/com/ccr/etl/stg/ObserveSql.java")),
                "ObserveSql 已删除。它的去重键含 computer_record_id，"
                        + "而 observe / measure / io 三张表没有这一列，生成的 SQL 无法执行");

        String settings = readQuietly(
                Paths.get("src/main/java/com/ccr/config/DataSourceProperties.java"));
        assertFalse(settings.contains("observeSource"),
                "DataSourceProperties 仍保留了 observe-source 配置项。"
                        + "留一个无效开关会让人误以为存在另一条可选路径");
    }

    @Test
    @DisplayName("record 的 item_unit 与 del_flag 必须真的被搬到 STG——这是不用 history 的前提")
    void recordCarriesUnitAndDeleteFlag() {
        // 「取 record 而不是 history」的全部正当性在于 record 带这两列，
        // 且它们真的进了 STG。若映射漏掉 item_unit，取 record 的优势就消失了，
        // 而数据看起来仍然正常（只是单位全空）。
        for (StgMapping m : StgMappings.all()) {
            if (!m.srcTable().endsWith("_record") || !isModuleTable(m.srcTable())) {
                continue;
            }
            assertTrue(m.columns().stream().anyMatch(c -> "item_unit".equals(c.stgColumn())),
                    m.stgTable() + " 未映射 item_unit。取 record 的主要理由就是它有单位列，"
                            + "漏了这一列，血压 mmHg 与 kPa 会被当成同一单位混算");
            assertTrue(m.columns().stream()
                            .anyMatch(c -> "src_del_flag".equals(c.stgColumn())),
                    m.stgTable() + " 未映射 src_del_flag，已作废记录会与有效数据混在一起");
            assertTrue(m.sourceFilter().toLowerCase(Locale.ROOT).contains("del_flag"),
                    m.stgTable() + " 的过滤条件没有 del_flag = 0，"
                            + "源侧已逻辑删除的行会静默进入事实层");
        }
    }

    private static boolean isModuleTable(String srcTable) {
        for (String base : MODULE_BASES) {
            if (srcTable.equals(base + "_record") || srcTable.equals(base + "_history")) {
                return true;
            }
        }
        return false;
    }

    private static String readQuietly(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            fail("读不到 " + p + "：" + e.getMessage());
            return "";
        }
    }
}
