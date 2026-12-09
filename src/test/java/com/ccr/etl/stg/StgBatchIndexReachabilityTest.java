package com.ccr.etl.stg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * STG 表按 {@code load_batch} 区间取数能否走索引——用<b>DDL 结构</b>与
 * {@code 051} 補丁的一致性来守，<b>不用 H2 的执行计划</b>。
 *
 * <p><b>为什么不用 H2 的 EXPLAIN（这里走过一次弯路）：</b>
 * 最初写了三条用例，断言「唯一键 {@code (src_record_id, load_batch)}
 * 支撑不了按 {@code load_batch} 的区间查询，计划里不应出现该索引名」。
 * 实测发现 <b>H2 会做索引跳跃扫描（index skip scan）</b>，
 * 计划里明确写着 {@code UQ_S_INDEX_5: LOAD_BATCH > '20261207' AND <= ...}
 * —— 也就是说 H2 <b>能</b>用这个索引。
 *
 * <p>而 MySQL（≤8.0 常规路径）与达梦都不做 skip scan。
 * 所以在 H2 上验证这件事，结论是<b>反的</b>：
 * 它会给出「索引可用」的假象，掩盖真实风险。
 * <b>一个在错误平台上得出相反结论的判据，比没有判据更危险。</b>
 *
 * <p><b>因此改为守 DDL 能确定的事实：</b>
 * <ul>
 *   <li>哪些 STG 表的 {@code load_batch} 是某个索引的<b>最左列</b>
 *       —— 这是与数据库无关的 B+ 树性质；</li>
 *   <li>{@code 051} 補丁是否为每张缺索引的表都补了一条。</li>
 * </ul>
 *
 * <p><b>为什么这件事必须守：</b>方向 C 让每个装载器每批多出 3 次按
 * {@code load_batch} 的查询（统计 / 清理本批 / 读本批）。
 * LIS 表当年就因缺该索引导致「分片抽取第一批就 Socket error」
 * （{@code 008_stg_pipeline_lab.sql} 的注释）—— 连等值都会超时，区间不会例外。
 */
class StgBatchIndexReachabilityTest {

    private static final Path MYSQL_DIR = Path.of("deploy/sql/mysql");
    private static final Path DM_DIR = Path.of("deploy/sql/dm");
    private static final Path PATCH = Path.of("051_etl_batch_index.sql");

    /** 从 DDL 里抽出的一个索引 */
    private record IndexDef(String table, String name, String firstColumn) {
    }

    /**
     * 解析 {@code deploy/sql/mysql/*.sql} 里所有 STG 表的索引定义。
     *
     * <p>只认 {@code KEY name (col...)} 与 {@code UNIQUE KEY name (col...)} 两种写法，
     * 两者在 MySQL DDL 里都是索引。{@code PRIMARY KEY} 单独排除——
     * {@code load_batch} 不在任何主键的最左列，掺进来只会加噪音。
     */
    private List<IndexDef> parseIndexes() throws Exception {
        List<IndexDef> out = new ArrayList<>();
        Pattern createTable = Pattern.compile(
                "CREATE TABLE\\s+[\\w.]*?(stg_\\w+)\\s*\\(", Pattern.CASE_INSENSITIVE);
        Pattern keyLine = Pattern.compile(
                "^\\s*(?:UNIQUE\\s+)?KEY\\s+(\\w+)\\s*\\(\\s*([\\w]+)",
                Pattern.CASE_INSENSITIVE);

        try (var files = Files.list(MYSQL_DIR)) {
            for (Path f : files.sorted().toList()) {
                if (!f.toString().endsWith(".sql")) {
                    continue;
                }
                String currentTable = null;
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    Matcher ct = createTable.matcher(line);
                    if (ct.find()) {
                        currentTable = ct.group(1);
                        continue;
                    }
                    if (currentTable == null) {
                        continue;
                    }
                    Matcher km = keyLine.matcher(line);
                    if (km.find()) {
                        out.add(new IndexDef(currentTable, km.group(1), km.group(2)));
                    }
                }
            }
        }
        return out;
    }

    /** 名义上所有 STG 表（与 050 判据 1 的清单一致，共 13 张） */
    private List<String> allStgTables() throws Exception {
        List<String> tables = new ArrayList<>();
        Pattern createTable = Pattern.compile(
                "CREATE TABLE\\s+[\\w.]*?(stg_\\w+)\\s*\\(", Pattern.CASE_INSENSITIVE);
        try (var files = Files.list(MYSQL_DIR)) {
            for (Path f : files.sorted().toList()) {
                if (!f.toString().endsWith(".sql")) {
                    continue;
                }
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    Matcher ct = createTable.matcher(line);
                    if (ct.find()) {
                        tables.add(ct.group(1));
                    }
                }
            }
        }
        return tables;
    }

    @Test
    @DisplayName("只有 LIS 表的 load_batch 是最左列——这正是其余 12 张必须补索引的原因")
    void onlyLisHasLoadBatchAsLeadingColumn() throws Exception {
        List<IndexDef> idx = parseIndexes();
        List<String> leading = idx.stream()
                .filter(i -> "load_batch".equalsIgnoreCase(i.firstColumn()))
                .map(IndexDef::table)
                .sorted()
                .distinct()
                .toList();

        assertEquals(List.of("stg_patient_info_lis_item"), leading,
                "按 DDL，load_batch 是最左列的索引只应有 LIS 那一个 idx_stg_lis_batch。"
                        + "若这里的清单变长，说明有人给别的 STG 表加了批号索引，"
                        + "应同步从 051_etl_batch_index.sql 里删掉对应条目；"
                        + "若变短，说明 LIS 的索引被删了，那是 008 里明确记录过的"
                        + "「分片抽取第一批就 Socket error」的成因。实际: " + leading);
    }

    @Test
    @DisplayName("其余 12 张 STG 表的唯一键都把 load_batch 放在第二列——用不上")
    void otherStgTablesPutLoadBatchSecond() throws Exception {
        List<IndexDef> idx = parseIndexes();
        List<String> stg = allStgTables();
        assertTrue(stg.size() >= 13, "STG 表应有 13 张，实际解析到 " + stg.size() + " 张");

        // 唯一键的完整列清单无法从单行正则稳妥拿到，这里只断言：
        // 除 LIS 外，没有任何索引以 load_batch 开头（上面那条已证），
        // 且每张 STG 表都有一个以 src_record_id 开头的唯一键。
        List<String> withSrcUniqueKey = idx.stream()
                .filter(i -> i.name().startsWith("uq_stg_"))
                .filter(i -> "src_record_id".equalsIgnoreCase(i.firstColumn()))
                .map(IndexDef::table)
                .sorted()
                .distinct()
                .toList();

        List<String> missing = new ArrayList<>(stg);
        missing.removeAll(withSrcUniqueKey);
        assertTrue(missing.isEmpty(),
                "这些 STG 表没有以 src_record_id 开头的唯一键：" + missing
                        + "。跨批重复自检（dupProbeSql）与 050 判据 5 都依赖它做前缀探测，"
                        + "缺了会让探测退化为全表扫。");
    }

    @Test
    @DisplayName("051 補丁必须覆盖每一张缺索引的 STG 表，且不重复补 LIS")
    void patchCoversEveryTableMissingTheIndex() throws Exception {
        String mysqlPatch = Files.readString(MYSQL_DIR.resolve(PATCH), StandardCharsets.UTF_8);

        List<IndexDef> idx = parseIndexes();
        List<String> alreadyCovered = idx.stream()
                .filter(i -> "load_batch".equalsIgnoreCase(i.firstColumn()))
                .map(IndexDef::table)
                .toList();

        List<String> stg = allStgTables();
        List<String> needPatch = new ArrayList<>(stg);
        needPatch.removeAll(alreadyCovered);

        List<String> notInPatch = needPatch.stream()
                .filter(t -> !mysqlPatch.contains(t))
                .sorted()
                .toList();

        assertTrue(notInPatch.isEmpty(),
                "以下 STG 表既没有 load_batch 索引、051 補丁里也没写：" + notInPatch
                        + "。方向 C 生效后它们每批要做 3 次全表扫。");

        // LIS 已有 idx_stg_lis_batch (load_batch, id)，重复建会报 Duplicate key name
        for (String covered : alreadyCovered) {
            Matcher m = Pattern.compile(
                    "CREATE INDEX[^;]*?ON\\s+[\\w.]*?" + Pattern.quote(covered) + "\\s*\\(",
                    Pattern.CASE_INSENSITIVE).matcher(mysqlPatch);
            assertFalse(m.find(),
                    "051 里不该再给 " + covered + " 建索引——它已有 load_batch 索引，"
                            + "重复执行会报 Duplicate key name");
        }
    }

    @Test
    @DisplayName("dm 与 mysql 两份 051 必须建同名同列的索引，否则现场只跑一份就会不一致")
    void dmAndMysqlPatchesAgree() throws Exception {
        String mysqlPatch = Files.readString(MYSQL_DIR.resolve(PATCH), StandardCharsets.UTF_8);
        String dmPatch = Files.readString(DM_DIR.resolve(PATCH), StandardCharsets.UTF_8);

        Pattern create = Pattern.compile(
                "CREATE INDEX\\s+(\\w+)\\s+ON\\s+[\\w.]*?(stg_\\w+)\\s*\\(\\s*([^)]*?)\\s*\\)",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

        List<String> mysqlIdx = new ArrayList<>();
        Matcher m1 = create.matcher(mysqlPatch);
        while (m1.find()) {
            mysqlIdx.add(m1.group(1) + "@" + m1.group(2) + "(" + m1.group(3).replaceAll("\\s+", "") + ")");
        }
        List<String> dmIdx = new ArrayList<>();
        Matcher m2 = create.matcher(dmPatch);
        while (m2.find()) {
            dmIdx.add(m2.group(1) + "@" + m2.group(2) + "(" + m2.group(3).replaceAll("\\s+", "") + ")");
        }

        assertFalse(mysqlIdx.isEmpty(), "mysql 版 051 里没解析到任何 CREATE INDEX");
        assertEquals(mysqlIdx, dmIdx,
                "两方言的 051 必须逐条对应。现场可能只执行其中一份，"
                        + "不同步会让两侧的表结构悄悄分叉（一侧走索引、一侧全表扫）。");
    }
}
