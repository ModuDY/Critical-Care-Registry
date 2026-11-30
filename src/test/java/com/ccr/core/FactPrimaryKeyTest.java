package com.ccr.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 事实表主键契约：<b>只含业务键，不含 {@code load_batch}</b>。
 *
 * <p><b>这个契约在 2026-11-05 反转了一次，原因必须写清楚：</b>
 *
 * <p>旧契约要求主键<b>包含</b> {@code load_batch}，理由是「换批号重跑时
 * 同一业务行会撞 {@code Duplicate entry}」。这个理由在当时成立——
 * 因为装载器只 {@code DELETE ... WHERE load_batch = ?}，旧批次的行没有被删。
 *
 * <p>但「让两批共存」本身就是错误的解法：它把冲突消除了，
 * 代价是<b>同一行数据在库里合法存在两份</b>。实测后果：
 * <pre>
 *   fact_score     总 1,130,878  业务键 570,827  → 重复 560,051（98%）
 *   fact_bloodgas  总   317,143  业务键 307,669  → 重复   9,474
 * </pre>
 * 不报错、不冲突、主键也不拦，只是查询时同一行被算两遍。
 * 而且<b>每批次内部都是干净的</b>，证明重复 100% 来自跨批次。
 *
 * <p><b>当前契约（本测试守的就是它）：</b>
 * <ol>
 *   <li>主键<b>只含业务键</b>，{@code load_batch} 退出唯一性判定
 *       → 重复写入当场撞键，从「静默污染」变成「可见错误」</li>
 *   <li>{@code load_batch} 仍保留为普通列（记录该行最近由哪个批次写入）</li>
 *   <li>装载器用按业务键的 {@code DELETE+INSERT} 实现幂等覆盖
 *       （达梦不支持 REPLACE INTO），不再依赖「先按批号删干净」</li>
 * </ol>
 *
 * <p><b>为什么改成扫描 DDL 的测试：</b>人工核对容易漏（历史上就漏过
 * {@code fact_lab} 和 {@code fact_observation}）。把约束交给测试，
 * 两侧 DDL 各一张事实表都被检查，新增事实表时自动纳入。
 */
@DisplayName("事实表主键契约")
class FactPrimaryKeyTest {

    /** 两侧 DDL 文件，两份都必须满足 */
    private static final List<String> DDL_FILES = List.of(
            "deploy/sql/mysql/005_p2_facts.sql",
            "deploy/sql/dm/005_p2_facts.sql");

    /** 这些表是事实表；DDL 里的其它对象不检查 */
    private static final List<String> FACT_TABLES = List.of(
            "fact_observation", "fact_lab", "fact_bloodgas", "fact_score",
            "fact_input", "fact_output");

    @Test
    @DisplayName("每个事实表的主键都不含 load_batch")
    void everyFactTablePkExcludesLoadBatch() throws Exception {
        List<String> problems = new ArrayList<>();
        for (String file : DDL_FILES) {
            String sql = Files.readString(Path.of(file));
            for (String table : FACT_TABLES) {
                String pk = primaryKeyOf(sql, table);
                if (pk == null) {
                    // 表可能不在这份文件里（如 fact_input 只在一侧有分区版）
                    continue;
                }
                if (pk.contains("load_batch")) {
                    problems.add(file + " 的 " + table + " 主键仍含 load_batch: " + pk);
                }
            }
        }
        assertTrue(problems.isEmpty(),
                "以下事实表主键含 load_batch，同一业务行会在不同批次里合法共存，"
                        + "于是重复变成静默污染（实测 fact_score 重复率 98%）：\n"
                        + String.join("\n", problems));
    }

    @Test
    @DisplayName("load_batch 仍作为普通列保留——用于追溯行由哪个批次写入")
    void loadBatchColumnRetained() throws Exception {
        // 主键去掉 load_batch 不等于删掉这一列。它仍有价值：
        // 「这行数据是哪次装载写进来的」是排查问题的第一条线索。
        // 本测试防止有人把「从主键移除」误做成「从表移除」。
        List<String> problems = new ArrayList<>();
        for (String file : DDL_FILES) {
            String sql = Files.readString(Path.of(file));
            for (String table : FACT_TABLES) {
                if (sql.indexOf("CREATE TABLE zing_ccr_db_prod." + table) < 0) {
                    continue;
                }
                String body = tableBody(sql, table);
                if (!body.contains("load_batch")) {
                    problems.add(file + " 的 " + table + " 缺少 load_batch 列");
                }
            }
        }
        assertTrue(problems.isEmpty(),
                "以下事实表把 load_batch 整列删掉了，应只从主键移除、保留为普通列：\n"
                        + String.join("\n", problems));
    }

    @Test
    @DisplayName("业务键列必须完整——自增主键方案已被实测否决，不得回退")
    void businessKeyColumnsPreserved() throws Exception {
        // 曾试过把自增列做主键、业务键降为唯一索引。用真实 item_time 实测：
        //   分区+复合主键 2,024 ms / 不分区+自增主键 1,770 ms —— 只快 12%，
        // 而放弃时间分区对「按年份清理/查询」是实质损失，故保持复合主键。
        // 这个测试防止有人再按「快 3.3 倍」的旧结论（那是假数据测出的）去改。
        String mysql = Files.readString(Path.of(DDL_FILES.get(0)));
        String obsPk = primaryKeyOf(mysql, "fact_observation");
        assertTrue(obsPk != null && obsPk.contains("item_time"),
                "fact_observation 主键必须含 item_time（它同时是分区列）");
        assertFalse(mysql.contains("row_id BIGINT NOT NULL AUTO_INCREMENT"),
                "不得用自增列做主键：实测在真实跨分区数据下只快 12%，"
                        + "不值得放弃时间分区");
    }

    @Test
    @DisplayName("每张事实表都有独立的 load_batch 索引——追溯与按批次清理都要用它")
    void everyFactTableHasBatchIndex() throws Exception {
        // load_batch 已退出主键（见类注释），所以它现在【完全没有】索引覆盖，
        // 若不加独立索引，`WHERE load_batch = ?` 会退化为全表扫描。
        // 实测旧形态（在主键末列）时 6.5 万行扫 1,976 ms；
        // 而 fact_observation 是 1,812 万行的落点，全表扫会白等几十分钟。
        //
        // 用途有两处：① 排查「这行是哪个批次写的」；② 按批次清理/隔离。
        // 这一列区分度极低（通常只有一两个批号），索引本身很小，
        // 对插入的额外代价远小于它解决的全表扫描代价。
        List<String> problems = new ArrayList<>();
        for (String file : DDL_FILES) {
            String sql = Files.readString(Path.of(file));
            sql = sql.replaceAll("(?m)^\\s*--.*$", "");
            for (String table : FACT_TABLES) {
                if (sql.indexOf("CREATE TABLE zing_ccr_db_prod." + table) < 0) {
                    continue;
                }
                // 两种写法都要认：MySQL 写在表内的 KEY/INDEX，
                // DM 用表外的 CREATE INDEX —— 只看表定义会把 DM 侧误判为缺失。
                boolean inTable = Pattern.compile(
                        "(KEY|INDEX)\\s+\\S+\\s*\\(load_batch",
                        Pattern.CASE_INSENSITIVE).matcher(tableBody(sql, table)).find();
                boolean standalone = Pattern.compile(
                        "CREATE\\s+INDEX\\s+\\S+\\s+ON\\s+zing_ccr_db_prod\\." + table
                                + "\\s*\\(load_batch",
                        Pattern.CASE_INSENSITIVE).matcher(sql).find();
                if (!inTable && !standalone) {
                    problems.add(file + " 的 " + table + " 缺独立 load_batch 索引");
                }
            }
        }
        assertTrue(problems.isEmpty(),
                "以下事实表缺 load_batch 索引，按批号清理会全表扫描：\n"
                        + String.join("\n", problems));
    }

    /** 取某张表在 DDL 里的完整定义（到下一个 CREATE TABLE 为止），已去注释 */
    private static String tableBody(String sql, String table) {
        int start = sql.indexOf("CREATE TABLE zing_ccr_db_prod." + table);
        int end = sql.indexOf("CREATE TABLE", start + 10);
        String body = end > 0 ? sql.substring(start, end) : sql.substring(start);
        return body.replaceAll("(?m)^\\s*--.*$", "");
    }

    /**
     * 取出指定表的主键列清单（小写、逗号分隔）。
     * 支持两种写法：{@code PRIMARY KEY (...)} 与 {@code CONSTRAINT pk_x PRIMARY KEY (...)}。
     */
    private static String primaryKeyOf(String sql, String table) {
        int start = sql.indexOf("CREATE TABLE zing_ccr_db_prod." + table);
        if (start < 0) {
            return null;
        }
        // 表的定义到下一个 CREATE TABLE 或文件结束
        int end = sql.indexOf("CREATE TABLE", start + 10);
        String body = end > 0 ? sql.substring(start, end) : sql.substring(start);
        // 去掉注释行，避免注释里的示例被误匹配
        body = body.replaceAll("(?m)^\\s*--.*$", "");

        Matcher m = Pattern.compile(
                "PRIMARY KEY\\s*\\(([^)]*)\\)", Pattern.CASE_INSENSITIVE).matcher(body);
        if (!m.find()) {
            return null;
        }
        return m.group(1).replaceAll("\\s+", " ").trim().toLowerCase();
    }
}
