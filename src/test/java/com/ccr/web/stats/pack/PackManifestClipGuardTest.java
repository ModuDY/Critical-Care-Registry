package com.ccr.web.stats.pack;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code ManifestService} 截断上限的守卫（b 段的核心改动之一）。
 *
 * <p><b>为什么这个常量必须被守：</b>它被 6 处共用，其中 3 处落在 {@code TEXT} 列
 * （{@code cohort_where_sql / cohort_params / cohort_filter}）、4 处落在
 * {@code VARCHAR} 短列（{@code hash_columns(1000)} / {@code algorithm_versions(1000)} /
 * {@code source_watermark(512)} / {@code load_batches(512)}）。
 * 一刀改成 8000 的后果不是「更宽松」，而是<b>整行 INSERT 抛
 * {@code value too long for column</b>——把「静默截断」换成「出包直接失败」。
 * 反向调小又会把比对依据截断，让所有带长条件的数据集出不了包。
 *
 * <p><b>为什么守的是「调用点用了哪个常量」而不是「常量等于几」：</b>
 * 只看数值的话，有人把 {@code CLIP_SHORT_COL} 改成 8000 也一样绿——
 * 而真正会出事故的恰恰是那种改动（值「看着合理」，落点却是 {@code VARCHAR(512)} 列）。
 * 故本类断言两件事：<b>常量的值</b>与<b>六个调用点分别引用了哪一个</b>。
 */
class PackManifestClipGuardTest {

    private static final String SRC = "src/main/java/com/ccr/web/ManifestService.java";
    private static final String DDL_021 = "deploy/sql/mysql/021_dataset_manifest.sql";

    // ================================================================
    @Nested
    @DisplayName("三档上限的值与 DDL 列宽的关系")
    class ClipValues {

        @Test
        @DisplayName("CLIP_COHORT_TEXT = 8000（比对依据列，落 TEXT）")
        void cohortTextIs8000() throws IOException {
            assertAll(
                    () -> assertEquals(8000, clipValue("CLIP_COHORT_TEXT"),
                            "cohort_* 三列是比对依据：900 不够（三个指标各填上下限已是 708 字符，"
                                    + "加关键词必然超），且它们是 TEXT 列，放大无副作用"),
                    () -> assertTrue(src().contains("private static final int CLIP_COHORT_TEXT = 8000;"),
                            "常量值必须可在源码里一眼看到，不接受表达式拼装"));
        }

        @Test
        @DisplayName("CLIP_SHORT_COL = 900（hash_columns / algorithm_versions，落 VARCHAR(1000)）")
        void shortColIs900() throws IOException {
            assertAll(
                    () -> assertEquals(900, clipValue("CLIP_SHORT_COL")),
                    () -> assertTrue(src().contains("private static final int CLIP_SHORT_COL = 900;")));
        }

        @Test
        @DisplayName("CLIP_NARROW_COL = 500（source_watermark / load_batches，落 VARCHAR(512)）")
        void narrowColIs500() throws IOException {
            // 【这一档是本轮实测发现的真缺陷的修复】先前这两列与 hash_columns(1000)
            // 共用 900，而列宽只有 512 —— 水位串超过 512、又不到 900 时，
            // 截断根本不会发生，整行 INSERT 抛 value too long，
            // 而 manifest 是构建的最后一步：宽表已物化好，数据集却登记不上
            assertAll(
                    () -> assertEquals(500, clipValue("CLIP_NARROW_COL")),
                    () -> assertTrue(src().contains("private static final int CLIP_NARROW_COL = 500;")));
        }

        @Test
        @DisplayName("CLIP_NOTE = 900（evidence_note(1000)，单列一个常量）")
        void noteIs900() throws IOException {
            assertAll(
                    () -> assertEquals(900, clipValue("CLIP_NOTE")),
                    () -> assertTrue(src().contains("private static final int CLIP_NOTE = 900;"),
                            "note 必须与证据列分开：将来放宽 note 不应连带动 hash_columns"));
        }

        @Test
        @DisplayName("三个同值/近值上限必须是三个独立名字")
        void everyTierHasItsOwnName() throws IOException {
            // 共用一个名字会让「放宽 note」顺手放宽 hash_columns —— 后者是 VARCHAR 列，
            // 放宽即写库失败。三个名字的成本是零，收益是改动时被迫分开想一次
            String s = src();
            assertAll(
                    () -> assertTrue(s.contains("CLIP_SHORT_COL")),
                    () -> assertTrue(s.contains("CLIP_NARROW_COL")),
                    () -> assertTrue(s.contains("CLIP_NOTE")),
                    () -> assertFalse(s.contains("CLIP_EVIDENCE"),
                            "不得为它们再引入第四个同义名字"));
        }

        @Test
        @DisplayName("每个上限都必须小于它落点的实际列宽（改大前先改 DDL）")
        void clipsFitWithinDdlWidths() throws IOException {
            // 【这是本类唯一真正会「写库失败」的断言】
            // 关系不对时的症状不是报错，而是某个列特别多的数据集上 INSERT 抛
            // value too long —— 而那天没人会想到是常量。
            // 这条断言在 b 段第一次运行时是红的：证明它确实能红，不是恒真
            Map<String, Integer> widths = ddlWidths();
            assertAll(
                    () -> assertTrue(clipValue("CLIP_SHORT_COL") < widths.get("hash_columns"),
                            "hash_columns(" + widths.get("hash_columns") + ") 必须 > CLIP_SHORT_COL"),
                    () -> assertTrue(clipValue("CLIP_SHORT_COL") < widths.get("algorithm_versions"),
                            "algorithm_versions(" + widths.get("algorithm_versions")
                                    + ") 必须 > CLIP_SHORT_COL"),
                    () -> assertTrue(clipValue("CLIP_NARROW_COL") < widths.get("source_watermark"),
                            "source_watermark(" + widths.get("source_watermark")
                                    + ") 必须 > CLIP_NARROW_COL"),
                    () -> assertTrue(clipValue("CLIP_NARROW_COL") < widths.get("load_batches"),
                            "load_batches(" + widths.get("load_batches")
                                    + ") 必须 > CLIP_NARROW_COL"),
                    () -> assertTrue(clipValue("CLIP_NOTE") < widths.get("evidence_note"),
                            "evidence_note(" + widths.get("evidence_note") + ") 必须 > CLIP_NOTE"));
        }

        @Test
        @DisplayName("水位的截断标注也要在预算内（500 − 40 < 512）")
        void watermarkNoteFitsBudget() throws IOException {
            // 【这一条是最容易漏的】watermarks() 不是「拼完再 clip」，而是循环里判长度
            // 后追加一句「;…(共 N 条，已截断)」。那句标注二十余字符，
            // 若只判 > 500 就追加，结果可能到 520 —— 而列是 VARCHAR(512)。
            // 超一个字符整行 INSERT 失败，且失败发生在构建的最后一步
            int narrow = clipValue("CLIP_NARROW_COL");
            int reserve = clipValue("TRUNCATION_NOTE_RESERVE");
            int width = ddlWidths().get("source_watermark");
            assertAll(
                    () -> assertEquals(40, reserve, "预算必须是具名常量"),
                    () -> assertTrue(narrow - reserve < width,
                            "500 − 40 = 460 必须 < 512，实际 " + (narrow - reserve)),
                    () -> assertTrue(src().contains("CLIP_NARROW_COL - TRUNCATION_NOTE_RESERVE"),
                            "判据必须减去标注预算，不能只判 > CLIP_NARROW_COL"),
                    () -> assertTrue(narrow - reserve > 300,
                            "预算也不能小到把水位串截成几段：460 仍装得下四十多个通道"));
        }

        @Test
        @DisplayName("cohort_* 三列必须是 TEXT（否则 8000 必然写不进去）")
        void cohortColumnsAreText() throws IOException {
            String ddl = read(DDL_021);
            for (String col : List.of("cohort_filter", "cohort_where_sql", "cohort_params")) {
                assertTrue(Pattern.compile("(?m)^\\s*" + col + "\\s+TEXT\\b").matcher(ddl).find(),
                        col + " 必须是 TEXT：8000 字符落 VARCHAR(512) 会直接 INSERT 失败");
            }
        }
    }

    // ================================================================
    @Nested
    @DisplayName("六个调用点分别引用哪一档")
    class CallSites {

        @Test
        @DisplayName("cohort_where_sql / cohort_params / cohort_filter 用 CLIP_COHORT_TEXT")
        void cohortColumnsUseCohortClip() throws IOException {
            String s = src();
            assertAll(
                    () -> assertTrue(s.contains("clip(where.whereClause(), CLIP_COHORT_TEXT)"),
                            "cohort_where_sql 必须用 8000 档"),
                    () -> assertTrue(s.contains("clip(paramsJson(where.params()), CLIP_COHORT_TEXT)"),
                            "cohort_params 必须用 8000 档：参数被截断时 JSON 必然不合法，"
                                    + "比对会退化成「读不懂 → FAIL」"),
                    () -> assertTrue(s.contains("clip(filterJson, CLIP_COHORT_TEXT)"),
                            "cohort_filter 必须用 8000 档"));
        }

        @Test
        @DisplayName("四个告知性证据列按列宽分档：1000 列用 900，512 列用 500")
        void evidenceColumnsUseMatchingClip() throws IOException {
            String s = src();
            assertAll(
                    // hash_columns 在 collect() 的返回里，落 VARCHAR(1000)
                    () -> assertTrue(s.contains("clip(String.join(\",\", wideColumns), CLIP_SHORT_COL)"),
                            "hash_columns 落 VARCHAR(1000)，用 900 档"),
                    // algorithm_versions 走 clip(sb.toString(), CLIP_SHORT_COL)
                    () -> assertTrue(s.contains("clip(sb.toString(), CLIP_SHORT_COL)"),
                            "algorithm_versions 落 VARCHAR(1000)，用 900 档"),
                    // load_batches 走 clip(sb.toString(), CLIP_NARROW_COL)
                    () -> assertTrue(s.contains("clip(sb.toString(), CLIP_NARROW_COL)"),
                            "load_batches 落 VARCHAR(512)，必须用 500 档"),
                    // watermarks 是长度判断而非 clip
                    () -> assertTrue(s.contains("if (sb.length() > CLIP_NARROW_COL - TRUNCATION_NOTE_RESERVE)"),
                            "source_watermark 落 VARCHAR(512)：判据必须含标注预算"));
        }

        @Test
        @DisplayName("evidence_note 用 CLIP_NOTE（唯一调用点）")
        void noteUsesNoteClip() throws IOException {
            assertTrue(src().contains("ps.setString(21, clip(ev.note(), CLIP_NOTE))"),
                    "evidence_note(1000) 必须用 CLIP_NOTE");
        }

        @Test
        @DisplayName("没有任何一处再用裸数字做截断上限")
        void noBareNumericClip() throws IOException {
            // 裸数字是这次事故的形态：6 处共用一个 900，其中 3 处不该是 900。
            // 只要还有人写 clip(x, 900)，下一个人就会照抄
            List<String> bare = new ArrayList<>();
            Matcher m = Pattern.compile("clip\\([^;]*?,\\s*(\\d+)\\s*\\)").matcher(stripComments(src()));
            while (m.find()) {
                bare.add(m.group());
            }
            assertTrue(bare.isEmpty(), "截断上限必须是具名常量，实际出现裸数字：" + bare);
        }

        @Test
        @DisplayName("截断实现仍是 substring + ...（判据依赖它）")
        void clipAppendsTruncationMark() throws IOException {
            // WhereCheck.cutPrefix 的判据是「以 ... 结尾」，它依赖这一行。
            // 若将来改成写「已截断」等别的标记，前缀比对的判据会静默失效
            String s = src();
            assertAll(
                    () -> assertTrue(s.contains("s.substring(0, max - 3) + \"...\""),
                            "截断标记必须是 ... 且占 3 个字符，否则 max 的语义会偏 3"),
                    () -> assertTrue(s.contains("s.length() <= max ? s :"),
                            "未超限时必须原样返回，不得无条件追加标记"));
        }
    }

    // ---------------------------------------------------------------- 工具

    /** 从源码里读某个 {@code int} 常量的字面值 */
    private static int clipValue(String name) throws IOException {
        Matcher m = Pattern.compile("int\\s+" + name + "\\s*=\\s*(\\d+)\\s*;").matcher(src());
        assertTrue(m.find(), "源码里找不到常量 " + name);
        return Integer.parseInt(m.group(1));
    }

    /** 从 021 DDL 里读各 VARCHAR 列的实际宽度 */
    private static Map<String, Integer> ddlWidths() throws IOException {
        String ddl = read(DDL_021);
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String col : List.of("hash_columns", "algorithm_versions", "source_watermark",
                "load_batches", "evidence_note")) {
            Matcher m = Pattern.compile("(?m)^\\s*" + col + "\\s+VARCHAR\\((\\d+)\\)").matcher(ddl);
            assertTrue(m.find(), "021 DDL 里找不到 " + col + " 的 VARCHAR 宽度");
            out.put(col, Integer.parseInt(m.group(1)));
        }
        return out;
    }

    private static String src() throws IOException {
        return read(SRC);
    }

    private static String read(String path) throws IOException {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** 去掉注释再扫，避免注释里的示例代码被当成真实调用 */
    private static String stripComments(String s) {
        StringBuilder sb = new StringBuilder();
        for (String line : s.split("\n")) {
            String t = line.trim();
            if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }
}
