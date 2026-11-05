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
 * <p><b>为什么需要（2026-11-05 真库实测）：</b>
 * 批号按日期生成（{@code yyyyMMdd}），而各装载器只
 * {@code DELETE ... WHERE load_batch = ?}（删本批）。换批号重跑时
 * 旧批次原地不动，事实表主键含 {@code load_batch}，两批<b>静默共存</b>：
 * 不报错、不冲突，只是查询时同一行被算两遍。
 *
 * <pre>
 *   fact_score     总 1,130,878  业务键 570,827  → 重复 560,051（98%）
 *   fact_bloodgas  总   317,143  业务键 307,669  → 重复   9,474
 * </pre>
 *
 * 且每批次<b>内部</b>行数 = 业务键数，说明重复 100% 来自跨批次。
 *
 * <p><b>本测试的边界：</b>纯源码/逻辑约束，不连库。它保证
 * ①空批号保护、②三前提顺序、③六个事实表都接上清理 不被后续改动破坏；
 * 但它无法验证真实 DELETE 的效果——那需要真库。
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
    @DisplayName("清理失败不得抛异常，否则已成功的装载会被标记为失败")
    void purgeFailureDoesNotThrow() throws Exception {
        String code = read(RETAIN);
        assertTrue(code.contains("catch (SQLException"),
                "必须捕获清理失败——它只是消除重复，不该影响装载结论");
        assertFalse(code.contains("throw e"),
                "清理失败若抛出，会把一个已经装好的任务标记失败；"
                        + "运维重跑又生成新批次，重复反而更多");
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
                    l[1] + " 未接入旧批次清理；该表会继续积累跨批次重复");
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
}
