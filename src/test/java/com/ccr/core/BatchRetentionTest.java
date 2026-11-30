package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「装载成功后清理其它批次」的契约。
 *
 * <p><b>【2026-11-05 第二次修订：清理必须限定在全量批次】</b>
 *
 * <p>本测试最初是为了修跨批次重复：批号按日期生成，装载器只删本批，
 * 事实表主键当时含 {@code load_batch}，两批静默共存。实测
 * {@code fact_score} 1,130,878 行 / 业务键 570,827 → 重复 98%。
 *
 * <p>但那个阶段的结论现在<b>只对全量批次成立</b>。主键改为「只含业务键」
 * 且装载改为按业务键的 {@code DELETE+INSERT} 幂等覆盖之后
 * （达梦不支持 REPLACE INTO），跨批重复从结构上不再可能；
 * 而 STG 改增量之后，事实层只按 {@code load_batch = ?} 读本批——
 * 「本批增量 + 删光其它批次」会把历史真实行整段抹掉，且两侧对账都显示通过。
 *
 * <p>实测证据（A 院 2026-11-05，两批业务键完全不重叠）：
 * <pre>
 *   fact_score  prod-20261101 = 570,540 行（2023-08 ~ 2026-11 历史）
 *               full-20261101 =     287 行（当天）
 * </pre>
 * 以任一批为 keepBatch 清理都会丢掉另一支。
 *
 * <p><b>本测试的边界：</b>纯源码/逻辑约束，不连库。它保证
 * ①空批号保护、②增量批次闸门、③三前提顺序、④装载器都接入 不被破坏；
 * 真实 DELETE 的效果需要真库验证。
 */
class BatchRetentionTest {

    private static final Path RETAIN =
            Path.of("src/main/java/com/ccr/core/BatchRetention.java");
    private static final Path CORE_DIR = Path.of("src/main/java/com/ccr/core");

    private static String read(Path p) throws Exception {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("空批号必须被拦住，否则 load_batch <> '' 会删光全表")
    void blankBatchIsRejected() throws Exception {
        String code = read(RETAIN);
        assertTrue(code.contains("keepBatch == null || keepBatch.isBlank()"),
                "必须挡住空批号：空批号的 DELETE 条件是 load_batch <> ''，会清空整张表");
        assertTrue(code.contains("跳过"),
                "跳过时要说清楚原因，否则运维不知道为什么没清理");
        assertTrue(code.contains("load_batch <> ?"),
                "清理语义 = 删掉除本批之外的所有批次");
    }

    @Test
    @DisplayName("增量批次绝不能清理旧批次——那会删掉历史真实行")
    void incrementalBatchMustNotPurge() throws Exception {
        String code = read(RETAIN);

        // 这是本次修复的核心闸门：非全量批次直接返回，不执行 DELETE。
        assertTrue(code.contains("if (!isFullBatch(keepBatch))"),
                "必须在执行 DELETE 前判断批次是否全量；"
                        + "缺这道闸时，增量批会把上一批及更早的真实行整体删掉，"
                        + "而两侧对账都显示通过、没有任何告警");
        assertTrue(code.contains("return 0;"),
                "增量批应直接返回 0（未删除任何行）");

        // 闸门必须出现在 DELETE 之前——顺序反了就失去保护意义。
        int gate = code.indexOf("if (!isFullBatch(keepBatch))");
        int delete = code.indexOf("DELETE FROM " + "\" + target");
        assertTrue(gate > 0 && delete > gate,
                "全量批次闸门必须位于 DELETE 语句之前");
    }

    @Test
    @DisplayName("全量批次的判定用显式前缀，不做行数推断")
    void fullBatchDetectionByPrefix() {
        // 运维约定：手工全量用 full-/prod- 前缀，日常调度批号是纯 yyyyMMdd。
        assertTrue(BatchRetention.isFullBatch("full-20261101"),
                "full- 前缀是运维显式声明的全量批，必须识别");
        assertTrue(BatchRetention.isFullBatch("prod-20261101"),
                "prod- 前缀同样是全量批（FullFactLoadE2E 用的就是它）");
        assertTrue(BatchRetention.isFullBatch("FULL-20261101"),
                "前缀判定应大小写不敏感，避免运维换大小写就失效");

        // 日常增量批必须一律不识别——误判成全会导致删历史。
        assertFalse(BatchRetention.isFullBatch("20261101"),
                "纯日期批号是增量批，绝不能当成全量");
        assertFalse(BatchRetention.isFullBatch("20261101@s0"),
                "LIS 分片批号（带 @s0 后缀）也是增量批");
        assertFalse(BatchRetention.isFullBatch(null),
                "null 必须当作非全量（保守跳过清理）");
        assertFalse(BatchRetention.isFullBatch(""),
                "空批号在进入本方法前已被拦，这里也必须给出非全量判定");
    }

    @Test
    @DisplayName("清理失败不得抛异常，否则已成功的装载会被标记为失败")
    void purgeFailureDoesNotThrow() throws Exception {
        String code = read(RETAIN);
        assertTrue(code.contains("catch (SQLException"),
                "必须捕获清理失败——它不该影响装载结论");
        assertFalse(code.contains("throw e"),
                "清理失败若抛出，会把一个已经装好的任务标记失败；"
                        + "运维重跑又生成新批次，把影响面扩大");
    }

    @Test
    @DisplayName("六个事实表装载器都要接入清理，且必须在对账通过后")
    void allFactLoadersPurgeAfterBalance() throws Exception {
        // 表名 -> 装载器文件名
        String[][] loaders = {
                {"fact_score", "FactScoreLoader.java"},
                {"fact_bloodgas", "FactBloodgasLoader.java"},
                {"fact_lab", "FactLabLoader.java"},
                {"fact_observation", "FactObservationLoader.java"},
                {"fact_medication", "FactMedicationLoader.java"},
        };
        for (String[] l : loaders) {
            String code = read(CORE_DIR.resolve(l[1]));
            assertTrue(code.contains("BatchRetention.purgeOtherBatches"),
                    l[1] + " 未接入旧批次清理；全量重载后旧批次会残留");
            // 三前提：必须有 loaded>0 与 balanced() 的前置判断
            assertTrue(code.contains("tally.loaded > 0 && rec.balanced()"),
                    l[1] + " 缺少三前提判断（loaded>0 且对账通过）。"
                            + "空装载时清理会把这个变量在库里彻底清空；"
                            + "对账不过时清理会毁掉唯一可回退的底。");
        }

        // 出入量走共享父类，必须用 factTable() 而不是写死表名
        String io = read(CORE_DIR.resolve("FactIoLoader.java"));
        assertTrue(io.contains("BatchRetention.purgeOtherBatches(c, db, factTable(),"),
                "FactIoLoader 被 fact_input/fact_output 复用，必须用 factTable()；"
                        + "写死表名会让另一个方向的旧批次永远清不掉");
    }

    @Test
    @DisplayName("防回归：类注释不得再宣称「事实层每次全量映射」")
    void classDocMustNotClaimFullRemap() throws Exception {
        String code = read(RETAIN);
        // 那句话是本次数据丢失风险的根源：事实层其实是按 load_batch=?
        // 只读本批。若它被改回来，会再次为「增量批删历史」提供错误依据。
        assertFalse(code.contains("事实层每次仍从 STG 全量映射"),
                "该前提已被证伪（事实层按 load_batch=? 只读本批）；"
                        + "注释若恢复这句话，会再次为增量批清理提供错误依据");
    }
}
