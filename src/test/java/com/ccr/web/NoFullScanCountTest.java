package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 页面查询侧「不许扫千万级表」的守护。
 *
 * <p><b>为什么这组用例必须存在：</b>项目已经在<b>工具层</b>立过这条规则——
 * {@code ProdGuard} 的第 3 条硬规则写着「禁止 {@code COUNT(*)} 扫千万级表，
 * 用 {@code SELECT 1 ... LIMIT 1} 判断有没有」。但护栏只拦住了装载工具，
 * <b>没拦住查询</b>：{@code ResearchQueryService} 一直在对
 * {@code fact_observation} 做 {@code COUNT(*)}。
 *
 * <p>危害是可量化的：该表装满后 1,700 万行、8 GB，而院方 MariaDB 实例的
 * {@code innodb_buffer_pool_size} 仅 128 MB。一次 COUNT 要把索引页逐页从磁盘读入，
 * 每打开一次首页付一次这个代价——与 2026-11-01 那次「装载拖垮科室」同一个物理原因，
 * 只是伤害从写换到了读。
 *
 * <p>所以这条约束要同时钉在两个地方：工具层（{@code ProdGuardCoverageTest}）
 * 与查询层（本类）。只钉一处，另一处就会慢慢长回去。
 */
class NoFullScanCountTest {

    private static final Path SERVICE = Path.of(
            "src/main/java/com/ccr/web/ResearchQueryService.java");

    /** 唯一的例外：它是这次改造的产物，内部封装了「先读快照、读不到才 COUNT」 */
    private static final String SNAPSHOT_FALLBACK_METHOD = "observationCount";

    @Test
    @DisplayName("不得对 fact_observation 执行 COUNT(*)，回退也只许出现在一个方法里")
    void noCountStarOnObservation() throws Exception {
        String code = stripComments(Files.readString(SERVICE, StandardCharsets.UTF_8));

        // 允许唯一的回退：observationCount 内部「快照读不到才 COUNT」。
        // 把它的方法体摘掉后再检查，其余任何位置出现全表计数都算违规。
        String withoutFallback = removeMethod(code, SNAPSHOT_FALLBACK_METHOD);

        assertFalse(withoutFallback.contains("COUNT(*) FROM \" + db + \".fact_observation"),
                "除 observationCount 的回退分支外，任何地方都不得对 fact_observation 做 "
                        + "COUNT(*)：8 GB 表 / 128 MB buffer pool，每次首页刷新都要读盘扫全表");
    }

    /**
     * 摘掉指定方法的方法体（含签名行与方法体的花括号区间）。
     *
     * <p>用于「只允许一处例外」这类断言：把例外抠出去，剩下的部分必须干净。
     * 用大括号计数而不是正则，因为方法体里嵌套着 if / try 的花括号。
     */
    private static String removeMethod(String code, String methodName) {
        int at = code.indexOf("private long " + methodName);
        if (at < 0) {
            return code;
        }
        int braceStart = code.indexOf('{', at);
        if (braceStart < 0) {
            return code;
        }
        int depth = 0;
        for (int i = braceStart; i < code.length(); i++) {
            char ch = code.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return code.substring(0, at) + code.substring(i + 1);
                }
            }
        }
        return code;
    }

    @Test
    @DisplayName("存在性判断必须用 LIMIT 1 而不是 COUNT(*) == 0")
    void existenceCheckUsesLimitOne() throws Exception {
        String code = stripComments(Files.readString(SERVICE, StandardCharsets.UTF_8));

        assertTrue(code.contains("SELECT 1 FROM \" + db + \".fact_observation")
                        || code.contains("SELECT 1 AS one FROM \" + db"),
                "「有没有观测数据」应用 SELECT 1 ... LIMIT 1，"
                        + "它拿到第一行就能停；COUNT(*) 必须扫完");
    }

    @Test
    @DisplayName("observationCount 必须是唯一入口，且真的先读快照")
    void snapshotIsPreferredOverCount() throws Exception {
        String code = Files.readString(SERVICE, StandardCharsets.UTF_8);

        int methodAt = code.indexOf("private long " + SNAPSHOT_FALLBACK_METHOD);
        assertTrue(methodAt > 0, "应有 " + SNAPSHOT_FALLBACK_METHOD + " 封装读数逻辑");

        String body = code.substring(methodAt,
                Math.min(code.length(), methodAt + 1200));
        int snapshotAt = body.indexOf("readLatest");
        int countAt = body.indexOf("COUNT(*)");

        assertTrue(snapshotAt > 0, "必须先尝试读统计快照");
        assertTrue(countAt > snapshotAt,
                "COUNT(*) 只能作为快照缺失时的回退，且必须排在读快照之后");
    }

    @Test
    @DisplayName("回退路径必须留 WARN——否则「页面变慢」无从解释")
    void fallbackIsLoud() throws Exception {
        String code = Files.readString(SERVICE, StandardCharsets.UTF_8);
        int warnAt = code.indexOf("回退到直接 COUNT");
        assertTrue(warnAt > 0,
                "快照缺失时要打日志说明原因（缺 012 脚本），"
                        + "否则运维只看到「首页很慢」却查不出为什么");
        assertTrue(code.substring(Math.max(0, warnAt - 200), warnAt).contains("log.warn")
                        || code.substring(warnAt, Math.min(code.length(), warnAt + 300))
                                .contains("log.warn"),
                "该提示必须是 WARN 级别");
    }

    /**
     * 剥掉注释后再判断。
     *
     * <p>必须剥：本类的注释里会引用被禁止的写法作为反例，
     * 不剥就会把自己的说明文字判成违规——这类假失败会让人开始怀疑测试本身。
     */
    private static String stripComments(String src) {
        return src.lines()
                .filter(l -> {
                    String t = l.trim();
                    return !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*");
                })
                .reduce("", (a, b) -> a + "\n" + b);
    }
}
