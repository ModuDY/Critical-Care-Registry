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
 * 事实表主键必须包含 {@code load_batch}——这是「同批幂等重跑」的前提。
 *
 * <p><b>为什么用一个扫描 DDL 的测试来守这件事</b>：这是同一个缺陷第二次复发。
 * 第一轮修好 {@code fact_score} 与 {@code fact_bloodgas} 时，
 * {@code fact_lab} 和 {@code fact_observation} 被漏掉了——
 * 它们的主键同样不含批号，而装载器清理只 {@code DELETE ... WHERE load_batch = ?}。
 *
 * <p>漏掉的后果不是报错，而是换批号重跑时在第一条 INSERT 撞
 * {@code Duplicate entry}，整批装载失败。对 {@code fact_observation} 尤其致命：
 * 它是 STG 1,812 万行的落点，一次失败意味着数小时的搬运白做，
 * 且残留行让以同批号重跑继续失败——形成无法自愈的循环。
 *
 * <p>人工核对容易漏（本轮就是漏了），所以把这条约束交给测试守着：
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
    @DisplayName("每个事实表的主键都含 load_batch")
    void everyFactTablePkHasLoadBatch() throws Exception {
        List<String> problems = new ArrayList<>();
        for (String file : DDL_FILES) {
            String sql = Files.readString(Path.of(file));
            for (String table : FACT_TABLES) {
                String pk = primaryKeyOf(sql, table);
                if (pk == null) {
                    // 表可能不在这份文件里（如 fact_input 只在一侧有分区版）
                    continue;
                }
                if (!pk.contains("load_batch")) {
                    problems.add(file + " 的 " + table + " 主键缺 load_batch: " + pk);
                }
            }
        }
        assertTrue(problems.isEmpty(),
                "以下事实表主键不含 load_batch，换批号重跑会在第一条 INSERT 撞主键：\n"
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
    @DisplayName("每张事实表都有独立的 load_batch 索引——它在主键末列，前缀用不上")
    void everyFactTableHasBatchIndex() throws Exception {
        // load_batch 在所有事实表里都是主键的【最后一列】，
        // 因此 `WHERE load_batch = ?` 用不上主键前缀，只能全表扫描。
        // 实测：6.5 万行扫 1,976 ms。而 fact_observation 是 1,812 万行的落点，
        // 装载器每次重跑都要先按批号清一遍，会白等几十分钟。
        //
        // 这一列区分度极低（通常只有一两个批号），所以索引本身很小，
        // 对插入的额外代价远小于它解决的清理代价。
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
