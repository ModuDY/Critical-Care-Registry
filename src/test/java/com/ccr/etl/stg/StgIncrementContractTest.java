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
        // 【定位方式：到「增量抽取：从水位线」那句为止】
        // 首跑分支内部现在还有一层 if/else（区分「目标表已有数据」与「空表」，
        // 见 emptyTargetMustExtractFromZero），所以不能用第一个 `} else {`
        // 当分支终点——那会截断在 advance 之前，让断言变成假阴性。
        // 用「紧随其后的 else 分支」的日志语句作界标，与内部嵌套层数无关。
        int readNull = src.indexOf("startAfter = wm.read");
        assertTrue(readNull > 0, "水位线读取点不存在");
        int branchStart = src.indexOf("if (startAfter == null)", readNull);
        assertTrue(branchStart > 0, "首跑分支不存在");
        int branchEnd = src.indexOf("增量抽取：从水位线", branchStart);
        assertTrue(branchEnd > branchStart, "首跑分支的 else 日志不存在");
        String branch = src.substring(branchStart, branchEnd);
        assertTrue(branch.contains(".advance("),
                "首跑分支内必须立即 advance 持久化起点——"
                        + "否则首跑 loaded=0 永不推进，之后所有新数据都会被「伪首跑」跳过");
    }

    @Test
    @DisplayName("目标表为空时首跑必须从零搬全量，不能把历史当已完成跳过")
    void emptyTargetMustExtractFromZero() throws Exception {
        String src = sourceNoComments();

        // 【这是 2026-11-25 B 院首轮「一行没抽」的直接成因，必须有结构性断言】
        //
        // 旧逻辑：startAfter == null（首跑）→ 起点恒取源表当前 MAX。
        // 在全新库上这等于把全部历史一次性跳过：目标表 0 行，水位线却停在表尾。
        // 实测 13 个 STG 通道 64 秒全部「对账通过：0 = 0（入仓）」——
        // 分母按空区间算也是 0，等式完美闭合，不报错不告警，
        // 只表现为「跑完了但库里什么都没有」。
        //
        // 判据必须是「目标表有没有历史行」，而不是「水位线在不在」。
        assertTrue(src.contains("countTargetAnyBatch"),
                "首跑必须判断目标表是否已有历史行（countTargetAnyBatch），"
                        + "否则全新库上会把历史全部跳过");
        // 存在性探测必须是「取一行」而不是 COUNT(*)：STG 最大 1,812 万行。
        // 【按语义判，不按字符串拼接判】SQL 已改成参数化（带 load_batch 条件），
        // 以前这里断言的是 `SELECT 1 FROM " + target + " LIMIT 1` 这种字面拼接，
        // 一次正常的参数化重构就让它误报——那是用测试守格式而不是守行为。
        int probeDef = src.indexOf("private long countTargetAnyBatch");
        assertTrue(probeDef > 0, "存在性探测方法不存在");
        // 【不能拿「下一个方法定义」当结束位置】：countTargetAnyBatch 已是文件最后一个
        // 方法（countTargetBatch 在它之前），indexOf 会返回 -1 让 substring 抛异常。
        // 取方法起点之后的固定窗口，足够覆盖整个方法体。
        String probeBlock = src.substring(probeDef,
                Math.min(src.length(), probeDef + 1600));
        assertTrue(probeBlock.contains("LIMIT 1") || probeBlock.contains("ROWNUM <= 1"),
                "存在性探测必须只取一行（LIMIT 1 / ROWNUM <= 1）");
        assertFalse(probeBlock.contains("COUNT(*)"),
                "存在性探测不能用 COUNT(*)——那在 1,812 万行的表上就是一次全表扫描，"
                        + "而这个问题只需要一个是/否");

        // 空表分支必须落到零哨兵：起点 = zeroCursor，而不是 currentSourceMax
        int emptyBranch = src.indexOf("countTargetAnyBatch");
        assertTrue(emptyBranch > 0, "判断点不存在");
        assertTrue(src.contains("watermarkHigh = null;"),
                "目标表为空时必须把 watermarkHigh 置空，让 startAfter 落到 zeroCursor");
    }

    @Test
    @DisplayName("目标表空但水位线有值时，必须自愈为全量而不是继续按水位线增量")
    void staleWatermarkMustSelfHeal() throws Exception {
        String src = sourceNoComments();

        // 【这条守的是「修复对已出问题的现场是否生效」】
        //
        // 这一轮跑完，库里已经落了 13 条错误水位线（指向源表 MAX，而表里 0 行）。
        // 如果只在 startAfter == null 的分支里改判据，下次运行 startAfter 非 null，
        // 直接走增量，仍然一行不搬——等于要求现场先人工 DELETE 水位线。
        // 那种「代码修了但要手工擦库」的修复，在现场没人知道要擦哪几行。
        //
        // 因此判据必须写在水位线读取之后、且不限定在首跑分支内：
        // 目标表 0 行 + 水位线有值 → 判定水位线失效，归零后走全量。
        int readCall = src.indexOf("startAfter = wm.read");
        int heal = src.indexOf("existingRows == 0 && startAfter != null");
        assertTrue(heal > readCall,
                "自愈判据必须紧跟在水位线读取之后（读到错误值才能纠正它）");

        // 自愈分支里必须把 startAfter 归零，否则后面仍按错误起点增量
        int healEnd = src.indexOf("startAfter = null;", heal);
        assertTrue(healEnd > heal, "自愈分支必须把 startAfter 置 null 以触发全量路径");

        // 自愈必须打 WARN：静默自愈会掩盖「水位线曾经错乱」这个事实
        String healBlock = src.substring(heal - 600, healEnd);
        assertTrue(healBlock.contains("log.warn"),
                "自愈必须留 WARN，否则水位线错乱这件事在日志里彻底看不到");
    }

    @Test
    @DisplayName("自愈判据必须按分片探测，否则 s1/s2 会被 s0 的非空永久掩盖")
    void selfHealMustBePerShard() throws Exception {
        String src = sourceNoComments();

        // 【分片表上「整表非空」会掩盖单片的缺失】
        //
        // LIS 三片共用一个目标表、各有一条水位线（键 patient_info_lis_item@s0/@s1/@s2）。
        // 若探测条件是「整表有没有行」：s0 搬成功后整表非空，
        // 于是 s1/s2 即便水位线错到表尾，也永远不触发自愈——
        // 那两片的数据永久缺失，而整表的非空恰好让所有检查看起来正常。
        //
        // 故探测必须带分片条件（按批号后缀匹配本片）。
        int call = src.indexOf("countTargetAnyBatch(wmConn, target");
        assertTrue(call > 0, "存在性探测调用不存在");
        String callLine = src.substring(call, call + 80);
        assertTrue(callLine.contains("shardIndex"),
                "探测必须传分片序号（实际: " + callLine + "）——"
                        + "不传时三片共用「整表是否为空」，s1/s2 的失效水位线永远不会被纠正");
        // 【必须把本批传下去并被排除】
        // 本批的行下面就要被 deleteBatch 删掉，它不是「历史已搬完」的证据。
        // 现场组合：失败重跑时表里留着本批残留 → 探到「有历史」→ 起点取源表 MAX
        // → 本批被删干净 → 从表尾开抽、入仓 0 行 → 对账按 scope 口径自洽给出 0=0 通过。
        // 84 万行被清空、任务报成功，比原来丢 19 行严重得多。
        assertTrue(callLine.contains("batch"),
                "探测必须把本批批号传下去（实际: " + callLine + "）——"
                        + "否则失败重跑时本批残留会被当成历史，导致清零且报成功");

        // 分片探测的 SQL 必须真的带上批号条件，不能只取一行了事
        int def = src.indexOf("private long countTargetAnyBatch");
        assertTrue(def > 0, "探测方法定义不存在");
        String defBlock = src.substring(def, Math.min(src.length(), def + 1600));
        assertTrue(defBlock.contains("load_batch LIKE"),
                "分片探测必须按 load_batch 后缀过滤，否则问的仍是整表");
        assertTrue(defBlock.contains("SHARD_SEP"),
                "分片批号后缀必须复用 EtlWatermark.SHARD_SEP，不能手写 \"@s\"——"
                        + "两处字面量各写一次，改一处就静默错配");
        assertTrue(defBlock.contains("load_batch <> ?"),
                "探测必须排除本批（load_batch <> 本批号），"
                        + "否则「删水位线重跑」会把已入仓的数据清零而任务仍报成功");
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

        // n < chunk 的 break 分支内必须采纳游标查询结果。
        // 缺这条时增量模式（几乎总是单批完成）的 scannedTo 恒为 null：
        // 对账报「区间为空」、水位线永不推进，即使数据搬得完全正确。
        //
        // 【按行为断言，不锁变量名】这里原先断言字面量 `lastId = nextId`，
        // 而本轮把游标从单列 id 改成 (create_time, id) 复合游标时，
        // 变量顺理成章地改了名——行为完全正确，断言却红了。
        // 用测试守住某个临时变量拼写，等于每次重构都要改测试，
        // 而真正要守的是「该分支里把取到的游标赋给了 lastId」。
        int breakPoint = src.indexOf("if (n < chunk) {");
        assertTrue(breakPoint > 0, "单批完成分支不存在");
        int breakEnd = src.indexOf("}", src.indexOf("break;", breakPoint));
        String breakBlock = src.substring(breakPoint, breakEnd);
        assertTrue(breakBlock.matches("(?s).*lastId\\s*=\\s*\\w+\\s*;.*"),
                "单批装完时必须把游标查询结果带回（lastId = <取到的游标>），"
                        + "否则 scannedTo=null 让水位线与对账全部失效；实际块: " + breakBlock);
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
