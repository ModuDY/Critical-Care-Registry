package com.ccr.web;

import com.ccr.web.cohort.DerivedSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 建库时的「派生批次」决策（<b>不连库</b>）。
 *
 * <p><b>要守的是一句话：宽表必须冻在课题数出那批人时用的那一批派生数据上。</b>
 *
 * <p>此前 {@code DatasetBuilderService.build} 总是自己
 * {@link DerivedSnapshot#resolve} 一次。于是「课题按 A 批数出 1,807 人」
 * 与「宽表冻在 B 批」可以同时成立——两边各自都自洽，合起来是两批人。
 * 出包侧的 {@code project.scope} 会把这种情形判 FAIL，但那只是事后拦截；
 * 拦下来之后研究者手里还是有一份已经建好的、错的宽表。
 *
 * <p>另一半同样是坑：课题钉的批号可能<b>已经不在派生层</b>（那批被清理了）。
 * 照着它去建库，得到的是「构建成功、指标列整列 NULL」的宽表——
 * 它和正常宽表长得一样，只有用它算出来的数才错，而那通常是几个月后的事。
 * 所以缺失时必须<b>失败</b>，不能退回当前批次。
 */
@DisplayName("建库批次钉住（派生层同源）")
class DatasetBatchPinTest {

    // ---------- 纯函数 ----------

    @Nested
    @DisplayName("批号格式校验")
    class Format {

        @Test
        @DisplayName("没钉批次不是错误：未关联课题、以及 032 之前绑的老课题都是这个情形")
        void noBatchIsNotAnError() {
            assertNull(DatasetBuilderService.batchFormatError(null));
            assertNull(DatasetBuilderService.batchFormatError(""));
            assertNull(DatasetBuilderService.batchFormatError("   "));
        }

        @Test
        @DisplayName("正常批号通过：数字型、带前缀型都要认")
        void realBatchesPass() {
            assertNull(DatasetBuilderService.batchFormatError("20261109"));
            assertNull(DatasetBuilderService.batchFormatError("full-20261101"));
            assertNull(DatasetBuilderService.batchFormatError("20261106225000"));
        }

        @Test
        @DisplayName("含引号/分号/空格的批号必须被拒：它会被拼进 SQL 字面量")
        void injectionShapedBatchesRejected() {
            for (String bad : List.of("20261109'", "20261109' OR '1'='1", "2026 1109",
                    "20261109;DROP TABLE x", "批号")) {
                assertNotNull(DatasetBuilderService.batchFormatError(bad),
                        "应拒绝：" + bad);
                assertFalse(DerivedSnapshot.isSafeBatch(bad), "白名单本身也不该放行：" + bad);
            }
        }

        @Test
        @DisplayName("拒绝时要说清「这个值不是本页填的」，否则用户会去改筛选条件")
        void rejectionPointsAtTheProjectRow() {
            String msg = DatasetBuilderService.batchFormatError("20261109'");
            assertTrue(msg.contains("课题"), "要点明来源是课题行：" + msg);
            assertTrue(msg.contains("重新绑定"), "要给出能修的动作：" + msg);
        }
    }

    @Nested
    @DisplayName("批号是否还在派生层")
    class Presence {

        @Test
        @DisplayName("四张表都有这一批：可以钉")
        void allPresent() {
            assertNull(DatasetBuilderService.batchAbsentError("20261109", List.of()));
        }

        @Test
        @DisplayName("缺表必须失败，且要点名缺的是哪张——否则没法判断是数据没到还是被清理了")
        void missingFails() {
            String msg = DatasetBuilderService.batchAbsentError("20261109",
                    List.of("derived_fluid", "derived_sofa"));
            assertNotNull(msg);
            assertTrue(msg.contains("20261109"), msg);
            assertTrue(msg.contains("derived_fluid") && msg.contains("derived_sofa"), msg);
        }

        @Test
        @DisplayName("必须预言后果：指标列整列 NULL 但界面仍显示「构建成功」")
        void predictsTheSilentFailure() {
            String msg = DatasetBuilderService.batchAbsentError("x", List.of("derived_sofa"));
            assertTrue(msg.contains("NULL"), "这个坑的全部特征就是「不报错但全空」：" + msg);
        }

        @Test
        @DisplayName("必须给出两条出路：重新绑定，或者不关联课题另建")
        void offersAWayOut() {
            String msg = DatasetBuilderService.batchAbsentError("x", List.of("derived_sofa"));
            assertTrue(msg.contains("重新绑定"), msg);
            assertTrue(msg.contains("不关联课题"), msg);
        }
    }

    @Nested
    @DisplayName("批次说明文案")
    class Notes {

        @Test
        @DisplayName("钉住课题批次：说「同源」，这是最理想的一种")
        void pinned() {
            String n = DatasetBuilderService.batchNote("project", "20261109", "PRJ-1");
            assertTrue(n.contains("20261109"), n);
            assertTrue(n.contains("同源"), n);
        }

        @Test
        @DisplayName("课题存在但没记批次：必须说成「退让」，不能沉默")
        void derivedWithProjectIsADegrade() {
            String n = DatasetBuilderService.batchNote("derived", "20261109", "PRJ-1");
            assertTrue(n.contains("未记录"), n);
            assertTrue(n.contains("重新绑定"), n);
            // 与「用户自己没选课题」是两件事，不能共用一句话
            assertNotEquals(n, DatasetBuilderService.batchNote("derived", "20261109", null));
        }

        @Test
        @DisplayName("未关联课题：这是用户的选择，不用「退让」口气")
        void derivedWithoutProject() {
            String n = DatasetBuilderService.batchNote("derived", "20261109", null);
            assertTrue(n.contains("未关联课题"), n);
            assertTrue(n.contains("20261109"), n);
        }

        @Test
        @DisplayName("解析不出批次：必须明说不可复现，而不是留空")
        void none() {
            String n = DatasetBuilderService.batchNote("none", null, "PRJ-1");
            assertTrue(n.contains("跨批次"), "跨批次取 MAX 是本系统最难发现的口径漂移：" + n);
            assertTrue(n.contains("不可复现") || n.contains("不是可复现"), n);
        }
    }

    @Nested
    @DisplayName("条件是否与课题快照同组")
    class ScopeWarning {

        private final com.ccr.web.cohort.CohortFilter sofa8 =
                com.ccr.web.cohort.CohortFilterParser.parse("{\"sofaMin\":8}");
        private final com.ccr.web.cohort.CohortFilter sofa6 =
                com.ccr.web.cohort.CohortFilterParser.parse("{\"sofaMin\":6}");

        @Test
        @DisplayName("同一组条件不提示：别让提示变成每次都响的噪声")
        void sameCohortIsSilent() {
            assertNull(DatasetBuilderService.scopeWarningText(
                    "PRJ-1", "{\"sofaMin\":8}", sofa8, sofa8));
        }

        @Test
        @DisplayName("不同条件要提示，且说清出包时会被判分叉")
        void divergedCohortWarns() {
            String w = DatasetBuilderService.scopeWarningText(
                    "PRJ-1", "{\"sofaMin\":8}", sofa8, sofa6);
            assertNotNull(w);
            assertTrue(w.contains("不是同一组"), w);
            assertTrue(w.contains("project.scope"), "要点名是谁会拦：" + w);
            assertTrue(w.contains("去掉课题编码"), "亚组这种合理用法要给出口：" + w);
        }

        @Test
        @DisplayName("课题还没绑队列、本次却带了条件：这是最常见的一条，必须提醒")
        void projectWithoutCohortWarns() {
            String w = DatasetBuilderService.scopeWarningText("PRJ-1", null, null, sofa8);
            assertNotNull(w, "课题没有快照时任何非空条件都会被出包判为不一致");
            assertTrue(w.contains("还没有绑定队列快照"), w);
            assertTrue(w.contains("队列页"), "要给出能修的动作：" + w);
        }

        @Test
        @DisplayName("两边都没有条件：一致，不提示")
        void bothEmptyIsSilent() {
            assertNull(DatasetBuilderService.scopeWarningText("PRJ-1", "  ", null,
                    com.ccr.web.cohort.CohortFilter.empty()));
        }

        @Test
        @DisplayName("课题条件原文坏了：只能说「无法判断」，不能说成「不一致」")
        void unparsableProjectFilter() {
            String w = DatasetBuilderService.scopeWarningText("PRJ-1", "{坏的", null, sofa8);
            assertNotNull(w);
            assertTrue(w.contains("无法判断"), w);
            assertFalse(w.contains("分叉"),
                    "把「判不了」说成「不一致」，用户会去重建数据集，"
                            + "而真因是课题里那段 JSON：" + w);
        }
    }

    // ---------- 源码守卫 ----------
    //
    // 下面几条不测行为，测「这条链有没有被后来的人接回去」。
    // 上一轮的教训：断言写得越贴字面，重构时越容易假红。
    // 故这里只钉「必须出现的调用」，不钉参数个数与调用形态。

    private static final Path API = Path.of("src/main/java/com/ccr/web/ApiController.java");
    private static final Path BUILDER =
            Path.of("src/main/java/com/ccr/web/DatasetBuilderService.java");
    private static final Path PROJECTS =
            Path.of("src/main/java/com/ccr/web/ProjectService.java");

    static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("读不到 " + p, e);
        }
    }

    /** 截一段源码；找不到起点时直接失败，并把「要改的地方在哪」说清楚 */
    static String slice(String src, String from, String to) {
        int a = src.indexOf(from);
        assertTrue(a >= 0, "源码里找不到「" + from + "」——措辞变了就更新这条断言的锚点");
        int b = src.indexOf(to, a + from.length());
        assertTrue(b > a, "找不到结束锚点「" + to + "」");
        return src.substring(a, b);
    }

    @Test
    @DisplayName("建库的批次必须来自课题行，body 里不许有批次通道")
    void batchComesFromTheProjectRow() {
        String body = slice(read(API), "public Map<String, Object> buildDataset", "\n    public ");
        assertTrue(body.contains("cohortBatchOf"),
                "建库端点没有从课题行取批次：它又会自己 resolve 一次，"
                        + "于是课题按 A 批数人、宽表冻在 B 批");
        assertFalse(body.contains("snapshotBatch"),
                "body 里出现了批次通道。条件与批次分两处来自请求方，"
                        + "就能拼出一份分母、宽表、图表全都自洽却查无此据的数据集");
    }

    @Test
    @DisplayName("钉住的批次要先验「还在派生层」，且优先于「解析当前批次」")
    void pinnedBatchIsVerifiedAndWins() {
        String body = slice(read(BUILDER), "String projectBatch) {",
                "// ---------- 批次决策");
        assertTrue(body.contains("DerivedSnapshot.missingFor"),
                "钉住的批号没做存在性校验：批被清理后建库会得到一张指标列全空、"
                        + "却显示「构建成功」的宽表");
        assertTrue(body.contains("batchAbsentError"), "校验结果没有被转成一句人话");
        assertTrue(body.indexOf("missingFor") < body.indexOf("DerivedSnapshot.resolve"),
                "「解析当前批次」排在了「校验课题批次」之前——顺序反了就又回到"
                        + "「按最新批建库」的老路，这一轮改的东西等于没生效");
    }

    @Test
    @DisplayName("读侧不原样交出脏批号，写侧不接收脏批号")
    void bothSidesGuardTheBatch() {
        String src = read(PROJECTS);
        String readSide = slice(src, "public String cohortBatchOf", "\n    /**");
        assertTrue(readSide.contains("isSafeBatch"),
                "读侧把库里的批号原样交了出去：一条脏值会让出表直接 500，"
                        + "而根因是几天前写进来的那个值");

        // 【锚点必须落在「update 的实现体」而不是「第一个 update 签名之后」】：
        // ProjectService.update 有两个重载 —— 无 actor 的旧签名直接委托给带 actor 的那个，
        // 真正的写侧校验（batchProblem）只在后者里。若 slice 从旧签名起、到下一个
        // `public` 方法止，截到的是「委托」那一小段，里面本来就没有 batchProblem，
        // 这条断言会在校验完好时变红 —— 一条在正确实现上变红的守卫会被改掉，
        // 那比没有守卫更坏。故锚点直接指向带 actor 的实现签名。
        String writeSide = slice(src,
                "public Map<String, Object> update(String code, Map<String, String> body,"
                        + " String actor)",
                "\n    /**");
        assertTrue(writeSide.contains("batchProblem"),
                "写侧不再校验批次：不存在的批号会被存进课题行，"
                        + "之后出表/出图/建库/出包四处各自读到整列 NULL 却都不报错");
    }
}
