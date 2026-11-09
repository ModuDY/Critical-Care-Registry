package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * STG 建表脚本的守护测试（任务 T2.5）。
 * <p>
 * 这里守的不是语法，而是三条**来自实测、容易被后来的修改无意推翻**的结论：
 * <ol>
 *   <li>取 {@code _record} 不取 {@code _history}。两者 id 交集为 0，看着互补，
 *       实测却是「history = record 当前值 + 被改写前的旧值」。若有人据"行数更多"改取
 *       history，会在同一时点拿到两个值，统计重复计数且不报错。</li>
 *   <li>STG 必须有 {@code id} 代理主键（命名规范 §3.1）。</li>
 *   <li>两侧列定义必须逐列一致，只允许方言写法差异。</li>
 * </ol>
 */
class StgScriptTest {

    private static final Path DM_DIR = Paths.get("deploy/sql/dm");
    private static final Path MY_DIR = Paths.get("deploy/sql/mysql");

    /**
     * STG 脚本：007–009 与 025。
     * <p>
     * 010（文书评分）暂未列入：它引入的 stg_doc_record_score 由
     * {@code StgMappingTest} 的另一套断言守护，本类只覆盖最初的三张主表与诊断表。
     */
    private static final String[] STG_FILES = {
            "007_stg_events.sql",
            "008_stg_pipeline_lab.sql",
            "009_stg_advice_tube_patient.sql",
            "025_stg_diagnosis.sql"
    };

    private static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    /** 收集脚本里所有 CREATE TABLE 的表名 */
    private static Set<String> tableNames(String sql) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = Pattern.compile("(?im)^\\s*CREATE\\s+TABLE\\s+\\S+\\.(\\w+)\\s*\\(").matcher(sql);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    @Test
    @DisplayName("两侧 STG 表集合必须一致——少一张就是某侧漏建，T3 会以「表不存在」失败")
    void bothDialectsDefineSameTables() throws IOException {
        Set<String> dm = new LinkedHashSet<>();
        Set<String> my = new LinkedHashSet<>();
        for (String f : STG_FILES) {
            dm.addAll(tableNames(read(DM_DIR.resolve(f))));
            my.addAll(tableNames(read(MY_DIR.resolve(f))));
        }
        assertFalse(dm.isEmpty(), "DM 侧未解析到任何 STG 表，脚本可能改名或格式变动");
        assertEquals(dm, my, "两侧 STG 表集合不一致：仅 DM 有 " + diff(dm, my)
                + "，仅 MySQL 有 " + diff(my, dm));
    }

    private static String diff(Set<String> a, Set<String> b) {
        List<String> only = new ArrayList<>(a);
        only.removeAll(b);
        return only.isEmpty() ? "（无）" : String.join(", ", only);
    }

    @Test
    @DisplayName("STG 表名必须以 stg_ 开头，且不得出现 stg_patient_patient_ 这种双前缀")
    void stgTableNamesFollowNamingRule() throws IOException {
        for (String f : STG_FILES) {
            for (String t : tableNames(read(DM_DIR.resolve(f)))) {
                assertTrue(t.startsWith("stg_"), t + " 未以 stg_ 开头（命名规范 §2.3）");
                // 规范 §2.3 的规则是「stg_ + 源表名去掉一个 patient_ 前缀」，
                // 直接拼接会得到 stg_patient_patient_info 这类冗余名。
                assertFalse(t.startsWith("stg_patient_patient_"),
                        t + " 出现双 patient_ 前缀，应按规范去掉一个");
                // 日期不得入表名（规范 §2.4）
                assertFalse(t.matches(".*_\\d{4}$"),
                        t + " 表名带年份，版本应靠算法版本列而非表名");
            }
        }
    }

    @Test
    @DisplayName("不得引用 _history 源表——取它会让同一时点重复计数")
    void neverReferencesHistorySource() throws IOException {
        // 这是本文件最重要的一条断言。
        // _history 与 _record 的 id 交集为 0，行数还更多，极易被误选；
        // 但实测（CRRT 单张上机单）_history = record 全部当前值 + 旧值，
        // 取它等于把同一时点的旧值当成另一条观测。
        for (String f : STG_FILES) {
            String dm = read(DM_DIR.resolve(f));
            String my = read(MY_DIR.resolve(f));
            for (String sql : new String[]{dm, my}) {
                // 允许出现在注释里讲清理由，只禁止出现在 CREATE TABLE 的目标表位置上
                assertFalse(
                        Pattern.compile("(?im)^\\s*CREATE\\s+TABLE\\s+\\S+\\.stg_[\\w_]+[^;]*?from\\s+\\w+_history")
                                .matcher(sql).find(),
                        f + " 的建表语句引用了 _history 源表");
            }
            // 更直接的一条：STG 表名本身不得带 history
            for (String t : tableNames(dm)) {
                assertFalse(t.contains("history"),
                        t + " 是 history 表；STG 只映射 _record 当前值");
            }
        }
    }

    @Test
    @DisplayName("每张 STG 表都必须有 id 代理主键（fact_* 才允许复合键）")
    void everyStgTableHasSurrogateKey() throws IOException {
        for (String f : STG_FILES) {
            String sql = read(DM_DIR.resolve(f));
            for (String t : tableNames(sql)) {
                Pattern pk = Pattern.compile("(?i)CONSTRAINT\\s+pk_" + Pattern.quote(t)
                        + "\\s+PRIMARY\\s+KEY\\s*\\(\\s*id\\s*\\)");
                assertTrue(pk.matcher(sql).find(),
                        t + " 缺少 PRIMARY KEY (id)；命名规范 §3.1 要求 stg_* 必须有代理主键");
            }
        }
    }

    @Test
    @DisplayName("每张 STG 表都要有 (src_record_id, load_batch) 唯一键——重跑幂等的唯一依据")
    void everyStgTableHasIdempotentKey() throws IOException {
        for (String f : STG_FILES) {
            for (Path dir : new Path[]{DM_DIR, MY_DIR}) {
                String sql = read(dir.resolve(f));
                for (String t : tableNames(sql)) {
                    // 索引名允许缩写（uq_stg_observe_src 而非 uq_stg_observe_module_item_record），
                    // 但必须能定位到这张表：MySQL 的 UNIQUE KEY 写在表内，
                    // DM 的 UNIQUE INDEX 是独立语句且带 ON 表名。
                    // 因此分两种匹配，而不是硬编码索引名全长。
                    String cols = "\\(\\s*src_record_id\\s*,\\s*load_batch\\s*\\)";
                    Matcher inline = Pattern.compile(
                            "(?i)UNIQUE\\s+KEY\\s+uq_[\\w_]+\\s*" + cols).matcher(tableBody(sql, t));
                    Matcher standalone = Pattern.compile(
                            "(?i)UNIQUE\\s+INDEX\\s+uq_[\\w_]+\\s+ON\\s+\\S+\\." + Pattern.quote(t)
                                    + "\\s*" + cols).matcher(sql);
                    assertTrue(inline.find() || standalone.find(),
                            dir.getFileName() + "/" + t + " 缺少 (src_record_id, load_batch) 唯一键；"
                                    + "没有它，同批重跑会写出重复行，而 ETL 的幂等承诺就落空了");
                }
            }
        }
    }

    /** 取某张表的建表语句正文（从 CREATE TABLE 到匹配的右括号） */
    private static String tableBody(String sql, String table) {
        Matcher m = Pattern.compile(
                "(?is)CREATE\\s+TABLE\\s+\\S+\\." + Pattern.quote(table) + "\\s*\\(").matcher(sql);
        if (!m.find()) {
            return "";
        }
        int start = m.end();
        int depth = 1;
        int i = start;
        while (i < sql.length() && depth > 0) {
            char c = sql.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            i++;
        }
        return sql.substring(start, Math.min(i, sql.length()));
    }

    @Test
    @DisplayName("时间列一律 TIMESTAMP，唯一例外是 birth_time 必须 DATETIME（实测 82.5% 患者越界）")
    void timeColumnsAreTimestamp() throws IOException {
        // 两侧必须都写 TIMESTAMP：DM 的 DATETIME 精度与 MySQL 不同，
        // 混用会让「同一时点」在两侧比较时出现毫秒级差异。
        //
        // 只查非注释行。第一版没排除注释，结果文件头「源 datetime 转 TIMESTAMP」
        // 这句说明本身触发了断言——把一条正确的文档说明判成了缺陷。
        // 注释里出现源类型名是必要的（不写清来源就没法核对映射），不能为过测试删掉。
        //
        // 【唯一例外：birth_time 必须 DATETIME】
        // MySQL/MariaDB 的 TIMESTAMP 范围是 1970-01-01 ~ 2038-01-19。
        // 实测 A 院 patient_info 6,623 人里 5,467 人（82.5%）出生于 1970 年前，
        // 最早 1922-08-19。用 TIMESTAMP 存出生日期，第一次全量抽取就报
        //   1292 Incorrect datetime value: '1950-04-02 00:00:00'
        // 整批失败——这不是边缘数据，是 ICU 患者的主路径。
        // 因此 MySQL 侧允许且要求 birth_time 用 DATETIME；DM 侧 TIMESTAMP 本身
        // 支持 1922 年，保持 TIMESTAMP 即可。
        for (String f : STG_FILES) {
            for (Path dir : new Path[]{DM_DIR, MY_DIR}) {
                String sql = stripComments(read(dir.resolve(f)));
                // 去掉 birth_time 那一行后再检查，其余时间列不得出现 DATETIME
                String withoutBirth = sql.replaceAll(
                        "(?im)^\\s*birth_time\\s+DATETIME[^,\\n]*[,]?", "");
                assertFalse(Pattern.compile("(?i)\\bDATETIME\\b").matcher(withoutBirth).find(),
                        dir.getFileName() + "/" + f + " 使用了 DATETIME，STG 时间列统一用 TIMESTAMP"
                                + "（唯一例外 birth_time：TIMESTAMP 存不下 1970 年前的生日）");
            }
        }
    }

    @Test
    @DisplayName("MySQL 侧 birth_time 必须是 DATETIME——TIMESTAMP 下界 1970，实测 82.5% 患者越界")
    void mysqlBirthTimeIsDatetime() throws IOException {
        String sql = stripComments(read(MY_DIR.resolve("009_stg_advice_tube_patient.sql")));
        assertTrue(Pattern.compile("(?im)^\\s*birth_time\\s+DATETIME").matcher(sql).find(),
                "MySQL 侧 birth_time 必须声明为 DATETIME。实测 6,623 名患者中 5,467 人"
                        + "（82.5%）出生于 1970 年前，用 TIMESTAMP 会导致抽取整批报 1292 失败。"
                        + "这不是边缘情况——排除掉就等于把绝大多数老年 ICU 患者拒之门外");
    }

    /** 去掉 -- 行注释与块注释，只保留可执行部分 */
    private static String stripComments(String sql) {
        return sql.replaceAll("(?m)--.*$", "")
                .replaceAll("(?s)/\\*.*?\\*/", "");
    }

    @Test
    @DisplayName("STG 不得出现患者姓名等直接标识列——隐私红线从一开始就守住")
    void noDirectIdentifiers() throws IOException {
        // patient_info 有 123 列，其中姓名类字段一旦进了 STG，
        // 后面每层都要靠纪律记得别带出去。更稳的做法是压根不搬。
        String[] forbidden = {"patient_name", "person_name", "id_card", "identity_no",
                "phone", "mobile", "telephone", "address", "contact_"};
        for (String f : STG_FILES) {
            String sql = read(DM_DIR.resolve(f)).toLowerCase();
            for (String bad : forbidden) {
                assertFalse(Pattern.compile("(?m)^\\s*" + bad + "\\w*\\s+(?:VAR)?CHAR")
                                .matcher(sql).find(),
                        f + " 含直接标识列 " + bad + "；这类列不得进入 STG");
            }
        }
    }
}
