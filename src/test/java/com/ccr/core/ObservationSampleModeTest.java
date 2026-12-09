package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 观测装载「样本模式」的安全约束（{@code FactObservationLoader.load(batch, maxChunks)}）。
 *
 * <p><b>为什么样本模式需要单独的用例守：</b>它是为了「白天不打扰科室」而加的，
 * 但它自己也可能变成事故源。三条安全约束任意一条失效，后果都比「不跑」严重得多：
 *
 * <ol>
 *   <li><b>不能写检查点。</b>写了会把「只跑了 1 块」记成「已跑到这里」，
 *       下次全量重跑就会静默跳过中间 1,800 多万行，而对账依然通过
 *       （分母按同一游标算）。实测验证过：样本跑完后检查点仍是中止时的
 *       {@code cursor=2364689 / loaded=315,305}，时间戳未变。</li>
 *   <li><b>不能清理旧数据。</b>清理会先删掉全量已装载的行，再只补回 2 万行，
 *       数据静默变少且不报错。</li>
 *   <li><b>必须从检查点之后取样。</b>实测踩到过：中止前已有 315,305 行落库，
 *       样本从 id=0 重跑立刻撞主键 {@code Duplicate entry ... for key 'PRIMARY'}
 *       ——事实表主键含 {@code load_batch}，同一批同样的源行不能插两次。</li>
 * </ol>
 *
 * <p>这三条都依赖「在特定数据状态下才会显现」，用行为测试要造大量桩数据才能复现。
 * 这里改用源码扫描：把约束钉在代码结构上，改动时立即失败。
 */
class ObservationSampleModeTest {

    private static final Path LOADER =
            Path.of("src/main/java/com/ccr/core/FactObservationLoader.java");

    private static String source() throws IOException {
        return Files.readString(LOADER);
    }

    @Test
    @DisplayName("样本模式必须存在，且默认（单参 load）走全量、不受影响")
    void sampleModeExistsAndDefaultsToFull() throws IOException {
        String src = source();

        assertTrue(src.contains("public Reconciliation load(String loadBatch, int maxChunks)"),
                "样本模式入口必须接受 maxChunks 参数");
        assertTrue(src.contains("load(loadBatch, 0)"),
                "单参 load 必须委托给 maxChunks=0（全量），"
                        + "否则生产调度器调用时会被静默降级成样本");
    }

    @Test
    @DisplayName("样本模式绝不写检查点——否则下次全量重跑会静默跳过中间上千万行")
    void sampleModeNeverWritesCheckpoint() throws IOException {
        String src = source();

        int writeAt = src.indexOf("checkpoint.write(");
        assertTrue(writeAt > 0, "全量模式仍应写检查点，供断点续跑");
        // write 必须被 !sampleMode 包住
        String before = src.substring(Math.max(0, writeAt - 300), writeAt);
        assertTrue(before.contains("!sampleMode"),
                "checkpoint.write 必须置于 !sampleMode 条件内。"
                        + "样本模式写检查点会把「只跑 1 块」记成「已跑到这里」，"
                        + "下次全量重跑将静默跳过中间全部数据。实际前置代码: " + before);
    }

    @Test
    @DisplayName("样本模式绝不清理旧数据——否则先删全量再只补一小块")
    void sampleModeNeverDeletesData() throws IOException {
        String src = source();

        // 消费水位线后签名变为 deleteBatch(c, from, loadBatch)，
        // 守的仍是「样本模式不得清理」这一条。
        int delCall = src.indexOf("deleteBatch(c, from, loadBatch)");
        assertTrue(delCall > 0, "全量模式仍需清理本批旧数据");
        // 该调用必须落在 else（非样本）分支里
        String before = src.substring(Math.max(0, delCall - 400), delCall);
        assertTrue(before.contains("} else {") || before.contains("if (!sampleMode)"),
                "deleteBatch 必须只在非样本模式执行。样本模式清理会先删掉全量数据、"
                        + "再只补回一小块，数据静默变少且不报错。实际前置代码: " + before);
    }

    @Test
    @DisplayName("样本模式必须从检查点之后取样——从 0 开始会撞主键")
    void sampleModeResumesFromCheckpoint() throws IOException {
        String src = source();

        // 定位「样本分支里的 resumeFrom 赋值」，不用 if (sampleMode) 定位——
        // 注释里也会出现该片段，按它定位会误命中前文的说明文字
        int sampleComment = src.indexOf("但必须从检查点位置往后取样");
        assertTrue(sampleComment > 0, "应保留「为什么样本模式要读检查点」的说明");
        String branch = src.substring(sampleComment,
                Math.min(src.length(), sampleComment + 900));
        assertTrue(branch.contains("resumeFrom = checkpoint.readLong("),
                "样本模式必须读取检查点作为起点。实测：中止前已有 315,305 行落库，"
                        + "样本从 id=0 重跑立刻撞主键 Duplicate entry for key 'PRIMARY'"
                        + "（事实表主键含 load_batch，同一批同样的源行不能插两次）。"
                        + "实际代码: " + branch);
    }

    @Test
    @DisplayName("样本模式的对账分母用「实际扫过的行数」，不能拿全表源数")
    void sampleModeReconcilesAgainstScannedRows() throws IOException {
        String src = source();

        int marker = src.indexOf("样本模式：仅处理");
        assertTrue(marker > 0, "样本模式应在 reasons 里说明「这不是全量结果」");
        // 提示文本在前、return 在后，因此要往后找分母表达式
        String after = src.substring(marker, Math.min(src.length(), marker + 600));
        assertTrue(after.contains("tally.loaded + tally.filtered + tally.quarantined"),
                "样本模式的分母必须是本批实际扫过的行数。"
                        + "拿全表源数当分母会得出「丢了上千万行」的错误结论。实际代码: " + after);
    }

    @Test
    @DisplayName("样本模式不做全表 COUNT(*)——那一次扫描的伤害不比装载小")
    void sampleModeSkipsFullCount() throws IOException {
        String src = source();

        // 参数从 (c, loadBatch) 变成 (c, from, loadBatch) 是消费水位线引入的区间取数，
        // 但「样本模式跳过全表 COUNT」这条约束没变 —— 断言跟着新写法走，
        // 守的东西不变。写成正则而不是整串，避免下次参数再调整时又假红。
        assertTrue(java.util.regex.Pattern
                        .compile("sampleMode\\s*\\?\\s*-1\\s*:\\s*countSource\\(c,\\s*from,\\s*loadBatch\\)")
                        .matcher(src).find(),
                "样本模式必须跳过 countSource 的全表 COUNT(*)。"
                        + "院方实例 buffer pool 仅 128MB，千万行计数本身就会占满 IO");
    }
}
