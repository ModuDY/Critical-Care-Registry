package com.ccr.etl.stg;

import com.ccr.etl.EtlWatermark;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 增量抽取链路的四条硬契约（P1 真库探针实测抓出，逐一回归）。
 *
 * <p><b>【为什么这四条必须用源码断言守】</b>
 * 它们都依赖「真实数据库 + 真实调度」才能暴露，单测造不出完整现场。
 * 而各自的失效形态都是<b>静默丢数据或静默失效</b>——探针实测结果：
 * 五行数据、连跑五次、入仓零行，且每次对账都报不平衡。
 * 这类「全绿但数据丢了」的回归只能靠结构性检查拦住。
 *
 * <p>探针实测（真库隔离表，修复前）：
 * <pre>
 *   E1 空源首跑     loaded=0  wm=无          ← 水位线永不落库
 *   E2 插入1,2,3    loaded=0                 ← 全部丢失（伪首跑跳过）
 *   E3 再插4,5      loaded=0                 ← 继续丢失
 *   E4 源非空首跑   loaded=0  recon=NG       ← 首跑语义与对账口径冲突
 *   E6 手工写wm=3   loaded=2  recon=NG       ← 搬对了仍 NG，水位线不推进
 * </pre>
 * 修复后全部通过（loaded=3/2/2/4，wm 正确推进，recon 全 ok）。
 */
@DisplayName("增量抽取四条契约")
class StgIncrementContractTest {

    private static final Path EXTRACTOR =
            Path.of("src/main/java/com/ccr/etl/stg/StgExtractor.java");

    private static String sourceNoComments() throws Exception {
        return Files.readString(EXTRACTOR).replaceAll("(?m)^\\s*//.*$", "");
    }

    @Test
    @DisplayName("首跑起点必须立即持久化，不能等 loaded>0 才写")
    void firstRunStartMustBePersisted() throws Exception {
        String src = sourceNoComments();

        // 首跑分支内必须直接 advance：首跑 loaded 恒为 0（历史不重搬），
        // 若等推进条件（loaded>0），「首次运行」状态永不解除，
        // 每次都重新取「当时最大值」当起点，两次运行之间新写入的行全部被跳过。
        //
        // 断言方式：wm.read 为 null 的分支体内应出现 advance 调用。
        // 用简单结构检查：read 返回 null 的 if 块里，log 之后、分支结束前有 advance。
        int readNull = src.indexOf("startAfter = wm.read");
        assertTrue(readNull > 0, "水位线读取点不存在");
        int branchStart = src.indexOf("if (startAfter == null)", readNull);
        assertTrue(branchStart > 0, "首跑分支不存在");
        int branchEnd = src.indexOf("} else {", branchStart);
        assertTrue(branchEnd > branchStart, "首跑分支未闭合");
        String branch = src.substring(branchStart, branchEnd);
        assertTrue(branch.contains(".advance("),
                "首跑分支内必须立即 advance 持久化起点——"
                        + "否则首跑 loaded=0 永不推进，之后所有新数据都会被「伪首跑」跳过");
    }

    @Test
    @DisplayName("空源表首跑必须写哨兵起点，而不是 null")
    void emptySourceUsesSentinel() throws Exception {
        String src = sourceNoComments();
        assertTrue(src.contains("zeroCursor(cursorType)"),
                "空表哨兵必须参与起点计算");

        // 哨兵值本身：id 游标从 0 起，时间游标从 epoch 起——
        // 都必须小于任何合法业务值，保证「之后写入的第一行」落在水位线之后。
        assertEquals("0", StgExtractor.zeroCursor(EtlWatermark.TYPE_ID),
                "id 游标哨兵应为 0");
        assertEquals("1970-01-01 00:00:00", StgExtractor.zeroCursor(EtlWatermark.TYPE_TIME),
                "时间游标哨兵应为 epoch；用别的值会让「哨兵之后」的判断出错");
    }

    @Test
    @DisplayName("对账分母必须带游标下界（增量口径）")
    void denominatorMustCarryLowerBound() throws Exception {
        String src = sourceNoComments();

        // countSourceUpTo 与 countWithFilterUpTo 的调用必须传 startAfter；
        // 不带下界时「id <= 终点」数进全部历史行，分母远大于本批行数，
        // 对账每次 NG（实测 E6：搬对 2 行仍 NG），水位线永不推进。
        //
        // 【按参数序列匹配，不锁缩进】断言的意图是「下界被传进去了」，
        // 与代码怎么换行、缩进几格无关。此前这里写死了缩进空格数，
        // 一次正常的重排就让它误报失败——那等于用测试守住格式而不是守住行为。
        String flat = src.replaceAll("\\s+", " ");
        assertTrue(flat.contains("countSourceUpTo(c, mapping, source, startAfter, scannedTo, effectiveScope)"),
                "分母实点必须带游标下界 startAfter");
        assertTrue(flat.contains("countWithFilterUpTo(c, mapping, source, filter, startAfter, scannedTo, effectiveScope)"),
                "过滤数实点必须与分母同口径（带下界）");
        assertTrue(flat.contains("tallyUnmatched(c, mapping, source, startAfter,"),
                "归因统计必须与分母同口径（带下界）");

        // 「区间为空」分支：scannedTo=null 且 startAfter 非 null 时分母必须为 0，
        // 否则首跑（历史已完成、loaded=0）会对着全表行数报 NG。
        assertTrue(src.contains("} else if (startAfter != null) {"),
                "必须有「游标区间为空」分支");
        int emptyRange = src.indexOf("} else if (startAfter != null) {");
        int emptyEnd = src.indexOf("} else {", emptyRange);
        String emptyBlock = src.substring(emptyRange, emptyEnd);
        assertTrue(emptyBlock.contains("sourceTotal = 0;"),
                "区间为空时分母必须为 0，不能按全表 COUNT");
    }

    @Test
    @DisplayName("单批装完时游标必须带回，不能只回传 null")
    void singleChunkMustReturnCursor() throws Exception {
        String src = sourceNoComments();

        // n < chunk 的 break 分支内必须采纳 nextId。
        // 缺这条时增量模式（几乎总是单批完成）的 scannedTo 恒为 null：
        // 对账报「区间为空」、水位线永不推进，即使数据搬得完全正确。
        int breakPoint = src.indexOf("if (n < chunk) {");
        assertTrue(breakPoint > 0, "单批完成分支不存在");
        int breakEnd = src.indexOf("}", src.indexOf("break;", breakPoint));
        String breakBlock = src.substring(breakPoint, breakEnd);
        assertTrue(breakBlock.contains("lastId = nextId"),
                "单批装完时必须把游标查询结果带回（lastId = nextId），"
                        + "否则 scannedTo=null 让水位线与对账全部失效");
    }

    @Test
    @DisplayName("水位线推进条件保持三前提：loaded>0 且对账通过且有终点")
    void advancePrerequisitesIntact() throws Exception {
        String src = sourceNoComments();
        // 首跑持久化用的是 advance 自身（其内部已含「只前进不后退」），
        // 但常规推进的三前提不能被放松：对账不通过时推进，
        // 会让差额里的丢失行被永久跳过——那是增量模式最危险的失效形态。
        assertTrue(src.contains("if (loaded > 0 && rec.balanced() && scannedTo != null)"),
                "常规推进的三前提必须保持完整");
        // 推进必须发生在对账之后（结构顺序，防止先推进后对账的回归）
        assertTrue(src.indexOf("if (loaded > 0 && rec.balanced() && scannedTo != null)")
                > src.indexOf("Reconciliation rec = new Reconciliation("),
                "水位线推进必须在对账之后");
    }
}
