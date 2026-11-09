package com.ccr.core;

import com.ccr.web.stats.Table1Variables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「Table 1 读的列，装载器必须真的写过」。
 *
 * <p><b>这条守的是一次真实事故。</b>{@code dim_stay} 建表时有
 * {@code is_planned CHAR(1) DEFAULT '0'}，而 {@code CoreDimLoader} 的 INSERT
 * 列清单里从来没有它。于是 6,623 行的 {@code is_planned} 全是默认值 0，
 * Table 1 显示「计划入科：非计划 100.0%，SMD 0.000」——一行一类别、
 * 检验因零方差静默跳过，报表上没有任何异常信号。
 *
 * <p>这类错误靠人工审查极难发现：<b>SQL 完全合法、类型完全匹配、数字长得像真的</b>。
 * 唯一能机械判定的判据是「查询引用的列名，是否在装载器的写入清单里」。
 * 把清单抽成 {@link CoreDimLoader#STAY_INSERT_COLUMNS} 之后，
 * 这个比对就变成了一个纯字符串操作，可以每次构建都跑。
 *
 * <p>它不检查列是否有值（那需要真库），只检查「有没有可能被写过」——
 * 恰恰是默认值冒充观察值的那个缺口。
 */
class DimStayColumnAlignmentTest {

    /** 匹配变量 SQL 里的 {@code s.xxx}（dim_stay 限定名）；不会误配 {@code sofa.xxx} */
    private static final Pattern STAY_COLUMN = Pattern.compile("\\bs\\.([a-z_0-9]+)");

    @Test
    @DisplayName("Table 1 引用的每个 s. 列，必须出现在 dim_stay 的写入列清单里")
    void everyReferencedStayColumnIsWritten() {
        List<String> written = CoreDimLoader.STAY_INSERT_COLUMNS;
        List<String> missing = new ArrayList<>();
        for (Table1Variables.Variable v : Table1Variables.all()) {
            Matcher m = STAY_COLUMN.matcher(v.sql());
            while (m.find()) {
                String col = m.group(1);
                // s.id 是主键，由数据库生成，不在 INSERT 清单里
                if ("id".equals(col)) {
                    continue;
                }
                if (!written.contains(col)) {
                    missing.add(v.key() + " -> s." + col);
                }
            }
        }
        assertTrue(missing.isEmpty(),
                "以下变量引用了 dim_stay 上装载器从未写入的列：" + missing
                        + "。这些列取到的是建表默认值（例如 DEFAULT '0'），"
                        + "在报表上会呈现为「全部处于某一类别」的假发现。"
                        + "处置：要么让 CoreDimLoader 真的写这一列，要么从注册表移除该行");
    }

    @Test
    @DisplayName("写入列清单里不得出现两列「从不写入、却有默认值」的旧成员")
    void fabricatedFlagColumnsAreNotTreatedAsWritten() {
        // 反向锁定：若有人为了「让 alignment 通过」把 is_planned 加进清单，
        // 那就必须在 VALUES 里给真实值——本条提醒不要用「加进清单」蒙过关。
        assertFalse(CoreDimLoader.STAY_INSERT_COLUMNS.contains("is_planned"),
                "is_planned 没有数据来源，把它加进写入清单只会把默认值换个位置");
        assertFalse(CoreDimLoader.STAY_INSERT_COLUMNS.contains("is_readmit_48h"),
                "is_readmit_48h 同上，无数据来源");
    }

    @Test
    @DisplayName("INSERT 语句必须由常量拼出，不能在别处另抄一份列清单")
    void insertIsBuiltFromTheConstant() throws Exception {
        String src = Files.readString(
                Path.of("src/main/java/com/ccr/core/CoreDimLoader.java"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("STAY_INSERT_COLUMNS"),
                "INSERT 未使用 STAY_INSERT_COLUMNS 常量——两条清单会各自漂移");
        assertFalse(src.contains("(patient_id, encounter_id, ward_code, ward_name,"),
                "发现手写的列清单残留，说明有人绕过常量直接拼 INSERT");
    }
}
