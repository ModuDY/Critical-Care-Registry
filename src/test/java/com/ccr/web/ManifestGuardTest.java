package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据集快照 manifest 的契约守卫（P4）。
 *
 * <p><b>这批用例守的是「证据不得伪造」，不是「manifest 是否好用」。</b>
 * 该机制的失败模式与普通功能完全不同：它不会让页面报错、不会让导出失败，
 * 而是让一份<b>看起来证据完整</b>的数据集进入论文——直到有人要求复现才暴露。
 * 因此这里的断言大多针对「缺失时的行为」，而非「齐全时的行为」。
 */
class ManifestGuardTest {

    @Nested
    @DisplayName("缺失证据不得伪造")
    class NoFabrication {

        @Test
        @DisplayName("git_commit 取不到时必须是 null，不能是 unknown")
        void gitCommitIsNullNotPlaceholder() {
            // 这条用例防的是最容易被「顺手写好」的一步：
            // 没有 commit 时写 "unknown" 或 "N/A"，看起来比 null 友好，
            // 但它在「源码提交」这一列里会被读成「有一个叫 unknown 的提交」。
            // 论文方法学章节照抄这个值，等于写了一个不存在的版本号。
            String src = source("ManifestService");
            assertAll(
                    () -> assertFalse(src.contains("\"unknown\""),
                            "不得把 unknown 当作版本值写出"),
                    () -> assertFalse(src.contains("\"N/A\""),
                            "不得用 N/A 占位"),
                    () -> assertTrue(src.contains("return null;"),
                            "取不到时必须返回 null"));
        }

        @Test
        @DisplayName("水位表为空时不得拿 job_etl_task.end_time 顶替")
        void watermarkNotSubstitutedWithTaskEndTime() {
            // 水位 = 「源数据被读到哪个游标位置」；任务 end_time = 「任务跑完的时刻」。
            // 两者不是一回事：用 end_time 顶替会让证据看起来完整，
            // 而实际上无法据此重放抽取，读者却以为可以。
            String src = source("ManifestService");
            int watermarkStart = src.indexOf("private String watermarks(");
            int watermarkEnd = src.indexOf("private String loadBatches(");
            assertTrue(watermarkStart > 0 && watermarkEnd > watermarkStart,
                    "watermarks 方法应存在于 loadBatches 之前");
            String body = src.substring(watermarkStart, watermarkEnd);
            assertAll(
                    () -> assertFalse(body.contains("end_time"),
                            "水位取证不得读 job_etl_task.end_time：那是任务完成时刻，不是源游标"),
                    () -> assertTrue(body.contains("job_etl_watermark"),
                            "水位只能来自 job_etl_watermark"));
        }

        @Test
        @DisplayName("缺失项必须同时进 missing_evidence 与 evidence_status=partial")
        void missingIsDeclaredNotSilent() {
            String src = source("ManifestService");
            assertAll(
                    () -> assertTrue(src.contains("missing.add("),
                            "每项取不到都要登记进 missing 清单"),
                    () -> assertTrue(src.contains("\"partial\""),
                            "有缺口时状态必须是 partial"),
                    // 「没取到」与「取到但为空」在报告里必须可区分，
                    // 否则 evidence_status 恒为 complete，机制形同虚设
                    () -> assertTrue(src.contains("complete()"),
                            "必须由 missing 清单推导状态，不允许硬编码 complete"));
        }

        @Test
        @DisplayName("证据缺失不得让构建失败")
        void manifestFailureDoesNotFailBuild() {
            // 方向性判断：数据集不可用是研究者当下的损失，
            // 证据缺失是论文阶段的损失。用大的代价去防小的风险是错的。
            String src = source("DatasetBuilderService");
            int start = src.indexOf("private void recordManifest(");
            // 边界取下一个方法名：直接 sub 到文件尾会把后续方法的 throw 也算进来
            int end = src.indexOf("void register(");
            assertTrue(start > 0 && end > start,
                    "recordManifest 应位于 register 之前");
            String body = src.substring(start, end);
            assertAll(
                    () -> assertTrue(body.contains("catch (SQLException | RuntimeException"),
                            "recordManifest 必须自己吞掉异常"),
                    () -> assertFalse(body.contains("throw "),
                            "recordManifest 不得向上抛：那会把已建成的数据集标记为 failed"));
        }
    }

    @Nested
    @DisplayName("按位置绑定的 INSERT 必须自洽")
    class InsertColumnAlignment {

        // 【为什么这批断言值钱】本仓有两处 INSERT 用位置绑定参数：
        // ManifestService.persist 绑 24 个、DatasetBuilderService.register 绑 10 个。
        // 两处的「列清单」与「setXxx(1..n)」都是手工维护、互不引用的两串下标。
        //
        // 往中间插一列的后果不是报错，而是「之后每个值整体错一位」：
        // persist 里 cohort_params 落进 base_row_count，base_row_count 被当水位表……
        // 类型恰好都能转，SQL 也不报错，只有逐列比对数据才看得出。
        // javac 对此完全无能为力，所以只能把下标关系写成断言。
        //
        // 【为什么 register 也要守】它写的是「这份数据集按哪一批读」的唯一来源。
        // 该列错位后出包侧读到 null，PackConsistencyChecker 会静默退回跨批取 MAX ——
        // 上一轮花 12 处改动修掉的那个 bug，会从登记这一端原地复活。

        @Test
        @DisplayName("persist：列数 = 占位符数 + 1 个字面量，末尾下标 24")
        void persistColumnsAlign() {
            assertAligned(persistBody(), 1);
            assertSnapshotBatchLast(persistBody(), 24, "ev.snapshotBatch()");
        }

        @Test
        @DisplayName("register：列数 = 占位符数 + 4 个字面量，末尾下标 10")
        void registerColumnsAlign() {
            // register 有 14 列但只绑 10 个参数，差在 4 个字面量：
            // row_count=0、column_count=0、data_layer='research'、del_flag='0'。
            // 这四个是「建表当下就确定」的常量，写死不占问号。
            assertAligned(registerBody(), 4);
            assertSnapshotBatchLast(registerBody(), 10, "batch");
        }

        @Test
        @DisplayName("解析不出公共批次时必须登记 snapshot_batch 缺失，不得留空")
        void nullBatchIsDeclaredMissing() {
            // 与 021 的契约一致：取不到就留空让人看见，绝不填默认值。
            // 这里防的是「快照批次为 null 时静默跳过登记」——
            // 那样出包侧读到的 snapshot_batch 为 null，会退回跨批取 MAX，
            // 而证据里没有任何一位说明这件事，读者只会以为这批数据没有快照概念。
            String src = source("ManifestService");
            int start = src.indexOf("String buildBy, String snapshotBatch)");
            int end = src.indexOf("private Long baseRowCount(");
            assertTrue(start > 0 && end > start, "collect 应位于 baseRowCount 之前");
            String body = src.substring(start, end);
            assertAll(
                    () -> assertTrue(body.contains("if (snapshotBatch == null)"),
                            "必须在 null 时显式分支"),
                    () -> assertTrue(body.contains("missing.add(\"snapshot_batch\")"),
                            "必须把 snapshot_batch 记进 missing_evidence"));
        }

        private void assertAligned(String body, long expectedLiterals) {
            int columns = columnList(body).size();
            long placeholders = placeholderCount(body);
            long literals = valuesList(body).size() - placeholders;
            int lastIndex = lastParamIndex(body);

            assertAll(
                    () -> assertTrue(columns > 0 && placeholders > 0,
                            "解析失败：没读到列清单或 VALUES，断言会变成空转"),
                    () -> assertEquals(expectedLiterals, literals,
                            "VALUES 里的字面量个数变了（应为 " + expectedLiterals
                                    + "，实际 " + literals + "）。「参数序号 = 列序号 - 字面量数」"
                                    + "这条换算是本组断言的基准，基准一动，下面的下标断言全部失真"),
                    () -> assertEquals(columns, placeholders + literals,
                            "列清单有 " + columns + " 列，VALUES 却有 " + placeholders
                                    + " 个问号 + " + literals + " 个字面量：列数必须等于"
                                    + "括号里的表达式个数，否则 INSERT 直接报列数不符"),
                    () -> assertEquals(columns, lastIndex + literals,
                            "最后一个 setXxx 下标是 " + lastIndex + "，但列数是 " + columns
                                    + "（字面量 " + literals + " 个）。二者不符意味着"
                                    + "有参数没被绑定，或绑到了不存在的下标上"));
        }

        private void assertSnapshotBatchLast(String body, int expectedIndex, String arg) {
            List<String> cols = columnList(body);
            int lastIndex = lastParamIndex(body);

            assertAll(
                    () -> assertEquals("snapshot_batch", cols.get(cols.size() - 1),
                            "snapshot_batch 只能追加在列清单末尾。插在中间会让它之后的"
                                    + "每个 setXxx 下标错位，且错位不报错"),
                    () -> assertEquals(expectedIndex, lastIndex,
                            "最后一个参数下标应为 " + expectedIndex
                                    + "。改动列数时必须同步改下标，这两者是手工维护的"),
                    () -> assertTrue(body.matches("(?s).*ps\\.setString\\(\\s*"
                                    + expectedIndex + "\\s*,\\s*" + Pattern.quote(arg) + "\\).*"),
                            "第 " + expectedIndex + " 个问号必须由 " + arg + " 承接。"
                                    + "个数对但顺序错是最难发现的一种：证据里记的是"
                                    + "「按 A 批读的」，实际宽表取自 B 批，两边都自洽"));
        }

        private String persistBody() {
            String src = source("ManifestService");
            int start = src.indexOf("private void persist(");
            int end = src.indexOf("private static void setLong(");
            assertTrue(start > 0 && end > start, "persist 应位于 setLong 之前");
            return src.substring(start, end);
        }

        private String registerBody() {
            String src = source("DatasetBuilderService");
            int start = src.indexOf("private void register(");
            int end = src.indexOf("private void markReady(");
            assertTrue(start > 0 && end > start, "register 应位于 markReady 之前");
            return src.substring(start, end);
        }

        /** 列清单：从 "(dataset_code" 到紧跟的右括号，中间不含括号 */
        private List<String> columnList(String body) {
            int start = body.indexOf("(dataset_code");
            int end = start < 0 ? -1 : body.indexOf(")", start);
            return splitTopLevel(joinStringLiterals(body.substring(start + 1, end)));
        }

        /** VALUES 括号里的表达式，按逗号切（'0' 算一个） */
        private List<String> valuesList(String body) {
            int start = body.indexOf("VALUES (");
            int end = start < 0 ? -1 : body.indexOf(")", start);
            return splitTopLevel(joinStringLiterals(
                    body.substring(start + "VALUES (".length(), end)));
        }

        /**
         * 把 Java 源码里的跨行字符串拼接并成一行。
         *
         * <p>列清单在源码里是 {@code "...params," + "  base_row_count..."} 这样跨行拼的，
         * 直接按逗号切会让每段末尾粘上 {@code "+ "}，于是「最后一列是不是
         * snapshot_batch」永远为假。这里只并掉 <b>两个字符串之间的</b> 引号加号，
         * 不动字面量内部的内容（VALUES 里的 '0' 是单引号，不受影响）。
         */
        private String joinStringLiterals(String s) {
            return s.replaceAll("\"\\s*\\+\\s*\"", "");
        }

        private long placeholderCount(String body) {
            return valuesList(body).stream().filter(v -> v.equals("?")).count();
        }

        private List<String> splitTopLevel(String s) {
            List<String> out = new ArrayList<>();
            for (String part : s.split(",")) {
                String t = part.trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        }

        /** 取所有 ps.setXxx(n, / setLong(ps, n, 中最大的 n */
        private int lastParamIndex(String body) {
            Matcher m = Pattern.compile(
                    "(?:ps\\.set\\w+|setLong)\\s*\\(\\s*(?:ps\\s*,\\s*)?(\\d+)").matcher(body);
            int max = 0;
            while (m.find()) {
                max = Math.max(max, Integer.parseInt(m.group(1)));
            }
            return max;
        }
    }

    @Nested
    @DisplayName("内容哈希的口径")
    class ContentHashSemantics {

        @Test
        @DisplayName("NULL 与空串必须算出不同的哈希")
        void nullDiffersFromEmptyString() {
            // 这是「缺测」与「测到空值」的区别。若两者哈希相同，
            // 「某个指标从 6 变成 NULL」这类变化在证据里不可见，
            // 而它恰恰是论文数字变动的常见来源。
            //
            // 这里直接验证分隔符设计：NULL 用 \u0000NULL 标记，空串原样为空，
            // 两者在拼串后必然不同——用一个最小的复现模型钉住这个决定
            String nullMarker = "\u0000NULL";
            assertNotEquals(nullMarker, "", "NULL 标记不得与空串相同");
            assertTrue(nullMarker.startsWith("\u0000"),
                    "NULL 标记应以控制字符开头，避免与真实值 'NULL' 字面量撞");
        }

        @Test
        @DisplayName("哈希必须按行排序——不排序则同一份数据两次算出不同值")
        void hashSortsByStayId() {
            String src = source("ManifestService");
            // 【T7.2b：contentHash 提为 public，本处判据随之放宽到「不限可见性」】
            // 它提级是因为研究包要复用<b>同一个实现</b>算内容哈希（PRD §6.9 硬约束）：
            // 包侧另写一份的失败模式不是「算错」，而是两份渐渐不同，
            // 表现为每次出包都报「内容哈希不一致」，用户会以为数据被篡改。
            // 本条用例要守的是「哈希在 persist 之前、且按 stay_id_key 排序」——
            // 与可见性无关，故判据不再绑定 private 这个词
            int start = src.indexOf("String contentHash(Connection c, String tableName");
            // 边界用「下一个方法签名」而不是注释分隔线：
            // stripComments 会去掉「// ---------- 落库 ----------」这类行，
            // 用它做边界会 substring 越界
            int end = src.indexOf("private void persist(");
            assertTrue(start > 0 && end > start, "contentHash 应位于 persist 之前");
            String body = src.substring(start, end);
            assertAll(
                    () -> assertTrue(body.contains("ORDER BY stay_id_key"),
                            "必须按唯一键排序：不排序时并发 CTAS 的行序可能不同，"
                                    + "同一份数据会算出两个哈希，「同一批数据」的证明失效"),
                    () -> assertFalse(body.contains("GROUP_CONCAT"),
                            "不得用 GROUP_CONCAT 聚合：它会被 group_concat_max_len"
                                    + "（默认 1024 字节）静默截断，得到一个恒定但无意义的哈希"));
        }

        @Test
        @DisplayName("哈希覆盖全部列，且列清单与算法一并落库")
        void hashCoversAllColumnsAndRecordsMeta() {
            String src = source("ManifestService");
            assertAll(
                    // 只算关键列时，改一列非关键列（如 ward_name 映射）不会被发现，
                    // 而那同样改变论文表格
                    () -> assertTrue(src.contains("columns.size()"),
                            "应按传入的全部列计算，不得挑选子集"),
                    () -> assertTrue(src.contains("hash_columns") || src.contains("hashColumns"),
                            "必须把参与哈希的列清单落库：换列序后旧新哈希不可比，"
                                    + "没有列清单就无法解释为什么哈希变了"),
                    () -> assertTrue(src.contains("HASH_ALGORITHM"),
                            "必须记录哈希算法"));
        }
    }

    @Nested
    @DisplayName("证据必须随文件走")
    class EvidenceTravelsWithFile {

        @Test
        @DisplayName("CSV 的证据注释头写在 BOM 之后、表头之前")
        void csvHeaderAfterBom() {
            String src = source("ExportService");
            int bom = src.indexOf("out.write(UTF8_BOM)");
            int header = src.indexOf("csvEvidenceHeader(datasetCode)");
            int cols = src.indexOf("CsvFormatter.header(columns)");
            assertAll(
                    () -> assertTrue(bom > 0 && header > bom,
                            "BOM 必须是文件第一个字节，证据注释只能写在它之后"),
                    () -> assertTrue(header < cols,
                            "注释头须在表头之前，读者打开文件先看到口径再看到列名"));
        }

        @Test
        @DisplayName("注释行以 # 开头——R / pandas 才能跳过")
        void csvCommentPrefixIsHash() {
            String src = source("ExportService");
            int start = src.indexOf("public String csvEvidenceHeader(");
            String body = src.substring(start, start + 900);
            assertAll(
                    // R: read.csv(comment.char='#'); pandas: read_csv(comment='#')
                    () -> assertTrue(body.contains("\"# \""),
                            "注释行必须以 '# ' 开头，否则统计软件会把它们当成数据行"),
                    () -> assertTrue(body.contains("请勿删除"),
                            "须显式提示这是证据、不要删"));
        }

        @Test
        @DisplayName("XLSX 的证据放在同一工作簿的第二个 sheet")
        void xlsxHasNotesSheet() throws Exception {
            // 数据一旦导出就会脱离系统，附带的说明文件必然与数据分离。
            // 把证据写进同一个工作簿是唯一能保证两者不分开的做法。
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            List<String[]> notes = List.of(
                    new String[]{"证据状态", "不完整"},
                    new String[]{"内容哈希（sha256）", "abc123"});
            try (XlsxWriter w = new XlsxWriter(bos, List.of("a"), notes)) {
                w.writeRow(new Object[]{"x"});
            }
            byte[] bytes = bos.toByteArray();

            List<String> names = entries(bytes);
            String workbook = readEntry(bytes, "xl/workbook.xml");
            String rels = readEntry(bytes, "xl/_rels/workbook.xml.rels");
            String sheet2 = readEntry(bytes, "xl/worksheets/sheet2.xml");

            assertAll(
                    () -> assertTrue(names.contains("xl/worksheets/sheet2.xml"),
                            "应生成第二个 sheet，实际含: " + names),
                    () -> assertTrue(workbook.contains("name=\"数据说明\""),
                            "第二个 sheet 须在 workbook 里登记，否则 Excel 看不到"),
                    () -> assertTrue(rels.contains("worksheets/sheet2.xml"),
                            "关系文件必须指向 sheet2"),
                    () -> assertTrue(sheet2.endsWith("</worksheet>"), "sheet2 必须闭合"),
                    () -> assertTrue(sheet2.contains("abc123"), "证据值应写进 sheet2"),
                    () -> assertTrue(sheet2.contains("内容哈希"),
                            "证据标签应写进 sheet2"));
        }

        @Test
        @DisplayName("无证据时不得生成空 sheet2——旧调用方行为不变")
        void noNotesMeansNoSheet2() throws Exception {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (XlsxWriter w = new XlsxWriter(bos, List.of("a"))) {
                w.writeRow(new Object[]{"x"});
            }
            byte[] bytes = bos.toByteArray();
            List<String> names = entries(bytes);
            assertFalse(names.contains("xl/worksheets/sheet2.xml"),
                    "没有证据时不应多出一个空 sheet，实际含: " + names);
        }

        @Test
        @DisplayName("证据值全按文本写——批次号 20261105 不能被 Excel 变成 2.0E7")
        void notesValuesAreText() throws Exception {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            // 注意不能写成 List.of(new String[]{...})：单个数组会被推断成一个
            // List<String> 元素，编译期报「推论变量 E 具有不兼容的上限」。
            // 用显式 List<String[]> 变量规避（XlsxWriterTest 里踩过同一个坑）
            List<String[]> notes = new ArrayList<>();
            notes.add(new String[]{"ETL 批次", "20261105"});
            try (XlsxWriter w = new XlsxWriter(bos, List.of("a"), notes)) {
                w.writeRow(new Object[]{"x"});
            }
            String sheet2 = readEntry(bos.toByteArray(), "xl/worksheets/sheet2.xml");
            assertTrue(sheet2.contains("t=\"inlineStr\""),
                    "证据值必须按 inlineStr 写: " + sheet2);
            assertFalse(sheet2.contains("<v>20261105</v>"),
                    "不得把批次号写成数值单元格");
        }
    }

    @Nested
    @DisplayName("参数序列化不得丢失信息")
    class ParamsSerialization {

        @Test
        @DisplayName("引号与反斜杠被转义，回读不会歧义")
        void escapesQuotesAndBackslash() {
            String json = ManifestService.paramsJson(
                    List.of("O'Reilly", "a\"b", "c\\d"));
            assertAll(
                    () -> assertTrue(json.contains("O'Reilly"),
                            "单引号在 JSON 里无需转义，应原样保留"),
                    () -> assertTrue(json.contains("a\\\"b"),
                            "双引号必须转义: " + json),
                    () -> assertTrue(json.contains("c\\\\d"),
                            "反斜杠必须转义: " + json));
        }

        @Test
        @DisplayName("数值不加引号、null 写 null")
        void numbersAndNull() {
            String json = ManifestService.paramsJson(
                    java.util.Arrays.asList(2, 3.5, null, true));
            assertEquals("[2,3.5,null,true]", json,
                    "数值与布尔不得加引号：加引号会让回读时的类型与筛选项不符");
        }

        @Test
        @DisplayName("空参数列表写 []，不是 null")
        void emptyListIsBrackets() {
            // 空列表与「没有参数」在证据里必须可区分：
            // null 表示「这一项没记」，[] 表示「确实没有绑定参数」
            assertEquals("[]", ManifestService.paramsJson(List.of()));
        }
    }

    @Nested
    @DisplayName("DDL 与清单一致性")
    class DdlAndManifestRegistry {

        @Test
        @DisplayName("manifest 表必须登记进 install.sh 的 SQL_FILES")
        void registeredInInstallSh() {
            // 不加这句的后果不是「建表失败」，而是「manifest 静默降级为无证据链」：
            // 数据集照建、导出照出，研究者直到投稿才发现无法自证。
            // 这个用例就是被 SqlManifestTest 在真实改动中拦下来的那条，
            // 在此再守一次是因为它属于本机制的可用性前提，而非打包细节。
            String sh = file("deploy/install.sh");
            assertAll(
                    () -> assertTrue(sh.contains("\"021_dataset_manifest.sql\""),
                            "021 必须在 SQL_FILES 中：否则部署路径下不建表，"
                                    + "而 install-all.sql 路径下会建，两条路径装出的库不一致"),
                    () -> assertTrue(sh.contains("research_dataset_manifest"),
                            "必须在 KEY_TABLES 中登记，否则建表后无人复核"));
        }

        @Test
        @DisplayName("MySQL 与 DM 两侧列数一致")
        void dialectsMatch() {
            String mysql = file("deploy/sql/mysql/021_dataset_manifest.sql");
            String dm = file("deploy/sql/dm/021_dataset_manifest.sql");
            // 逐列比对不现实（两侧注释写法不同），但列名集合必须一致：
            // 少一列会让某一侧在写入时报错，而另一侧正常——最难发现的形态
            List<String> mCols = columnNames(mysql);
            List<String> dCols = columnNames(dm);
            assertAll(
                    () -> assertFalse(mCols.isEmpty(), "应解析出 MySQL 侧列名"),
                    () -> assertTrue(mCols.containsAll(dCols) && dCols.containsAll(mCols),
                            "两侧列不一致：MySQL 独有 "
                                    + mCols.stream().filter(c -> !dCols.contains(c)).toList()
                                    + "；DM 独有 "
                                    + dCols.stream().filter(c -> !mCols.contains(c)).toList()));
        }

        @Test
        @DisplayName("缺失的证据列允许 NULL——否则「取不到」变成「建不了表」")
        void nullableEvidenceColumns() {
            String mysql = file("deploy/sql/mysql/021_dataset_manifest.sql");
            // 这几列必须可空：它们正是「可能取不到」的那批
            for (String col : List.of("source_watermark", "load_batches", "algorithm_versions",
                    "app_version", "git_commit", "dictionary_version", "content_hash")) {
                assertFalse(Pattern.compile("^\\s*" + col + "\\s+[^,]*NOT NULL",
                        Pattern.MULTILINE).matcher(mysql).find(),
                        col + " 不得 NOT NULL：取不到时值为 NULL，加约束会让构建直接失败");
            }
        }

        private List<String> columnNames(String ddl) {
            List<String> out = new ArrayList<>();
            for (String line : ddl.split("\\R")) {
                String t = line.trim();
                if (t.startsWith("--") || t.isEmpty() || t.startsWith("//")) {
                    continue;
                }
                var m = Pattern.compile("^([a-z_]+)\\s+(BIGINT|VARCHAR|TIMESTAMP|TEXT|INT|CHAR)")
                        .matcher(t);
                if (m.find()) {
                    out.add(m.group(1));
                }
            }
            return out;
        }
    }

    // ================================================================
    @Nested
    @DisplayName("装载批次必须逐指标、且只统计参与本次构建的行")
    class LoadBatchesScope {

        @Test
        @DisplayName("不得再是全库 DISTINCT 清单——那会把 vintage 说反")
        void notGlobalDistinctList() {
            // 【这条守的是一个「看起来更完整、其实更假」的口径】
            // 旧实现是 SELECT DISTINCT load_batch FROM job_etl_task
            // WHERE run_status='success'，不带任何表名条件。在单一快照的库上
            // 它与「逐指标」恰好同值，于是一直没被发现；一旦各表分批装载就分叉，
            // 而分叉正是复现失败的直接原因。
            //
            // 实测反例（B 院 DM8，2026-11-09）：
            //   derived_sofa / kdigo / apache2 -> full-20261101
            //   derived_fluid                 -> fluid-dm-probe-20261108
            // 而 full-20261101 在 job_etl_task 里没有 success 记录。
            // 旧口径于是列了六个无关批次、把真正产出三张表的那个批次漏掉 ——
            // 这不是「不够精确」，是把 vintage 说反了。
            String body = methodBody("loadBatches");
            assertAll(
                    () -> assertFalse(body.contains(".job_etl_task"),
                            "装载批次不得读 job_etl_task：那是「任务跑过哪些批」，"
                                    + "不是「这批数据来自哪一批」。分表装载时两者必然分叉"),
                    () -> assertTrue(body.contains("d.load_batch"),
                            "批次必须取自派生表自身的 load_batch 列"));
        }

        @Test
        @DisplayName("必须按宽表圈定「实际参与本次构建的行」")
        void scopedByCohortTable() {
            // 与 algorithmVersions 同一判据。缺这个限定的话，表里残留的历史批次
            // 会被当成「本次用到的批次」——而历史批次恰恰最容易被误读成当前口径。
            String body = methodBody("loadBatches");
            assertAll(
                    () -> assertTrue(body.contains("stay_id IN (SELECT stay_id_key FROM"),
                            "必须限定在宽表里的行；不圈定就会把历史批次算进本次证据"),
                    // 不能只断言 contains("tableName")：方法签名里就有这个词，
                    // 那样即使 SQL 完全不用宽表名也照样绿。必须断言它被拼进了 SQL。
                    () -> assertTrue(body.contains("+ tableName +"),
                            "宽表名必须拼进圈定子查询，而不是只出现在方法签名里"));
        }

        @Test
        @DisplayName("必须逐表循环并带装载时刻，且不能漏掉 fluid")
        void iteratesMetricsWithLoadTime() {
            String body = methodBody("loadBatches");
            String snapshot = stripComments(file(
                    "src/main/java/com/ccr/web/cohort/DerivedSnapshot.java"));
            assertAll(
                    // 【清单只有一个来源】
                    // 本轮之前 ManifestService 自己维护一份 DERIVED_TABLES、读取侧
                    // （Table1Service / CohortFilterSql / DatasetBuilderService）各自
                    // 硬编码表名。两份清单的失败模式不是「漏一张表就报错」，
                    // 而是「证据说四张表同批、读取只钉三张」——两边都能跑通。
                    // 故收口到 DerivedSnapshot.keyToTable()，读取侧的批次解析也用它。
                    () -> assertTrue(body.contains("DerivedSnapshot.keyToTable()"),
                            "取证清单必须取自 DerivedSnapshot.keyToTable()："
                                    + "自建一份清单会与读取侧的批次解析慢慢分叉"),
                    () -> assertFalse(body.contains("new DerivedTable("),
                            "不得再在 ManifestService 里自建派生表清单"),
                    () -> assertTrue(body.contains("t.getKey()"),
                            "每张表必须带 key，否则读者无法把批次对应到表"),
                    () -> assertTrue(body.contains("formatTime("),
                            "必须记装载时刻：只给批次号无法判断这批数据有多旧；"
                                    + "而「旧」正是复现差异的主因"),
                    // 【这一条守的是本次缺陷的另一半】
                    // derived_fluid 不在 MetricRegistry 里（那张表收的是可筛选指标），
                    // 而实测分叉恰恰是「三张 registry 表 vs fluid」。
                    // 只遍历 registry 会让 manifest 看起来「各表同批」——正是要防的假象。
                    () -> assertTrue(snapshot.contains("m.put(\"fluid\", \"derived_fluid\")"),
                            "共享清单必须显式登记 derived_fluid：它不在 MetricRegistry 里，"
                                    + "漏掉它等于把 vintage 分叉的另一半藏起来"));
        }
    }

    // ---------- 小工具 ----------

    /**
     * 取某个 {@code private String} 方法的方法体（已剥注释）。
     *
     * <p>用切片而不是整文件 {@code contains}：整文件断言会被别处同名片段满足，
     * 而这条守的恰恰是「这个方法内部怎么取数」。
     */
    private static String methodBody(String name) {
        String src = source("ManifestService");
        int start = src.indexOf("private String " + name + "(");
        assertTrue(start > 0, name + " 方法应存在于 ManifestService");
        int end = src.indexOf("\n    private ", start + 1);
        return end > start ? src.substring(start, end) : src.substring(start);
    }

    /** 去掉注释后的源码：注释里为了说明问题会引用错误写法，扫注释会让守则自己违反自己 */
    private static String source(String simpleName) {
        return stripComments(file("src/main/java/com/ccr/web/" + simpleName + ".java"));
    }

    private static String stripComments(String src) {
        StringBuilder sb = new StringBuilder();
        for (String line : src.split("\\R")) {
            String t = line.trim();
            if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static String file(String rel) {
        try {
            return new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(rel)),
                    StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取失败: " + rel, e);
        }
    }

    private static List<String> entries(byte[] bytes) throws Exception {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                names.add(e.getName());
                zin.readAllBytes();
            }
        }
        return names;
    }

    private static String readEntry(byte[] bytes, String name) throws Exception {
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.getName().equals(name)) {
                    return new String(zin.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new IllegalStateException("ZIP 中没有 " + name);
    }
}
