package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 派生层装载骨架的契约守卫。
 *
 * <p>这批测试守的是<b>抽取本身的正确性</b>，不是某个指标算法：
 * 骨架的价值在于把"四处可能各自写错"收敛成"一处必须正确"。
 * 若哪天有人把 {@code load_batch} 条件删掉、或把 commit 挪出循环、
 * 或在窗口右端用 {@code now()}，这里必须先红。
 *
 * <p>因此这些用例大量是<b>源码扫描</b>：骨架的逻辑是"顺序与条件"，
 * 用假连接测不了（需要 JDBC mock，成本高于收益），而顺序一旦被改，
 * 真实库上不会有任何报错——只会静默多写或少写数据。
 */
@DisplayName("派生层装载骨架契约")
class DerivedLoadTemplateTest {

    private static final Path TEMPLATE =
            Path.of("src/main/java/com/ccr/derived/DerivedLoadTemplate.java");

    private static final String[] LOADERS = {
            "DerivedSofaLoader", "DerivedApache2Loader",
            "DerivedKdigoLoader", "DerivedFluidLoader"
    };

    private static String code(String fileName) throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/ccr/derived/" + fileName + ".java"));
        // 只看代码行：注释里为了说明问题会引用错误写法，扫注释会让守则自己违反自己
        return src.lines()
                .filter(l -> !l.trim().startsWith("//") && !l.trim().startsWith("*"))
                .reduce("", (a, b) -> a + "\n" + b);
    }

    @Nested
    @DisplayName("四个加载器必须都走同一骨架")
    class AllLoadersUseTemplate {

        @Test
        @DisplayName("每个加载器的 load() 都委托给模板，不得再自带装载循环")
        void eachLoaderDelegatesToTemplate() throws Exception {
            for (String name : LOADERS) {
                String src = code(name);
                assertTrue(src.contains("DerivedLoadTemplate.load"),
                        name + " 必须委托给 DerivedLoadTemplate，否则又在维护第四份骨架");
            }
        }

        @Test
        @DisplayName("加载器里不得再出现逐行 addBatch 的循环")
        void noBatchLoopRemains() throws Exception {
            for (String name : LOADERS) {
                String src = code(name);
                // addBatch 是骨架的职责。加载器里出现它，说明有人把循环贴回来了
                assertFalse(src.contains("ps.addBatch()"),
                        name + " 里仍有 addBatch()：装载循环没有被真正收编");
                assertFalse(src.contains("executeBatch()"),
                        name + " 里仍有 executeBatch()：同上");
            }
        }

        @Test
        @DisplayName("加载器里不得再各自 delete 批次")
        void noDeleteBatchRemains() throws Exception {
            for (String name : LOADERS) {
                String src = code(name);
                assertFalse(src.contains("DELETE FROM " + "\\u0024"),
                        name + " 里仍有 DELETE：批次清理应由模板统一负责");
                assertFalse(src.toLowerCase(Locale.ROOT).contains("deletebatch("),
                        name + " 仍定义了 deleteBatch：同一契约不该有第二份实现");
            }
        }
    }

    @Nested
    @DisplayName("模板自身的硬约束")
    class TemplateInvariants {

        @Test
        @DisplayName("删批次必须按 load_batch 限定，不能删全表")
        void deleteScopedToBatch() throws Exception {
            String src = code("DerivedLoadTemplate");
            assertTrue(src.contains("DELETE FROM") && src.contains("WHERE load_batch = ?"),
                    "批次清理必须带 load_batch 条件。删全表会连历史 algorithm_version 一起抹掉，"
                            + "而方案 §5.1 要求两套版本可并行");
        }

        @Test
        @DisplayName("模板里不得出现 now() 参与窗口计算")
        void noNowInWindow() throws Exception {
            String src = code("DerivedLoadTemplate");
            // 模板只用 now 写 create_time（审计字段），不得用于窗口右端
            long occurrences = Pattern.compile("Instant\\.now()").matcher(src).results().count();
            assertTrue(occurrences <= 1,
                    "Instant.now() 只允许出现在 create_time 一处；实际出现 " + occurrences
                            + " 次。窗口右端用 now() 会让同一停留隔天重跑得到不同结果");
        }

        @Test
        @DisplayName("对账必须比对停留数，不是比行数自洽")
        void reconciliationUsesStayCount() throws Exception {
            String src = code("DerivedLoadTemplate");
            assertTrue(src.contains("stays.size(), tally.loaded"),
                    "对账分母必须是停留数。若改成" + "\"入仓数 vs 入仓数\"" + "，等式永远平衡，"
                            + "漏算一个停留也不会被发现");
        }

        @Test
        @DisplayName("重新抛出前必须回滚，且回滚失败不得覆盖主因")
        void rollbackPreservesCause() throws Exception {
            String src = code("DerivedLoadTemplate");
            assertTrue(src.contains("c.rollback()"), "失败必须回滚");
            assertTrue(src.contains("addSuppressed"),
                    "回滚自身失败时不得覆盖原始异常——否则报的是「回滚时连接已关闭」，"
                            + "而不是真正的装载失败原因");
        }

        @Test
        @DisplayName("空停留必须回报警而不是报成功 0 行")
        void emptyStaysIsNotSuccess() throws Exception {
            String src = code("DerivedLoadTemplate");
            assertTrue(src.contains("dim_stay 为空"),
                    "dim_stay 为空属上游未就绪，必须给出可执行提示，"
                            + "不能返回一个看起来正常的 0 行结果");
        }
    }

    @Nested
    @DisplayName("差异必须保留，不得为了统一而抹平")
    class DifferencesPreserved {

        @Test
        @DisplayName("各加载器的窗口长度互不相同，模板不得写死")
        void windowLengthsStillDiffer() throws Exception {
            String template = code("DerivedLoadTemplate");
            // 24h / 72h / 7d 三种口径并存。模板里出现 Duration.of 即说明把口径写死了
            assertFalse(Pattern.compile("Duration\\.of").matcher(template).find(),
                    "模板不得写死窗口长度：四个加载器分别是 24h / 72h / 7d");
        }

        @Test
        @DisplayName("四个加载器的 TASK_CODE 保持各自独立")
        void taskCodesRemainDistinct() throws Exception {
            String[] expected = {
                    "etl_derived_sofa", "etl_derived_apache2",
                    "etl_derived_kdigo", "etl_derived_fluid"
            };
            // 从调度配置里核对：任务码是调度器的匹配键，合并即调度失灵
            String config = code("DerivedEtlConfig");
            for (String code : expected) {
                assertTrue(config.contains(code) || containsInLoader(code),
                        "任务码 " + code + " 丢失，对应通道将无法被调度器匹配");
            }
        }

        private boolean containsInLoader(String taskCode) throws Exception {
            for (String name : LOADERS) {
                if (code(name).contains("\"" + taskCode + "\"")) {
                    return true;
                }
            }
            return false;
        }

        @Test
        @DisplayName("四个派生表的 score_time 必须都写窗口起点，不得写装载时刻")
        void scoreTimeIsAlwaysWindowStart() throws Exception {
            // 此前 SOFA / Fluid 写入科时间，Apache2 / KDIGO 写 now（装载时刻），
            // DDL 却只有一列 score_time。实测后果：Apache2 / KDIGO 全表 6,623 行的
            // score_time 都等于同一次装载的 23:08:08 / 23:06:57，与逐行不同的
            // create_time 完全重合。那一列记的是「这批数据什么时候跑出来的」，
            // 不是「这个分算的是哪一段」——
            //   ① 按 score_time 排序取「最早/最晚一次评分」会静默退化成按 id 排序；
            //   ② 同一病人两次装载得到两行 score_time 不同、分项却完全相同的记录，
            //      「同一次评分的再装载」判断失去依据。
            // 现已统一为入科时间；装载时刻由 create_time 承载，不占用语义列。
            for (String name : LOADERS) {
                String src = code(name);
                assertTrue(src.contains("Timestamp.from(stay.inDepart())"),
                        name + " 的 score_time 必须是窗口起点（入科时间）。"
                                + "写 now 会让该列变成装载时刻，与 create_time 重复，"
                                + "且按 score_time 排序的查询会静默读错顺序。");
            }
        }
    }

    @Nested
    @DisplayName("窗口规则守卫仍须生效")
    class WindowGuardsStillHold {

        @Test
        @DisplayName("各加载器仍保留自己的 windowEnd，且不用 now()")
        void windowEndKeptPerLoader() throws Exception {
            for (String name : LOADERS) {
                String src = code(name);
                assertTrue(src.contains("static Instant windowEnd"),
                        name + " 必须保留自己的 windowEnd：窗口规则是指标口径的一部分，"
                                + "不属于可抽取的骨架");
                String body = bodyOf(src, "static Instant windowEnd");
                assertFalse(body.contains("Instant.now()"),
                        name + ".windowEnd 用 now() 会让隔天重跑结果不同");
            }
        }

        private static String bodyOf(String src, String signature) {
            int start = src.indexOf(signature);
            assertTrue(start >= 0, "找不到方法签名: " + signature);
            int open = src.indexOf('{', start);
            int depth = 0;
            for (int i = open; i < src.length(); i++) {
                char ch = src.charAt(i);
                if (ch == '{') {
                    depth++;
                } else if (ch == '}') {
                    depth--;
                    if (depth == 0) {
                        return src.substring(open, i + 1);
                    }
                }
            }
            throw new AssertionError("括号未配平: " + signature);
        }
    }
}
