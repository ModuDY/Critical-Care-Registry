package com.ccr.web.stats.pack;

import com.ccr.stats.Descriptive;
import com.ccr.stats.HypothesisTest;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.stats.Table1Service;
import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.export.ChartFigure;
import com.ccr.web.stats.export.Figure;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 构建器的确定性守卫（T7.2c）。
 *
 * <p><b>这一批用例守的不是「能跑出 24 个文件」，而是「两次跑出的 24 个文件是不是同一份」。</b>
 * 后者是整条链路唯一无法事后补救的性质：包一旦发出去，接收方手里的那份就是终局，
 * 没有人能回去证明「它当时确实是这个内容」。
 *
 * <p>五条守卫各自的失败形态都<b>不会报错、不会崩溃、不会被 sha256sum 发现</b>：
 * <ol>
 *   <li><b>确定性</b>——某一件产物混进了时间戳/哈希序/默认 locale，
 *       22 件仍全部「格式合法」，只有把两份包并排比哈希时才发现；</li>
 *   <li><b>覆盖数</b>——{@code SHA256SUMS.txt} 少一行，{@code sha256sum -c} 仍然全 OK
 *       （它只校验列出的文件）；{@code pack_fingerprint} 少一项同理，
 *       而少掉的可能正是 {@code manifest.csv}（承载全部证据）；</li>
 *   <li><b>身份不越界</b>——{@code pack_id} 漏进那 22 件时，同一快照两次出包
 *       就不再逐字节相同，而症状是「明明没改数据，怎么两个包不一样」；</li>
 *   <li><b>ZIP entry 时间</b>——{@code sha256sum -c} 解压后逐文件全 OK，
 *       因为变的只是 ZIP 里的元数据。这条只能靠读回 entry 时间发现；</li>
 *   <li><b>{@code pack_id} 不含时间</b>——若它是时间函数，同一快照两次出包会拿到两个
 *       {@code pack_id}，「同名即同一快照」这条直觉在 {@code pack_id} 层失效
 *       （这正是架构判断 5 明确要否决的方案）。</li>
 * </ol>
 *
 * <p><b>为什么用真实 {@code PackSnapshot} 而不是 mock：</b>mock 的
 * {@code los/outcome/score} 只要各返回一个 {@code new byte[0]} 就能让测试全绿，
 * 而真实的三后端渲染恰恰是「不确定」最可能混进来的地方（PNG 的 pHYs、
 * PDF 的 Producer、SVG 的属性顺序）。用真实的 {@code Figure} + 真实后端，
 * 才能让守卫真的守住东西。
 */
class PackDeterminismGuardTest {

    // ================================================================
    @Nested
    @DisplayName("守卫 1：同一快照两次构建，22 件逐件 SHA-256 相同")
    class SameSnapshotTwice {

        @Test
        @DisplayName("先比 compute_fingerprint 再比文件哈希——判据分两步，不是一条")
        void twoBuildsProduceIdenticalBytes() {
            PackSnapshot a = snapshot("2026-11-07 22:00:00");
            PackSnapshot b = snapshot("2026-11-07 22:00:00");

            // 【第一步：比 compute_fingerprint】PRD §9.2 B3′ 的核心
            // 指纹相同而文件哈希不同 = 功能缺陷；指纹不同 = 数据变了，属预期。
            // 若不先比指纹就直接比哈希，拿一个被重算过的数据集去测会得出
            // 「这个功能做不到」的结论，而实际是数据变了
            Assumptions.assumeTrue(a.computeFingerprint().equals(b.computeFingerprint()),
                    "两次快照的 compute_fingerprint 不同（数据变了，属预期），"
                            + "此时不得判「功能做不到」——已中止而非失败");

            PackBuilder.Built ran1 = build(a, "2026-11-07 22:00:00");
            PackBuilder.Built ran2 = build(b, "2026-11-07 22:00:00");

            // 【第二步：逐件比哈希】比的是「字节」而不是「存在」，也不是「件数」
            int compared = 0;
            for (PackFile f1 : ran1.files()) {
                if (!f1.verified()) {
                    continue;
                }
                PackFile f2 = ran2.file(f1.path());
                assertNotNull(f2, "第二次构建缺少 " + f1.path());
                assertEquals(PackTextWriter.sha256Hex(f1.bytes()),
                        PackTextWriter.sha256Hex(f2.bytes()),
                        "两次构建的 " + f1.path() + " 字节不同。"
                                + "确定性一旦在某一件上失效，那一件必然是"
                                + "「格式合法、内容不同」——sha256sum 也会通过");
                compared++;
            }
            assertEquals(PackFile.VERIFIED_TOTAL, compared,
                    "比对的被校验件数必须为 22；少比一件等于那一件没有守卫");

            assertEquals(ran1.packFingerprint(), ran2.packFingerprint(),
                    "pack_fingerprint 必须相同——它是「两次出包是否同一份」的唯一值");
            assertEquals(ran1.packId(), ran2.packId(),
                    "pack_id 由 pack_fingerprint 派生，故同快照必然相同");
        }

        @Test
        @DisplayName("PACK-LOG.txt 是包内唯一允许不同的那一件（其余 22 件必须相同）")
        void onlyPackLogMayDiffer() {
            PackSnapshot a = snapshot("2026-11-07 22:00:00");
            PackSnapshot b = snapshot("2026-11-07 09:15:00");
            Assumptions.assumeTrue(a.computeFingerprint().equals(b.computeFingerprint()),
                    "指纹不同（数据变了），中止");

            PackBuilder.Built ran1 = build(a, "2026-11-07 22:00:00");
            PackBuilder.Built ran2 = build(b, "2026-11-07 09:15:00");

            // PACK-LOG 必然不同：它含时间。这条同时证明「只有它不同」——
            // 若别处也在变，上面那个用例会红，这个用例能说明「变的是它」
            PackFile log1 = ran1.file(PackBuilder.P_LOG);
            PackFile log2 = ran2.file(PackBuilder.P_LOG);
            assertNotNull(log1);
            assertNotNull(log2);
            assertFalse(PackTextWriter.sha256Hex(log1.bytes())
                            .equals(PackTextWriter.sha256Hex(log2.bytes())),
                    "PACK-LOG 含生成时间，两次必然不同。若它相同，说明时间没写进去——"
                            + "而那会让「谁什么时候给谁的」这条审计彻底失效");

            // 被校验 22 件必须仍然相同（这是「只有 PACK-LOG 不同」的另一半）
            for (PackFile f1 : ran1.files()) {
                if (!f1.verified()) {
                    continue;
                }
                PackFile f2 = ran2.file(f1.path());
                assertEquals(PackTextWriter.sha256Hex(f1.bytes()),
                        PackTextWriter.sha256Hex(f2.bytes()),
                        f1.path() + " 不该随时间变化——它只由快照内容决定");
            }
        }
    }

    // ================================================================
    @Nested
    @DisplayName("守卫 2：两个覆盖数分开断言（22 与 21 不是同一个数）")
    class CoverageCounts {

        @Test
        @DisplayName("SHA256SUMS.txt 覆盖 22 行，且不含 PACK-LOG.txt 与自身")
        void sumsCover22Lines() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");

            String sums = text(built.file(PackBuilder.P_SUMS));
            List<String> dataLines = new ArrayList<>();
            for (String line : sums.split("\n", -1)) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    dataLines.add(line);
                }
            }
            // 必须分开写：只断言「行数 > 0」等于什么都没测；
            // 而 21 与 22 混成一个断言时，写错的那个数不会被发现
            assertEquals(PackFile.VERIFIED_TOTAL, dataLines.size(),
                    "SHA256SUMS.txt 必须覆盖 22 个被校验文件。"
                            + "少一行的失败形态是 sha256sum -c 仍然全 OK——"
                            + "它只校验列出的文件，漏项不会被工具发现");
            assertTrue(sums.contains("# pack_fingerprint "),
                    "首行注释必须给出 pack_fingerprint，且以 # 开头"
                            + "（GNU coreutils 的 sha256sum -c 忽略 # 行）");
            for (String line : dataLines) {
                assertFalse(line.contains(PackBuilder.P_LOG),
                        "PACK-LOG.txt 每次不同，放进清单等于让 sha256sum -c 永远报 FAILED");
                assertFalse(line.contains(PackBuilder.P_SUMS),
                        "清单校验自身是自指环——写自身哈希时该文件还没写完");
            }
            // 格式：hash<两个空格>path。单空格会让 sha256sum 报「improperly formatted」
            for (String line : dataLines) {
                assertTrue(line.matches("[0-9a-f]{64}  \\S+"),
                        "行格式必须为 hash<两个空格>path: " + line);
            }
        }

        @Test
        @DisplayName("pack_fingerprint 覆盖 21 项（22 − INDEX.md），且确实是 21 而不是 20")
        void packFingerprintCovers21() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");

            // 直接数「能进指纹的件」：被校验 且 不是 INDEX.md
            int eligible = 0;
            for (PackFile f : built.files()) {
                if (f.verified() && !PackBuilder.P_INDEX.equals(f.path())) {
                    eligible++;
                }
            }
            assertEquals(PackBuilder.FINGERPRINT_COVERED, eligible,
                    "pack_fingerprint 覆盖数必须为 21 = 22 被校验 − INDEX.md");
            assertEquals(21, PackBuilder.FINGERPRINT_COVERED,
                    "21 这个数必须以「22 − 1」的形式被断言。"
                            + "若被改成 20，等于把 SHA256SUMS.txt 在 22 里减了两次，"
                            + "结果是漏掉 manifest.csv——而它承载全部证据项");

            // 【关键：manifest.csv 必须被覆盖】这条是「写成 20」的直接反证
            // 计算一次 pack_fingerprint 的输入串，确认里面含 manifest.csv 的路径
            String fpInput = fingerprintInputText(built.files());
            assertTrue(fpInput.contains(PackBuilder.P_MANIFEST + ":"),
                    "pack_fingerprint 的输入里必须有 manifest.csv。"
                            + "它承载「用的是哪批数据、哪版算法」的全部证据，"
                            + "漏掉它等于让证据部分不受内容指纹保护");
            assertFalse(fpInput.contains(PackBuilder.P_INDEX + ":"),
                    "pack_fingerprint 的输入里不得有 INDEX.md——"
                            + "它的对照表要列其余文件的哈希，纳进来就成环");
            // 项数：21 行 path:hash
            assertEquals(21, fpInput.split("\n", -1).length,
                    "pack_fingerprint 的输入必须是 21 行 path:hash");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("守卫 3：INDEX.md 与 analysis-config.json 不含 pack_fingerprint / pack_id")
    class NoPackIdentityLeak {

        @Test
        @DisplayName("两个文件全文都 grep 不到 pack_fingerprint 与 pack_id")
        void indexAndConfigCarryNoPackIdentity() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String packId = built.packId();
            String packFp = built.packFingerprint();

            for (String path : List.of(PackBuilder.P_INDEX, PackBuilder.P_CONFIG)) {
                String text = text(built.file(path));
                // 正则扫全文而不是只查首部：任何位置出现都算越界
                assertFalse(text.matches("(?s).*pack_fingerprint.*"),
                        path + " 不得含 pack_fingerprint。"
                                + "写进去会让「索引 → 指纹 → pack_id → PACK-LOG」多一条回边，"
                                + "同一快照两次出包就不再逐字节相同");
                assertFalse(text.matches("(?s).*pack_id.*"),
                        path + " 不得含 pack_id。它只允许进 PACK-LOG.txt 与库表");
                // 值本身也要查：光查键名挡不住「把值直接写进去」的写法
                assertFalse(text.contains(packFp),
                        path + " 不得含 pack_fingerprint 的值：" + packFp);
                assertFalse(text.contains(packId),
                        path + " 不得含 pack_id 的值：" + packId);
            }
        }

        @Test
        @DisplayName("PACK-LOG.txt 确实有 pack_id，而 SHA256SUMS.txt 正文没有")
        void packIdOnlyInLog() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String log = text(built.file(PackBuilder.P_LOG));
            assertTrue(log.contains(built.packId()),
                    "PACK-LOG.txt 必须含 pack_id——「这是哪一份内容」的唯一出处");
            assertTrue(log.contains(built.computeFingerprint()),
                    "PACK-LOG.txt 必须含完整的 compute_fingerprint（完整值只进两份文件，这是其一）");

            String sums = text(built.file(PackBuilder.P_SUMS));
            // 首行注释里有 pack_fingerprint（这是**唯一**允许出现它的地方），
            // 但正文（数据行）不得含 pack_id
            assertTrue(sums.contains(built.packFingerprint()),
                    "SHA256SUMS.txt 首行注释必须给 pack_fingerprint");
            for (String line : sums.split("\n", -1)) {
                if (line.startsWith("#")) {
                    continue;
                }
                assertFalse(line.contains(built.packId()),
                        "SHA256SUMS.txt 的正文（数据行）不得含 pack_id: " + line);
            }
        }
    }

    // ================================================================
    @Nested
    @DisplayName("守卫 6：§4.1.1 原文在 INDEX.md 与 analysis-config.json 里逐字相同（PRD §9 E4）")
    class BindingNoteIsVerbatim {

        @Test
        @DisplayName("两处都包含同一个 bindingNote(datasetCode) 的完整字符串——一个 assertEquals，不是「意思相近」")
        void sameNoteInBothFiles() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");

            // 【这是 E4 的原话：用一个 assertEquals 级别的守卫】
            // 判据是「同一个字符串在两处都完整出现」，而不是「两处都提到数据集与指纹」。
            // 后一种写法在两处措辞分叉时仍然通过，而分叉正是这一条要拦的东西
            String expected = PackTextWriter.bindingNote(s.datasetCode());
            String md = text(built.file(PackBuilder.P_INDEX));
            String json = text(built.file(PackBuilder.P_CONFIG));

            assertTrue(md.contains(expected),
                    "INDEX.md 里找不到 bindingNote(" + s.datasetCode() + ") 的完整原文。"
                            + "允许各人自行措辞的后果是有人会写成"
                            + "「本包绑定了数据集版本，结果可复现」——省掉三个限定，"
                            + "读起来更顺，也正是最危险的一句");
            // JSON 里引号转义了，故比对转义后的形态；其余字符逐字不变
            String escaped = expected.replace("\\", "\\\\").replace("\"", "\\\"");
            assertTrue(json.contains(escaped),
                    "analysis-config.json 的 binding.note 里找不到同一段完整原文。"
                            + "两处必须逐字相同——分叉的表现是「两个文件说法不一致」，"
                            + "而接收方会以为它们来自不同的包");
        }

        @Test
        @DisplayName("模板里的 DS-xxx 占位被替换成真实编码，两处替换结果仍相同")
        void placeholderIsReplacedWithRealCode() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");
            String note = PackTextWriter.bindingNote(s.datasetCode());

            assertAll(
                    // 占位符必须被替换掉：留着 DS-xxx 会让读者以为数据集编码是三个 x
                    () -> assertFalse(note.contains("DS-xxx"),
                            "bindingNote() 里仍留着 DS-xxx 占位符——"
                                    + "读者会以为数据集编码真的叫这个名字"),
                    // 两处出现（「不是从数据集 …」与「= 数据集编码 …」）都必须是真实编码
                    () -> assertTrue(note.contains("`" + s.datasetCode() + "`"),
                            "原文里两处 DS-xxx 都必须换成真实编码 " + s.datasetCode()),
                    // 同一个常量只能有一个生产入口：模板与成品的关系必须可验证
                    () -> assertEquals(note,
                            String.format(java.util.Locale.ROOT,
                                    PackTextWriter.BINDING_NOTE_TEMPLATE, s.datasetCode()),
                            "bindingNote() 必须就是「模板 + 替换数据集编码」，"
                                    + "不得另加前缀或后缀——加一句就改掉了那段冻结的承诺"));
        }

        @Test
        @DisplayName("§4.1.2 的接收方指引紧随其后，且标题逐字为「如果你拿到两份包」")
        void recipientNoteFollows() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");
            String md = text(built.file(PackBuilder.P_INDEX));

            // 位置要求：§4.1.1 原文必须出现在 §4.1.2 之前（PRD「紧接 §4.1.1 之后」）
            int bind = md.indexOf(PackTextWriter.bindingNote(s.datasetCode()));
            int recipient = md.indexOf(PackTextWriter.RECIPIENT_NOTE);
            int title = md.indexOf("如果你拿到两份包");
            assertAll(
                    () -> assertTrue(bind >= 0, "INDEX.md 里没有 §4.1.1 原文"),
                    () -> assertTrue(recipient > bind,
                            "§4.1.2 的接收方指引必须在 §4.1.1 之后（实际位次 "
                                    + bind + " → " + recipient + "）"),
                    () -> assertTrue(title >= 0 && title < recipient,
                            "标题必须逐字为「如果你拿到两份包」，且在正文之前"),
                    // 判定顺序不能反：原文里「先比三项、再判数据」的顺序必须保持。
                    // 反过来读会让接收方永远停在「不确定变了什么」
                    () -> assertTrue(recipient >= 0
                                    && md.substring(recipient).indexOf("algorithm_versions")
                                    < md.substring(recipient).indexOf("数据本身变了"),
                            "§4.1.2 必须先写「比对三项」再写「数据变了」——"
                                    + "三项是枚举过的有限项，数据变化是开放的无法枚举的"));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("守卫 4：ZIP 每个 entry 的 getTime 都是 0")
    class ZipEntryTimeIsZero {

        @Test
        @DisplayName("用 ZipInputStream 遍历全部 entry，逐个断言 time == 0")
        void everyEntryHasZeroTime() throws Exception {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            byte[] zip = built.zip();
            assertTrue(zip.length > 0, "ZIP 不应为空");

            int entries = 0;
            try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
                ZipEntry e;
                while ((e = in.getNextEntry()) != null) {
                    // 用当前时间会把「字节可变」从 1 处扩到 24 处；
                    // 而 sha256sum -c 解压后逐文件全 OK——变的只是 ZIP 元数据，
                    // 故这条只能靠读回 entry 时间发现
                    assertEquals(0L, e.getTime(),
                            "entry " + e.getName() + " 的 time 不是 0（实际 "
                                    + e.getTime() + "）。"
                                    + "它会让同一份内容在不同时刻打出不同字节的 ZIP，"
                                    + "而解压后逐文件比对完全看不出差异");
                    entries++;
                }
            }
            assertEquals(PackFile.FILE_TOTAL, entries,
                    "ZIP 内 entry 数必须为 24（22 被校验 + PACK-LOG + SHA256SUMS）");
        }

        @Test
        @DisplayName("两次构建的 ZIP 字节相同（唯一不同的 PACK-LOG 内容相同时）")
        void twoZipsAreIdenticalWhenLogIdentical() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            // 传同一个 computedAt，则连 PACK-LOG 都相同 → 整个 ZIP 必须逐字节相同。
            // 这条把「entry 时间」这条不确定源钉死：时间戳一旦混进来，
            // 即使内容全同，ZIP 也会不同
            byte[] z1 = build(s, "2026-11-07 22:00:00").zip();
            byte[] z2 = build(s, "2026-11-07 22:00:00").zip();
            assertEquals(PackTextWriter.sha256Hex(z1), PackTextWriter.sha256Hex(z2),
                    "内容全同的两份包，ZIP 也必须逐字节相同。"
                            + "不同即说明混进了时间戳（entry mtime 是最常见的一处）");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("守卫 5：pack_id 不含时间成分")
    class PackIdIsNotATimeFunction {

        @Test
        @DisplayName("两个时间不同、内容相同的快照 → pack_id 必须相同")
        void packIdIgnoresTime() {
            // 【这条是「pack_id 不是时间函数」的唯一证明】
            // 构造方式：同一份快照 + 不同的 computedAt。产物里唯一含时间的
            // 是 PACK-LOG，而它不进 pack_fingerprint——故 pack_id 不受影响。
            // 若有人把 pack_id 改成「pk + 时间戳前 12 位」，这条立刻红
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built morning = build(s, "2026-11-07 08:30:00");
            PackBuilder.Built evening = build(s, "2026-11-07 23:59:59");

            assertEquals(morning.packId(), evening.packId(),
                    "两次「出包时间」不同，pack_id 必须相同。"
                            + "它是内容身份，不是时间身份——"
                            + "若它随时间变，「同名即同一快照」这条直觉在 pack_id 层就失效了");
            assertEquals(morning.packFingerprint(), evening.packFingerprint(),
                    "pack_fingerprint 同理：它算的是 21 件被校验文件的字节，"
                            + "而那些字节不含出包时间");

            // 反面：pack_id 必须由 pack_fingerprint 派生，而不是 compute_fingerprint
            String expected = PackBuilder.PACK_ID_PREFIX
                    + morning.packFingerprint().substring(0, PackBuilder.PACK_ID_CHARS);
            assertEquals(expected, morning.packId(),
                    "pack_id 必须是 pk + pack_fingerprint 的前 12 位。"
                            + "取 compute_fingerprint 前 12 位会让它只反映「算的是同一件事」，"
                            + "一个人名不同就变成两个 pack_id");
            assertFalse(morning.packId().contains(
                            morning.computeFingerprint().substring(0, PackBuilder.PACK_ID_CHARS)),
                    "pack_id 不得等于 compute_fingerprint 的前缀——两者是不同的身份");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("自我反证：selfCheckIndex 必须真的会抛")
    class SelfCheckIndexRejects {

        @Test
        @DisplayName("反射调用私有 selfCheckIndex，传漏列一件的残缺列表 → 必须抛")
        void missingOneRowThrows() throws Exception {
            PackBuilder builder = builder();
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackSpec spec = spec();

            // 先正常构建，拿到一份完整的 24 件
            PackBuilder.Built ok = build(s, "2026-11-07 22:00:00");

            // 用它反射调私有方法，喂「原件全部」→ 不抛（证明方法与构建共存不冲突）
            Method m = PackBuilder.class.getDeclaredMethod("selfCheckIndex", List.class);
            m.setAccessible(true);
            m.invoke(builder, ok.files());

            // 再从 INDEX.md 的对照表里「漏掉一件」——做法是替换 INDEX.md 的字节，
            // 让它少列 figures/los.png。**不能只从 files 里删一件**：
            // 删一件后对照表与文件都少了，两边仍然一致，守卫不会抛——
            // 那正是「守卫看起来在工作、实际什么都没查」的形态
            List<PackFile> broken = new ArrayList<>();
            for (PackFile f : ok.files()) {
                if (PackBuilder.P_INDEX.equals(f.path())) {
                    String md = text(f);
                    String line = md.lines()
                            .filter(l -> l.contains("| figures/los.png |"))
                            .findFirst()
                            .orElseThrow(() -> new AssertionError(
                                    "INDEX.md 里找不到 figures/los.png 那一行——"
                                            + "说明它本来就没被列进去"));
                    String without = md.replace(line + "\n", "");
                    broken.add(new PackFile(f.path(), f.kind(), f.verified(),
                            PackTextWriter.utf8(without)));
                } else {
                    broken.add(f);
                }
            }

            PackBuildException ex = assertThrows(PackBuildException.class,
                    () -> invokeSelfCheck(builder, broken),
                    "对照表漏列一件时必须抛。漏列的失败模式是：接收方以为拿到了完整的包，"
                            + "而清单里也没提——比报错危险得多，因为它不会引发任何追问");
            assertTrue(ex.getMessage().contains("figures/los.png"),
                    "拒绝报文必须点名漏了哪一件具体路径，"
                            + "而不是「有一个文件未列出」: " + ex.getMessage());
        }

        @Test
        @DisplayName("对照表多列一件不存在的路径 → 也必须抛（多列同样危险）")
        void extraRowThrows() throws Exception {
            PackBuilder builder = builder();
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built ok = build(s, "2026-11-07 22:00:00");

            List<PackFile> broken = new ArrayList<>();
            for (PackFile f : ok.files()) {
                if (PackBuilder.P_INDEX.equals(f.path())) {
                    String md = text(f).replace("<!-- files:end -->",
                            "| figures/nonexistent.png | 不存在的图 | 0 | — | 是 |\n"
                                    + "<!-- files:end -->");
                    broken.add(new PackFile(f.path(), f.kind(), f.verified(),
                            PackTextWriter.utf8(md)));
                } else {
                    broken.add(f);
                }
            }

            PackBuildException ex = assertThrows(PackBuildException.class,
                    () -> invokeSelfCheck(builder, broken),
                    "对照表多列一件时也必须抛：接收方按索引找不到那个文件，"
                            + "会以为包在传输中丢了");
            assertTrue(ex.getMessage().contains("figures/nonexistent.png"),
                    "报文必须点名多列的是哪一件: " + ex.getMessage());
        }

        private void invokeSelfCheck(PackBuilder builder, List<PackFile> files) {
            try {
                Method m = PackBuilder.class.getDeclaredMethod("selfCheckIndex", List.class);
                m.setAccessible(true);
                m.invoke(builder, files);
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new AssertionError("selfCheckIndex 抛出非运行时异常", cause);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("无法反射调用 selfCheckIndex："
                        + "它的签名改动会让这条守卫彻底失效", e);
            }
        }
    }

    // ================================================================
    @Nested
    @DisplayName("序列化硬约束（BOM / 字典行数 / 无部署拓扑）")
    class SerializationHardConstraints {

        @Test
        @DisplayName("table1.csv 带 BOM，table1.md 不带——两处都加是常见错法")
        void bomOnlyOnCsv() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            byte[] csv = built.file(PackBuilder.P_TABLE1_CSV).bytes();
            byte[] md = built.file(PackBuilder.P_TABLE1_MD).bytes();

            assertTrue(hasBom(csv),
                    "table1.csv 必须带 UTF-8 BOM：Excel 双击打开无 BOM 的 UTF-8 CSV "
                            + "会把中文显示成乱码，而 Table 1 最常见的用法就是编辑直接打开");
            assertFalse(hasBom(md),
                    "table1.md **不得**带 BOM：部分 Markdown 解析器把 BOM 当正文首字符，"
                            + "首行标题会渲染成乱码方块。两处都加是常见错法");
        }

        @Test
        @DisplayName("字典 CSV 数据行数 == dictionaryRows.size() == dictionaryCounts 之和")
        void dictionaryRowCountMatches() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");

            String csv = text(built.file(PackBuilder.P_DICT));
            int dataRows = 0;
            boolean headerSeen = false;
            for (String line : csv.split("\n", -1)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                if (!headerSeen) {
                    headerSeen = true;
                    continue;
                }
                dataRows++;
            }
            assertEquals(s.dictionaryRows().size(), dataRows,
                    "字典数据行数必须等于 dictionaryRows.size()。"
                            + "若少于它，说明摊平时静默跳过了一些行——"
                            + "而那份文件形式上完全合格（存在、被清单列出、校验值通过），只缺条目");
            long sum = 0;
            for (Long v : s.dictionaryCounts().values()) {
                sum += v == null ? 0 : v;
            }
            assertEquals(sum, dataRows,
                    "字典数据行数必须等于 dictionaryCounts 逐模块之和。"
                            + "两个来源对不上时，错的一定是摊平那一步");
        }

        @Test
        @DisplayName("analysis-config.json 不含连接串、主机、端口、账号、口令、schema 名")
        void configCarriesNoDeploymentTopology() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String json = text(built.file(PackBuilder.P_CONFIG));

            // 逐项扫：任何一项出现都意味着包泄露了部署拓扑，而包会发到外部机构
            for (String forbidden : List.of("jdbc:", "mysql:", "dm:", "://",
                    "zing_ccr_db", "host", "port", "password", "username")) {
                assertFalse(json.toLowerCase().contains(forbidden.toLowerCase()),
                        "analysis-config.json 不得含「" + forbidden + "」。"
                                + "库一律称「科研库」——schema 名会暴露部署拓扑（库名含环境标识）");
            }
            // 【schema 这一项要按「键名白名单」判，不能按裸词判】
            // PRD §3.4 第一行要求本节标题就叫 schema、字段叫 schema_version，
            // 故裸词 "schema" 必然出现两次。要拦的不是这个词，而是<b>库的 schema 名</b>
            // （如 zing_ccr_db_prod）。做法：先抹掉这两个合法键，再看剩余文本里
            // 还有没有 "schema"——若还有，那一定是被当成值写进去了
            String withoutLegalKeys = json
                    .replace("\"schema\":{", "")
                    .replace("\"schema_version\"", "")
                    .replace("\"pack_rule_version\"", "");
            assertFalse(withoutLegalKeys.toLowerCase().contains("schema"),
                    "analysis-config.json 里出现了 schema 这个名字，而它只允许作为"
                            + "键名（PRD §3.4 的 schema 节）。schema 名会暴露部署拓扑"
                            + "（库名含环境标识），而包会发到外部机构");
            // 正例：必须写的东西写在
            assertTrue(json.contains("binding"), "必须写 binding");
            assertTrue(json.contains("compute_fingerprint"), "binding 必须含 compute_fingerprint");
            assertTrue(json.contains("fingerprint_inputs"), "binding 必须含 fingerprint_inputs 逐项");
            // binding.note 必须是 §4.1.1 原文（逐字，不得改写）。
            // JSON 转义后引号会变成 \"，故比对时把原文也做同样的转义再取前 20 字。
            // 取模板（不是成品）：占位符 %1$s 在 JSON 里会被替换成真实 dataset_code，
            // 故比对只能取「占位符之前」的那一段，那里的字不含变量
            String notePrefix = PackTextWriter.BINDING_NOTE_TEMPLATE.substring(0, 20)
                    .replace("\\", "\\\\").replace("\"", "\\\"");
            assertTrue(json.contains(notePrefix),
                    "binding.note 必须是 §4.1.1 原文（逐字，不得改写）。"
                            + "允许各实现自行措辞的后果是有人会写成"
                            + "「本包绑定了数据集版本，结果可复现」——那句话省掉了三个限定，"
                            + "读起来更顺，也正是最危险的一句");
            assertTrue(json.contains("derived_columns"), "必须含 derived_columns（MetricRegistry.all()）");
            assertTrue(json.contains("git_commit_missing_reason"),
                    "源码提交为 null 时必须写缺失原因——只给 null 会被读成「作者偷懒没填」");
        }

        @Test
        @DisplayName("WHERE 只含 ? 占位符，实际值在 params 数组")
        void whereHasOnlyPlaceholders() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");
            String json = text(built.file(PackBuilder.P_CONFIG));

            // 编译结果在 `compiled` 节下，**不在 `filter` 下**（§15 C14′②a）。
            // filter 是「用户提交了什么」（原文含实际取值），compiled 是「编译出什么」
            // （只含 ?）。两节混在一处时，读者无法判断某个 where 是原文还是编译结果，
            // 而这两者恰好**必须不同** —— 于是「把原文抄进方法学」与
            // 「把 ? 版当条件原文去复现」两种误读都会发生
            assertTrue(json.contains("\"compiled\""), "必须写 compiled 节");
            assertFalse(json.contains("compiled_where"),
                    "filter 下不得再有旧键 compiled_where：搬完必须当场删旧键。"
                            + "两个位置都写时「包里有 where」这条断言照样绿，"
                            + "而读者会从 filter 里读到一份不含取值的 where——"
                            + "把它当条件原文复现的人复现不出来");

            // 用 JSON 树取，不用字符串搜：字符串搜会被 filter.raw 里存的原文骗过
            // （原文本身就可能含 "where" 字样），而那正是本用例要区分的两件事
            com.fasterxml.jackson.databind.JsonNode where =
                    jsonOf(built).path("compiled").path("where_sql");
            assertEquals(s.whereClause(), where.asText(""),
                    "compiled.where_sql 必须逐字等于快照的编译结果");
            if (!where.asText("").isEmpty()) {
                assertTrue(where.asText("").contains("?"),
                        "compiled.where_sql 必须含 ? 占位符: " + where.asText(""));
                int paramsCount = s.params().size();
                int qCount = where.asText("").length() - where.asText("").replace("?", "").length();
                assertEquals(qCount, paramsCount,
                        "? 的个数必须与 params 数组长度一致——"
                                + "不一致时包里写的是「有 3 个条件但只给了 2 个值」");
            }
        }

        @Test
        @DisplayName("consistency-check.csv 恰好 11 列；差额列在必须相等项上留空（不是 0）")
        void consistencyCsvColumnsAndGap() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String csv = text(built.file(PackBuilder.P_CONSISTENCY));

            String header = null;
            List<String> dataRows = new ArrayList<>();
            for (String line : csv.split("\n", -1)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                if (header == null) {
                    header = line;
                    continue;
                }
                dataRows.add(line);
            }
            assertNotNull(header, "consistency-check.csv 没有表头");
            String[] cols = header.split(",", -1);
            assertEquals(11, cols.length,
                    "列数必须为 11（PRD §6.8 逐项数得：校验项/分组/A标签/A值/A来源/"
                            + "B标签/B值/B来源/判定/差额/说明）。实际 " + cols.length
                            + "，表头=" + header);
            assertEquals(List.of("校验项", "分组", "数字A_标签", "数字A_值", "数字A_来源",
                            "数字B_标签", "数字B_值", "数字B_来源", "判定", "差额", "说明"),
                    List.of(cols), "列序必须逐字照 PRD §6.8，顺序不得变");

            // 必须相等项（PASS 分母类）的差额必须是空，不是 0。
            // 写 0 会让人以为差额是算出来的；留空表达「这类不适用差额」
            assertFalse(dataRows.isEmpty(), "必须有数据行");
            boolean sawPassDenominator = false;
            for (String row : dataRows) {
                String[] cells = splitCsv(row);
                if (cells.length < 11 || !"PASS".equals(cells[8])) {
                    continue;
                }
                sawPassDenominator = true;
                assertEquals("", cells[9],
                        "PASS 且属于必须相等类的项，差额列必须留空（不是 0）: " + row);
            }
            assertTrue(sawPassDenominator,
                    "本用例假设 fixture 里至少有一条 PASS 项；没有则这条断言什么都没测");

            // 来源列必须写可直接复调的接口路径，参数名与控制器逐字一致。
            // 最关键的是 groupBy（不是 groupKey）：写错等于让人调不通
            assertTrue(csv.contains("/api/stats/table1"),
                    "来源列必须给出可直接复调的接口路径");
            assertTrue(csv.contains("/api/cohort/funnel"),
                    "来源列必须给出纳排漏斗的接口路径");
            // 不得含生成时间：时间只进 PACK-LOG，否则「两次出包字节相同」失效
            assertFalse(csv.matches("(?s).*\\b\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}.?"),
                    "consistency-check.csv 不得含生成时间——时间只进 PACK-LOG.txt，"
                            + "否则「两次出包字节相同」这条验收就失效了");
        }

        @Test
        @DisplayName("内容哈希项的说明列必须带「不证明包内图表与宽表一致」")
        void contentHashDisclaimerPresent() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String csv = text(built.file(PackBuilder.P_CONSISTENCY));

            // 不写这句，接收方会做一个错误外推：他以为哈希通过就等于图表是宽表算出来的，
            // 而实际不是（PRD §1.4：图表是实时算的）
            assertTrue(csv.contains(PackTextWriter.CONTENT_HASH_DISCLAIMER),
                    "内容哈希项的说明列必须带「" + PackTextWriter.CONTENT_HASH_DISCLAIMER
                            + "」。不写这句，接收方会以为哈希通过就等于图表是宽表算出来的");
        }

        @Test
        @DisplayName("字典 CSV 必须是 11 列，且表头逐字含五个原始列名")
        void dictionaryHasElevenColumns() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String csv = text(built.file(PackBuilder.P_DICT));

            String header = null;
            int dataRows = 0;
            for (String line : csv.split("\n", -1)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                if (header == null) {
                    header = line;
                    continue;
                }
                dataRows++;
            }
            assertNotNull(header, "字典 CSV 没有表头");

            String[] cols = header.split(",", -1);
            assertEquals(11, cols.length, "字典必须 11 列（PRD §3.1 第 22 件）：实际 "
                    + cols.length + " 列，表头=" + header);
            assertEquals(List.of("模块", "模块中文名", "item_code", "item_name", "item_unit",
                            "is_number", "val_min", "val_max", "risk_min", "risk_max", "io_type"),
                    List.of(cols),
                    "列序必须逐字照 PRD。五个原始列（is_number / val_min / val_max / "
                            + "risk_min / risk_max）不得被折叠成「值类型」与「参考区间」——"
                            + "审稿人问「肌酐参考区间哪来的」时，答案必须是源表的 risk_min/risk_max，"
                            + "而不是一句拼出来的「正常 0 ~ 10；危急 0 ~ 1」");

            // 每一行的列数必须与表头一致：某行少一列说明该行有字段没被写出来，
            // 而 CSV 里少列不会报错，只会让后面所有列整体左移
            for (String line : csv.split("\n", -1)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                assertEquals(11, line.split(",", -1).length,
                        "字典数据行列数必须与表头一致: " + line);
            }
            assertTrue(dataRows > 0, "字典必须有数据行");
        }
    }

    /**
     * <b>{@code filter} 节是「用户提交了什么」，恰好三个键；{@code is_empty} 的判据是两个条件。</b>
     *
     * <p><b>这条守的是什么：</b>{@code described} 与 {@code is_empty} 是包里唯一能回答
     * 「这批人到底被筛过没有」的两个字段。<b>少了它们，包完全合格</b>——24 件齐备、
     * {@code sha256sum -c} 逐行通过、分母账本齐全——只是读到 {@code {"losDaysMin":3}}
     * 的接收方无法反推「≥3 天且含不含入科当天」，而那一项会改变 n，n 改了全套图表都要改。
     *
     * <p><b>为什么「只有这三个键」也要断言：</b>{@code compiled} 节搬迁时最自然的写法是
     * 「顺手把 {@code database_alias} 也留在 {@code filter} 下」（它曾经确实在两节各写一份）。
     * 两处同值时没有任何断言会红，而改一处之后包里就有两个「库叫什么」的答案——
     * <b>两份都读得通，都不报错</b>。故键集本身是断言对象，不是文档。
     *
     * <p><b>为什么 {@code is_empty} 必须写成四条（两条正向 + 两条反向）：</b>
     * 实测过一件事——只写三条正向（空描述+空 where、空描述+手写 {@code 1=1}、
     * 有描述+where 为空）时，<b>把实现改坏成「只看 {@code described}」这四条全绿</b>。
     * 原因很直白：那三条恰好都是「{@code described} 为空」或「{@code described} 非空」
     * 的一侧，交叉的那一侧从来没被喂过。两个反向用例就是补这个交叉：
     * <ul>
     *   <li><b>描述为空 + where 非恒真</b> ⇒ 必须是 {@code false}（抓「只看 {@code described}」）；</li>
     *   <li><b>描述非空 + where 是 {@code 1=1}</b> ⇒ 必须是 {@code false}（抓「只看 where」）。</li>
     * </ul>
     */
    @Nested
    @DisplayName("P：filter 恰好 raw/described/is_empty 三键，is_empty 判据是两个条件")
    class FilterSectionIsInputOnly {

        /**
         * @see FilterSectionIsInputOnly 类注释（四条用例的分工与反证方式都写在那里）
         */
        @Test
        @DisplayName("改坏动作：filter 里多写一个 database_alias，或删掉 described / is_empty → 本用例红")
        void filterHasExactlyThreeKeys() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode filter = jsonOf(built).get("filter");
            assertNotNull(filter, "analysis-config.json 必须含 filter 节");

            List<String> keys = fieldNames(filter);
            assertEquals(List.of("raw", "described", "is_empty"), keys,
                    "filter 节必须恰好是 raw / described / is_empty 三个键，实际 " + keys + "。"
                            + "多出 database_alias 时：它既不是「用户提交了什么」也不是"
                            + "「编译出什么」，而是构建环境，只在 environment 节写一次——"
                            + "两处同值时没有任何断言会红，而改一处之后包里就有两个"
                            + "「库叫什么」的答案，两份都读得通。"
                            + "少了 described 时：接收方从 {\"losDaysMin\":3} 反推不出"
                            + "「含不含入科当天」，而那一项会改变 n。"
                            + "少了 is_empty 时：读者无法区分「这批人没筛过」与「筛过但条件忘了回显」。");

            // 反面：compiled 的那些键一个都不许留在 filter 下。
            // 这条与上面那条重复度高，但它守的是「搬迁只搬了一半」这个具体形态——
            // 那时键集断言会因为多键而红，而失败信息里点不出是哪个键搬漏了
            for (String moved : List.of("where_sql", "params", "params_note", "db_engine",
                    "group_key", "group_label", "missing_group_label", "compiled_where")) {
                assertFalse(filter.has(moved),
                        "filter 下不得出现 " + moved + "：它是「编译出什么」，归 compiled 节。"
                                + "filter.raw 含实际取值、compiled.where_sql 只含 ?，"
                                + "混在一节时读者无法判断某个 where 是原文还是编译结果——"
                                + "而这两者恰好必须不同");
            }
        }

        @Test
        @DisplayName("described 必须逐条等于 CohortFilter.describe()（「有内容」不算过）")
        void describedIsVerbatimEcho() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode filter = jsonOf(built).get("filter");

            List<String> expected = s.filter().describe();
            List<String> actual = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode n : filter.path("described")) {
                actual.add(n.asText());
            }
            assertEquals(expected, actual,
                    "filter.described 必须逐条等于 snapshot.filter().describe()。"
                            + "**不能只断言「非空」**：那样把回显写成一整句拼串也会绿，"
                            + "而拼串时「≥3 天」与「不含入科当天」被合成一句话，"
                            + "接收方无法逐条对上原始条件。期望 " + expected + "，实际 " + actual);
            assertFalse(actual.isEmpty(),
                    "本用例的 fixture 带有 losDaysMin=3.0，describe() 必须非空——"
                            + "空的话这条断言什么都没测，是 fixture 坏了不是实现坏了");
        }

        /**
         * <b>判据本身：四条交叉（两条正向 + 两条反向）+ 一条真实形态。</b>
         *
         * <p>第五条（描述非空 + where 是<b>空串</b>）与第四条走同一个分支，
         * 不增加分之覆盖，它守的是「真实会发生的输入」——WhereCheck 编译不出条件时
         * 产出的就是空串而不是 {@code 1=1}。写它的理由见 {@link #isEmptyRequiresBothConditions()}。
         *
         * <p>这是 <b>纯函数级</b>的用例，它证明的是「判据对了」；下面
         * {@link #builderFeedsBothArguments()} 才证明「构建器真的把两个条件都喂进来了」。
         * 两条不能合并：判据对但只传一个实参时，包里的值照样是错的。
         */
        @Test
        @DisplayName("改坏动作：isEmptyFilter 改成只看 described（或只看 where）→ 本用例红")
        void isEmptyRequiresBothConditions() {
            assertAll(
                    // ---- 两条正向：两个条件都成立才为 true ----
                    () -> assertTrue(PackTextWriter.isEmptyFilter(List.of(), ""),
                            "空描述 + 空 where ⇒ 必须 true（最常见形态（真正没筛过）"),
                    () -> assertTrue(PackTextWriter.isEmptyFilter(List.of(), " 1 = 1 "),
                            "空描述 + 手写 1=1 ⇒ 必须 true。**只看 where 或只看描述都不够**："
                                    + "有人确实会手写恒真 where，那时条件是「无条件」而描述是空的"),

                    // ---- 两条反向：交叉的那一侧。缺这两条时上面两条 + 第三条全绿 ----
                    () -> assertFalse(PackTextWriter.isEmptyFilter(List.of(), "s.los_days >= ?"),
                            "空描述 + where 非恒真 ⇒ **必须 false**。"
                                    + "这条抓的是「只看 described」那种改法——"
                                    + "描述为空并不等于没有筛选，条件可能写在别处"),
                    () -> assertFalse(PackTextWriter.isEmptyFilter(List.of("停留天数：≥3"), "1=1"),
                            "描述非空 + where 是 1=1 ⇒ **必须 false**。"
                                    + "这条抓的是「只看 where_sql」那种改法——"
                                    + "描述非空说明系统认为有筛选，"
                                    + "而 where 恒真说明「筛选非空却编译不出条件」，"
                                    + "那是 WhereCheck 有 fail 路径的矛盾状态，"
                                    + "包里的 is_empty 若判成 true，这个信号就丢了"),

                    // ---- 第五格：矛盾状态的**真实形态** ----
                    // 上面第四条用的是 1=1（一个假设出来的恒真式），而 WhereCheck 的
                    // fail 路径产出的其实是**空串**。两者在本实现里走同一个分支
                    // （noDescribe==false 已短路），故这一条不增加分之覆盖——
                    // 它的价值是把「真实会发生的那种输入」写进测试，
                    // 将来若有人给 whereSql 的空串加特例（"空串说明无条件"），
                    // 这一条会红，而 1=1 那一条抓不到同一个改动
                    () -> assertFalse(PackTextWriter.isEmptyFilter(List.of("停留天数：≥3"), ""),
                            "描述非空 + where 为空串 ⇒ **必须 false**。这是 WhereCheck "
                                    + "编译不出条件时包里的真实形态（不是 1=1）；"
                                    + "判成 true 时读者会以为这批人没筛过，后续所有分母都对不上"));
        }

        /**
         * <b>接线：{@code is_empty} 必须就是「拿包里自己写的 described 与 where_sql 复算」的结果。</b>
         *
         * <p><b>为什么用「自洽」而不是「等于常量」：</b>写 {@code assertFalse(is_empty)}
         * 在 fixture 上确实会绿，但有人把构建器改成「恒传空描述」时它<b>也绿</b>——
         * 那时包里 described 是空的、is_empty 是 true，两者彼此一致，只是都不对。
         * 自洽断言的形状是「包里的 is_empty 与包里的另外两个字段复算一致」，
         * 它抓不了「两个都错但彼此一致」，所以下面还有一条独立的断言把 described 钉在
         * {@code snapshot.filter().describe()} 上（见 {@link #describedIsVerbatimEcho}）。
         *
         * <p>两条合起来才是完整的：一条管「值来自哪里」，一条管「值算得对不对」。
         */
        @Test
        @DisplayName("改坏动作：构建器恒传空描述（is_empty 跟着变 true）→ 本用例红")
        void builderFeedsBothArguments() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode filter = jsonOf(built).get("filter");
            String whereSql = jsonOf(built).path("compiled").path("where_sql").asText("");

            List<String> described = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode n : filter.path("described")) {
                described.add(n.asText());
            }

            boolean recomputed = PackTextWriter.isEmptyFilter(described, whereSql);
            assertEquals(recomputed, filter.path("is_empty").asBoolean(),
                    "包里的 filter.is_empty 必须等于「用包里自己的 described 与 "
                            + "compiled.where_sql 复算」的结果。实际包内值 "
                            + filter.path("is_empty") + "，复算值 " + recomputed
                            + "。不一致说明写到包里的那个布尔不是从这两个字段算出来的——"
                            + "它可能来自另一个变量，而那个变量与写进包里的这个不是同一个");

            // 本 fixture 是「有筛选」：描述非空且 where 带 ?，故必须 false。
            // 这一条是上一条的锚：两者都错但彼此一致时（恒传空描述）只有这条会红
            assertEquals(s.filter().describe().isEmpty(), described.isEmpty(),
                    "构建器喂给 is_empty 的 described 必须来自 snapshot.filter().describe()。"
                            + "**恒传 List.of() 是最容易写出的错**："
                            + "那时包里 described 为空、is_empty 为 true，两者自洽，"
                            + "而读者会以为这批人没筛过——后面的分母全都对不上");
            assertFalse(filter.path("is_empty").asBoolean(),
                    "本 fixture 带 losDaysMin=3.0 且 where 含 ?，is_empty 必须是 false。"
                            + "若是 true，读者会把「筛过的人群 3,849」读成「全量 6,623 的一个子集"
                            + "但从没筛过」，而这个误读不会触发任何报错");
        }
    }

    /**
     * <b>节键集：读者「按节找字段」的唯一依据。</b>
     *
     * <p>这一批守的不是「字段有没有值」，而是<b>字段在哪一节、一共几个</b>。
     * 它对应的失败形态有两个，都不会报错：
     * <ol>
     *   <li><b>搬迁只搬了一半</b>——旧键留在原节、新键也写了一份。两处同值时
     *       没有任何断言会红，改一处之后包里就有两个答案，而两份都读得通；</li>
     *   <li><b>「顺手多写一个」</b>——例如把 {@code database_alias} 也从 environment
     *       复制进 {@code compiled}，理由是「它跟 where_sql 有关」。这不会破坏任何解析。</li>
     * </ol>
     *
     * <p><b>为什么键数写成「恰好 7 / 恰好 14」而不是「至少 7 / 至少 14」：</b>
     * 上界断言是唯一能抓「多写一个」的形状。下界断言抓不到第 2 类失败形态。
     *
     * <p><b>⚠️ {@code statistics} 是 14 不是 11。</b>曾有报告称「{@code statistics}
     * 应当恰好 11 键」，若照此写断言，真包上<b>必红</b>，而红的方向会诱导人去删掉
     * {@code min_group_n_rule} / {@code smd_balanced} / {@code continuous_summary}
     * 这三个<b>合法补充键</b>——它们是「数值键 + 中文说明键」分离的产物，
     * 与 {@code p_correction} / {@code p_correction_note} 拆开同源。删掉是真实损失：
     * 接收方读得到 0.05，读不出「为什么是 0.05、小样本时怎么办」。
     */
    @Nested
    @DisplayName("Q：compiled 恰好 7 键 / statistics 恰好 14 键 / 顶层 10 必在、至多 12")
    class ConfigSectionKeySets {

        /**
         * <b>改坏动作：把 {@code db_engine} 移回 {@code filter}，或删掉
         * {@code params_note}，或往本节复制 {@code database_alias} → 本用例红。</b>
         *
         * <p>顺序也在断言里：{@code where_sql} 必须先于 {@code params}（读者按
         * 「SQL → 占位符对应值」的顺序读），{@code params_note} 必须紧跟 {@code params}
         * （它是后者的注脚，隔开就成了对整节的注脚）。
         */
        @Test
        @DisplayName("compiled 恰好 7 键，顺序即读者读它的顺序")
        void compiledHasExactlySevenKeys() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode compiled = jsonOf(built).get("compiled");
            assertNotNull(compiled, "analysis-config.json 必须含 compiled 节");

            List<String> keys = fieldNames(compiled);
            assertEquals(List.of("where_sql", "params", "params_note", "db_engine",
                            "group_key", "group_label", "missing_group_label"), keys,
                    "compiled 节必须恰好是这 7 个键（实际 " + keys + "）。"
                            + "多出 database_alias 时：它描述的是构建环境，environment 节已有一份，"
                            + "两处同值时没有任何断言会红。"
                            + "少了 db_engine 时：同一段 WHERE 在 MariaDB 与 DM8 上行为不同"
                            + "（本项目有 LENGTH_IN_CHAR 的教训），缺族名则 where_sql 是一条"
                            + "**能被错误执行**的 SQL，而不是一条说明。"
                            + "少了 group_label / missing_group_label 时：读者会把"
                            + "「（缺失）」当成一个真实取值得出临床结论。");
        }

        /**
         * <b>改坏动作：删掉三个补充键之一（让 14 变 13），或多写一个散文键 → 本用例红。</b>
         *
         * <p>用集合比而不是 {@code size()==14}：失败信息要能点出<b>是哪个键</b>。
         * 只报「期望 14 实际 13」时，下一次改动还要再花一轮才定位。
         */
        @Test
        @DisplayName("statistics 恰好 14 键：11 个阈值键 + 3 个补充键（不是 11）")
        void statisticsHasExactlyFourteenKeys() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode stats = jsonOf(built).get("statistics");
            assertNotNull(stats, "analysis-config.json 必须含 statistics 节");

            java.util.Set<String> expected = new TreeSet<>(List.of(
                    // ---- 判据（写方法学要抄的就是这 11 个）----
                    "alpha", "min_group_n", "smd_balanced", "los_bucket_max_days",
                    "sofa_usable_missing", "normality_rule", "rounding",
                    "continuous", "categorical", "smd", "p_correction",
                    // ---- 补充键：中文说明，与上面某些键成对 ----
                    "min_group_n_rule", "p_correction_note", "continuous_summary"));
            java.util.Set<String> actual = new TreeSet<>(fieldNames(stats));

            java.util.Set<String> missing = new TreeSet<>(expected);
            missing.removeAll(actual);
            java.util.Set<String> extra = new TreeSet<>(actual);
            extra.removeAll(expected);
            assertAll(
                    () -> assertTrue(missing.isEmpty(),
                            "statistics 缺少键 " + missing + "。**不要用删键来让本用例变绿**："
                                    + "min_group_n_rule / p_correction_note / continuous_summary "
                                    + "是刻意与数值键成对的中文说明，删掉后读者读得到 0.05，"
                                    + "却读不出「小样本时怎么办、做了哪种校正」。"),
                    () -> assertTrue(extra.isEmpty(),
                            "statistics 多出未声明的键 " + extra + "。新增阈值请同时改本用例的"
                                    + "期望集合——这一步的意义就是逼改动者读一遍这段说明："
                                    + "该节是「判据」而不是「备注」，散文进这里会被当成判据抄走。"),
                    () -> assertEquals(14, actual.size(),
                            "statistics 必须是 14 键（实际 " + actual.size() + "：" + actual + "）。"
                                    + "**不是 11**：11 是「阈值键」的个数，另 3 个是与它们成对的"
                                    + "中文说明键。按 11 写断言会在真包上必红，"
                                    + "而红的方向是去删那三个键。"));
        }

        /**
         * <b>顶层键：10 个必在 + 2 个条件写入。</b>
         *
         * <p><b>为什么不断言「恰好 11」：</b>顶层实际是 <b>12 个声明、其中 2 个在
         * {@code if} 内写入</b>（{@code denominators} 与 {@code denominator_relations}，
         * 条件分别是账本/关系表非空）。故：
         * <ul>
         *   <li>两者都成立时 = <b>12</b>；</li>
         *   <li>只一个成立时 = 11；</li>
         *   <li>都不成立（空列表路径）= <b>10</b>。</li>
         * </ul>
         * 写 {@code assertEquals(11, …)} 只在第三种以外的某一种上偶然成立，
         * 换一个 fixture 就假红——而假红的代价是有人去「修」正确的代码。
         * 故本条锚的是<b>声明键集合</b>：必在的 10 个一个不许少，出现未声明的键即为红，
         * 总数落在 [10, 12] 内。
         *
         * <p>两个条件键单独守：在<b>本 fixture</b>（账本非空）上必须都在，
         * 这条同时防「账本悄悄变成空列表」——那时总数会静默退到 10，
         * 而 {@code [10,12]} 区间断言照样绿。
         */
        @Test
        @DisplayName("顶层：10 个必在、未声明键即红、本 fixture 上两个条件键必须在")
        void topLevelKeysAreTenPlusTwoConditional() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            List<String> keys = fieldNames(jsonOf(built));

            List<String> mustHave = List.of("schema", "binding", "filter", "compiled",
                    "charts", "statistics", "evidence", "versions", "environment",
                    "derived_columns");
            List<String> conditional = List.of("denominators", "denominator_relations");
            List<String> declared = new ArrayList<>(mustHave);
            declared.addAll(conditional);

            java.util.Set<String> extra = new TreeSet<>(keys);
            extra.removeAll(declared);

            assertAll(
                    () -> assertTrue(keys.containsAll(mustHave),
                            "顶层缺少必在键：实际 " + keys + "，必须包含 " + mustHave),
                    () -> assertTrue(extra.isEmpty(),
                            "顶层出现未声明的键 " + extra + "。**这一条抓的是「顺手加一节」**："
                                    + "多出来的键不会破坏解析，故没有任何下游会报错，"
                                    + "而接收方按 INDEX.md 的节清单去对时会对不上。"),
                    () -> assertTrue(keys.size() >= 10 && keys.size() <= 12,
                            "顶层键数必须落在 [10, 12]（实际 " + keys.size() + "：" + keys + "）。"
                                    + "少于 10 说明有必在键被条件化；多于 12 说明多写了节。"),
                    () -> assertTrue(keys.containsAll(conditional),
                            "本 fixture 的账本与关系表都非空，故 denominators 与 "
                                    + "denominator_relations 都必须写出（实际 " + keys + "）。"
                                    + "缺一个时总数退到 11、缺两个退到 10，而 [10,12] 区间断言"
                                    + "照样绿——故这两个键必须单独守。"));
        }

        /**
         * <b>{@code compiled.missing_group_label} 的正面断言。</b>
         *
         * <p>此前该键在全仓测试里<b>只有反向断言</b>（「不许留 {@code filter} 下」那个循环），
         * 故把它写成 {@code null}、写成空串、写成另一件产物的标签，<b>四种写法全绿</b>。
         *
         * <p>判据锚在 {@link Table1Service#MISSING_GROUP} 上而不是字面量上：这个标签
         * 同时出现在真实表头与三件产物里，写死任意一种拼写都会在另一次改动后失配——
         * 而失配的后果是接收方按半角去 grep 表头 0 命中，得出「本包没有缺失组」，
         * 进而把那个组里的例数当成一个真实取值范围。
         */
        @Test
        @DisplayName("compiled.missing_group_label 必须等于 Table1Service.MISSING_GROUP")
        void missingGroupLabelIsTheTable1Label() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode compiled = jsonOf(built).path("compiled");

            // fixture 的 table1 带 groupKey=deceased，故缺失组标签必然写出
            assertEquals("deceased", compiled.path("group_key").asText(),
                    "本 fixture 是「有分组」，group_key 必须是 deceased——否则下面的断言"
                            + "测的是「无分组时不写标签」，那是另一件事");
            assertEquals(Table1Service.MISSING_GROUP,
                    compiled.path("missing_group_label").asText(null),
                    "missing_group_label 必须等于 Table1Service.MISSING_GROUP（实际 "
                            + compiled.path("missing_group_label") + "）。"
                            + "这个键的作用是告诉接收方「表里那一列不是真实取值」，"
                            + "写成 null 或空串时读者会把它当成一个类别；"
                            + "写成半角括号时读者按表头原样 grep 会 0 命中。");
        }

        /**
         * <b>同一个标签在三件产物里必须是同一个字符串。</b>
         *
         * <p>实测缺陷：{@code table1/service} 的常量是全角「（缺失）」（注释写明刻意，
         * 避免与真实类别名冲突），而 {@code table1.csv} 的说明行与 {@code table1.md}
         * 的第 4 条脚注曾手写成半角「(缺失)」。<b>三件产物两个答案，而现在两边都取常量。</b>
         *
         * <p><b>为什么这条缺陷能活到今天：</b>按两种拼写分别 grep 各得 1，
         * 「命中一次」这件事本身就是自证——谁也没发现两边不一致。
         * 故断言必须<b>同时</b>判「全角在」与「半角不在」，只判一侧仍会漏。
         */
        @Test
        @DisplayName("table1 两件的缺失组标签 = 常量，且不得出现半角拼写")
        void table1ArtifactsShareOneMissingLabel() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String csv = text(built.file(PackBuilder.P_TABLE1_CSV));
            String md = text(built.file(PackBuilder.P_TABLE1_MD));

            String label = Table1Service.MISSING_GROUP;
            String half = label.replace('\uFF08', '(').replace('\uFF09', ')');

            assertAll(
                    () -> assertTrue(csv.contains(label),
                            "table1.csv 的说明行必须引用常量标签「" + label + "」"),
                    () -> assertTrue(md.contains(label),
                            "table1.md 的第 4 条脚注必须引用常量标签「" + label + "」"),
                    () -> assertFalse(csv.contains(half),
                            "table1.csv 不得出现半角「" + half + "」：与表头全角不一致时，"
                                    + "接收方按半角 grep 表头 0 命中，会把缺失组当真实类别"),
                    () -> assertFalse(md.contains(half),
                            "table1.md 不得出现半角「" + half + "」，理由同 table1.csv"));
        }
    }

    /**
     * <b>{@code statistics} 里的散文必须与真正写表格的格式化器一致。</b>
     *
     * <p>这一节最危险的错法不是「写错一个字」，而是<b>写了一个看起来合理的数</b>：
     * 「p 保留 4 位」读起来比「3 位」更专业，「连续变量保留 2 位」也符合很多期刊要求——
     * 而实际格式化器给的是 3 位与 1 位。复现者拿包里声明的位数去复算，得到
     * 0.0123，表里是 0.012，于是结论是<b>「我复现失败」</b>——
     * 而真正失败的是这段声明，且它不会报错、不会崩溃、sha256sum 也发现不了。
     *
     * <p><b>为什么要同时钉「格式化器」与「散文里的数」：</b>只钉一侧时，
     * 改另一侧照样绿。两边都钉住，任何一边单独改动都会红，
     * 而红的失败信息会告诉改动者「另一边也要改」。
     */
    @Nested
    @DisplayName("R：statistics 的位数与形态声明必须与实际格式化器一致")
    class StatisticsClaimsMatchTable {

        /**
         * <b>改坏动作：把 {@code formatP()} 的 {@code %.3f} 改成 {@code %.4f} → 本用例红。</b>
         *
         * <p>三个值分别守三件事：3 位、{@code <0.001} 的字面量转义、以及
         * <b>不输出 0.000</b>（p 恰为 0 时小数格式会给出 0.000，读者会误以为算错了）。
         */
        @Test
        @DisplayName("表内 p 是 3 位小数；<0.001 走字面量")
        void pIsPrintedWithThreeDecimals() {
            assertEquals("0.123",
                    new HypothesisTest.TestResult("chi2", 3.0, 1.0, 0.123456, null).formatP(),
                    "表内 p 必须是 3 位小数。声明（statistics.rounding）与这里不一致时，"
                            + "复现者会按声明的位数复算，然后把 0.0123 vs 0.012 判成复现失败");
            assertEquals("<0.001",
                    new HypothesisTest.TestResult("chi2", 3.0, 1.0, 0.0009, null).formatP(),
                    "pValue < 0.001 必须输出字面量 <0.001，不许输出 0.001 或 0.000");
            assertEquals("<0.001",
                    new HypothesisTest.TestResult("chi2", 3.0, 1.0, 0.0, null).formatP(),
                    "p 恰为 0 时同样走 <0.001，绝不输出 0.000——"
                            + "0.000 会让读者以为「完全没有差异」而不是「小于千分之一」");
        }

        /**
         * <b>改坏动作：把 {@code Descriptive.Line.round()} 的 {@code %.1f} 改成 {@code %.2f} → 本用例红。</b>
         *
         * <p>取 {@code n = 6}（&lt; 8 判非正态），故走「中位数 [Q1, Q3]」分支；
         * 断言方式是「文本里每一段小数都恰好 1 位」，而不是比对整串——
         * 整串比对会把「数字对不对」和「位数对不对」混成一条失败信息。
         */
        @Test
        @DisplayName("表内连续变量是 1 位小数（不是 2 位）")
        void continuousCellIsPrintedWithOneDecimal() {
            String cell = Descriptive.describeContinuous(
                    List.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0), false).format();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\.(\\d+)").matcher(cell);
            int seen = 0;
            while (m.find()) {
                seen++;
                assertEquals(1, m.group(1).length(),
                        "连续变量单元格里的每个数都必须是 1 位小数，实际单元格为「" + cell + "」。"
                                + "改成 2 位会让包内声明（1 位）与表内取值（2 位）不一致，"
                                + "而两份都看起来对");
            }
            assertTrue(seen >= 2,
                    "本用例要求单元格里至少有 2 个带小数的数（中位数与四分位数），"
                            + "实际「" + cell + "」——fixture 或分支选错了，"
                            + "这条断言就什么都没测");
        }

        /**
         * <b>改坏动作：把 {@code rounding} 的「3 位」改回「4 位」，或改回「均保留 2 位」→ 本用例红。</b>
         *
         * <p>读的是<b>产物里</b>的那段文字，不是源码里的字符串：源码里拼串时
         * 断行位置会变、引号风格会变，只有产物里的那段是接收方真正看到的。
         * 同时断言旧错法<b>不得复活</b>——「4 位」与「均保留 2 位」是本条要防的两种原话。
         */
        @Test
        @DisplayName("rounding 的声明与上面两条实测位数一致")
        void roundingTextDeclaresTheSameNumbers() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String rounding = jsonOf(built).path("statistics").path("rounding").asText("");
            assertFalse(rounding.isEmpty(), "statistics.rounding 必须存在且非空");

            assertAll(
                    () -> assertTrue(rounding.contains("p 保留 3 位"),
                            "rounding 必须声明 p 为 3 位（实际：" + rounding + "）"),
                    () -> assertTrue(rounding.contains("1 位小数"),
                            "rounding 必须声明连续变量按 1 位小数显示（实际：" + rounding + "）"),
                    () -> assertFalse(rounding.contains("p 保留 4 位"),
                            "旧错法「p 保留 4 位」不得复活：表里是 3 位"),
                    () -> assertFalse(rounding.contains("均保留 2 位"),
                            "旧错法「连续变量…均保留 2 位」不得复活：2 位的原始值不随本包发出，"
                                    + "这句话在包内无法兑现"),
                    () -> assertTrue(rounding.contains("<0.001"),
                            "rounding 必须写明 <0.001 的字面量转义，否则读者会把 0.001 当成实测值"));
        }

        /**
         * <b>{@code continuous} 的形态句必须<b>引用</b> {@code CONTINUOUS_SHAPE}，不是逐字副本。</b>
         *
         * <p><b>本条不重复 {@link EvidenceAndStatisticsArePresent#continuousCarriesBothHalves()}：</b>
         * 那条查「两半都在」（内容覆盖），本条查「两处是同一个字符串」（结构）。
         *
         * <p><b>⚠️ 产物侧的断言单独是盲的，这一点实测过：</b>把
         * {@code + CONTINUOUS_SHAPE} 换回逐字副本之后，产物侧那三条
         * （{@code contains} / {@code startsWith} / 不含 {@code median[IQR]}）<b>全绿</b>——
         * 因为「逐字副本」的值<b>就是常量值</b>。故
         * {@code contains(某个常量的值)} <b>在结构上不可能</b>区分「引用」与「复制」。
         * 能区分的只有源码文本：{@code + CONTINUOUS_SHAPE} 的出现次数。
         *
         * <p>这正是本类反复在防的弱判据形态：断言写得像在守结构，实际只守住了值。
         */
        @Test
        @DisplayName("continuous 的形态句必须引用 CONTINUOUS_SHAPE（副本时产物侧全绿，只有源码侧会红）")
        void continuousShapeIsSharedWithSummary() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode stats = jsonOf(built).path("statistics");
            String continuous = stats.path("continuous").asText("");
            String summary = stats.path("continuous_summary").asText("");

            // ---- 产物侧：两处都含同一个形态句（内容对，但区分不了引用与复制）----
            assertAll(
                    () -> assertTrue(continuous.contains(PackTextWriter.CONTINUOUS_SHAPE),
                            "continuous 的「统计量形态」半句必须取自 CONTINUOUS_SHAPE，"
                                    + "实际：" + continuous),
                    () -> assertTrue(summary.startsWith(PackTextWriter.CONTINUOUS_SHAPE),
                            "continuous_summary 必须以同一个 CONTINUOUS_SHAPE 开头，"
                                    + "实际：" + summary),
                    () -> assertFalse(continuous.contains("median[IQR]"),
                            "不得出现与「中位数 [Q1, Q3]」并列的另一种写法："
                                    + "两处各写一遍正是本条要防的形态"));

            // ---- 源码侧：必须是引用（这一条才真正抓「逐字副本」）----
            String src = stripJavaComments(readSource("src/main/java/com/ccr/web/stats/pack/"
                    + "PackTextWriter.java"));
            assertEquals(1, countOf(src, "+ CONTINUOUS_SHAPE"),
                    "PackTextWriter 源码里必须恰好有一处 `+ CONTINUOUS_SHAPE`"
                            + "（即 continuous 的形态半句）。写成逐字副本时这里是 0，"
                            + "而上面三条产物断言全绿——那正是「改一处漏一处」的起点："
                            + "两份都在、都读得通、互相矛盾。");
        }
    }

    @Nested
    @DisplayName("两个版本号必须同源（PACK_FORMAT_VERSION / PACK_RULE_VERSION）")
    class VersionPairStaysInSync {

        /**
         * <b>为什么这条必须有：</b>两个版本号分别出现在不同产物里——
         * {@code PACK_FORMAT_VERSION}（字符串 {@code "1.0"}）进 {@code INDEX.md} 与
         * {@code PACK-LOG.txt}，{@code PACK_RULE_VERSION}（整数 {@code 1}）进
         * {@code analysis-config.json} 的 {@code schema} 节。
         * 它们描述的是同一件事（包内字段规则版本），故必须一起变。
         *
         * <p><b>失败形态不报错：</b>只改一个的话，包里两份文件各自都「看起来对」，
         * 而接收方读 {@code INDEX} 说是第 1 版、读 JSON 说是第 2 版时会以为拿到了混合包。
         * 更麻烦的是复现者按错的版本号去找对应字段规则，找不到也不会怀疑版本号。
         *
         * <p>本条断言「派生关系」而不是「两个都是 1」：写死数字的话，
         * 改 {@code PACK_FORMAT_VERSION} 时由于本守卫也写死 1，它会继续绿。
         */
        @Test
        @DisplayName("PACK_RULE_VERSION 必须是 PACK_FORMAT_VERSION 的主版本号")
        void ruleVersionDerivesFromFormatVersion() {
            String format = PackTextWriter.PACK_FORMAT_VERSION;
            String major = format.split("\\.")[0];
            assertEquals(Integer.parseInt(major), PackTextWriter.PACK_RULE_VERSION,
                    "PACK_RULE_VERSION 必须等于 PACK_FORMAT_VERSION（" + format
                            + "）的主版本号。两者描述的是同一件事（包内字段规则版本），"
                            + "分别进 analysis-config.json 与 INDEX.md/PACK-LOG——"
                            + "只改一个会出现「JSON 说第 " + PackTextWriter.PACK_RULE_VERSION
                            + " 版、PACK-LOG 说 " + format + "」");
        }

        @Test
        @DisplayName("两个版本号都必须真的出现在对应产物里")
        void bothVersionsLandInTheirOwnFiles() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");

            String json = text(built.file(PackBuilder.P_CONFIG));
            assertTrue(json.contains("\"pack_rule_version\":" + PackTextWriter.PACK_RULE_VERSION),
                    "analysis-config.json 的 schema 节必须含 pack_rule_version="
                            + PackTextWriter.PACK_RULE_VERSION + "。缺它时"
                            + "复现者无法判断「缺某个字段」是格式旧还是包坏了");
            assertTrue(json.contains("\"schema_version\":" + PackTextWriter.PACK_RULE_VERSION),
                    "schema_version 与 pack_rule_version 必须同值（PRD §3.4 的 schema 节同时要求两者）");

            assertTrue(text(built.file(PackBuilder.P_LOG)).contains(PackTextWriter.PACK_FORMAT_VERSION),
                    "PACK-LOG.txt 必须含 pack_format_version="
                            + PackTextWriter.PACK_FORMAT_VERSION
                            + "：它是给人读的包版本，也是审计追「这一次外发用的是哪版规则」的线索");
        }
    }

    @Nested
    @DisplayName("C12：analysis-config.json 的分母账本必须 13 项逐项齐全")
    class DenominatorLedgerIsComplete {

        /**
         * <b>PRD §3.4.1 原表的 13 个 id，逐字。</b>
         *
         * <p>PRD 那张表是 10 行，但其中两行各挤着三个 id。按「十项」实现会漏掉
         * 每行第二、三个 id——而它们看起来像同一件事的三个侧面，实际是三个独立分母
         * （架构设计 §5.5.1 先纠正过这个数）。
         */
        private static final List<String> PRD_IDS = List.of(
                "base", "cohort", "table1_total", "dataset_row_count",
                "los_total", "los_counted",
                "outcome_total", "outcome_settled", "outcome_unknown",
                "score_cohort_total", "score_cohort_scored", "score_scored_n",
                "dictionary_total");

        /**
         * 每一项必须有五个键，<b>一个都不能少</b>。
         *
         * <p>缺 {@code definition} 时这一行退化成「一个数字 + 一个 id」——读者知道
         * 6,623 叫什么，但不知道该按什么条件重算；缺 {@code source_api} 时他连去哪
         * 调都不知道。两种缺失都不会报错，只会让那一节变得不可用。
         */
        @Test
        @DisplayName("denominators 恰好 13 项，id 与 PRD 原表逐字一致，每项五键齐全")
        void ledgerHasThirteenItemsWithFiveKeys() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode root = jsonOf(built);
            com.fasterxml.jackson.databind.JsonNode dens = root.get("denominators");

            assertNotNull(dens, "analysis-config.json 必须含 denominators 节（PRD §3.4.1）。"
                    + "缺它时 6,623 在包里的三个含义无人能分清，"
                    + "两年后的人复现出 6,623 或 5,000 都无法判断对不对");
            assertTrue(dens.isArray(), "denominators 必须是数组（PRD 原文 relations[] 并列）");
            assertEquals(PRD_IDS.size(), dens.size(),
                    "分母必须是 13 项（PRD §3.4.1 表 10 行，其中两行各含三个 id）。"
                            + "实际 " + dens.size() + " 项");

            List<String> ids = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode n : dens) {
                String id = n.path("id").asText(null);
                assertNotNull(id, "每项必须有 id");
                ids.add(id);

                for (String key : List.of("id", "label", "value", "definition", "source_api")) {
                    assertTrue(n.has(key),
                            "分母项「" + id + "」缺字段 " + key
                                    + "。缺 definition 时读者知道这个数叫什么、"
                                    + "但不知道该按什么条件重算；缺 source_api 时连去哪调都不知道");
                }
                assertFalse(n.path("label").asText("").isBlank(), "分母项「" + id + "」的 label 不得为空");
                assertFalse(n.path("definition").asText("").isBlank(),
                        "分母项「" + id + "」的 definition 不得为空。"
                                + "**找不到出处的定义宁可不写这一项**，不许编一句看似合理的");
                // 【包内不许出现内部文档名】
                // 「七项 vs 六项」「los_hours vs in_depart_time」这类与 PRD 的差异，
                // 该写在源码 javadoc 里给维护者看，不该写进 definition 给接收方看。
                // 接收方不知道 PRD 是什么：他读到「PRD 说七项但代码是六项」时，
                // 唯一能做的判断是「这份包自己都没定下来」，而他会去数那六项、
                // 数出六个、然后怀疑是自己的问题。
                // 这句的代价是一行断言，收益是挡住「把开发期争论当成结论外发」。
                assertFalse(n.path("definition").asText("").contains("PRD"),
                        "分母项「" + id + "」的 definition 不得出现「PRD」。"
                                + "包内只写代码事实；内部文档名与「PRD 说 X、代码是 Y」"
                                + "这类差异说明留在 javadoc 里，不给接收方看");
                // source_api 只写相对路径，不带 host（PRD §3.4「不写项」表）
                String api = n.path("source_api").asText("");
                assertTrue(api.startsWith("/api/"),
                        "分母项「" + id + "」的 source_api 必须以 /api/ 开头（只写相对路径）：" + api);
                assertFalse(api.contains("://"),
                        "source_api 不得带 host —— 部署拓扑是外发材料里最不该出现的一类信息");
            }
            assertEquals(PRD_IDS, ids,
                    "id 顺序与名字必须逐字照 PRD §3.4.1 的表序。"
                            + "顺序即行序：读者逐行对照时不该跳行");
        }

        /**
         * <b>账本里的 value 必须与 denominators map 同源。</b>
         *
         * <p>这两处若各算一遍，分叉的失败形态是「INDEX.md 说 6,623、JSON 说 6,624」——
         * 两份文件各自都通顺，而没有任何测试会红。这正是本包里反复出现的同一类缺陷。
         *
         * <p>只比对两者共有的 4 个键（{@code base/cohort/table1_total/dictionary_total}）：
         * 其余 9 项是从 {@code PackMeasures} 的字段直取，map 里本来就没有对应键
         * （{@code denominators} 是「页面上要显示的 n」，账本是「复现时要算的 n」）。
         */
        @Test
        @DisplayName("账本的 base/cohort/table1_total/dictionary_total 与 denominators map 同值")
        void ledgerValuesAgreeWithDenominatorMap() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode dens = jsonOf(built).get("denominators");
            assertNotNull(dens);

            Map<String, Long> map = PackConsistencyChecker.denominators(
                    PackMeasures.fromSnapshot(s));
            Map<String, String> mapKeyOfId = Map.of(
                    "base", "base",
                    "cohort", "cohort",
                    "table1_total", "table1",
                    "dictionary_total", "dictTotal");

            for (Map.Entry<String, String> e : mapKeyOfId.entrySet()) {
                com.fasterxml.jackson.databind.JsonNode item = null;
                for (com.fasterxml.jackson.databind.JsonNode n : dens) {
                    if (e.getKey().equals(n.path("id").asText())) {
                        item = n;
                    }
                }
                assertNotNull(item, "账本缺 " + e.getKey());
                assertEquals(map.get(e.getValue()).longValue(), item.path("value").asLong(),
                        "账本里 " + e.getKey() + " 的值必须等于 denominators map 的 "
                                + e.getValue() + "。两处各算一遍时，分叉的表现是"
                                + "「INDEX.md 写一个数、JSON 写另一个数」，而两份都通顺");
            }
        }

        /**
         * <b>{@code relations[]} 必须同时出现两种 kind。</b>
         *
         * <p>只写「必须相等」时，读者看到 {@code los_total 6,515 < cohort 6,623} 会
         * 当成数据缺失去查；只写「允许不等」时，他会以为任何不等都正常、
         * 连「table1 与漏斗本该相等」这条也不查了。**PRD C12 原文把「只写前者」
         * 直接判为不合格。**
         */
        @Test
        @DisplayName("relations 同时含 must_equal 与 may_differ，且覆盖 PRD 点名的六条不等")
        void relationsCarryBothKinds() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode rel = jsonOf(built).get("denominator_relations");
            assertNotNull(rel, "analysis-config.json 必须含 denominator_relations 节（PRD §3.4.1）");
            assertTrue(rel.isArray());

            int mustEqual = 0;
            int mayDiffer = 0;
            for (com.fasterxml.jackson.databind.JsonNode n : rel) {
                String kind = n.path("kind").asText("");
                assertFalse(n.path("rule").asText("").isBlank(), "每条关系必须有 rule");
                assertFalse(n.path("explain").asText("").isBlank(),
                        "每条关系必须有 explain —— 「只是不报错」是不够的，差额原因必须写出来");
                if ("must_equal".equals(kind)) {
                    mustEqual++;
                } else if ("may_differ".equals(kind)) {
                    mayDiffer++;
                } else {
                    fail("relations 的 kind 只允许 must_equal / may_differ，实际：" + kind);
                }
            }
            assertEquals(3, mustEqual,
                    "必须相等组要有三条：cohort=table1_total、cohort=dataset_row_count、"
                            + "cohort=三图 cohortTotal。实际 " + mustEqual);
            assertTrue(mayDiffer >= 6,
                    "允许不等组至少六条（los_total≤cohort、los_counted≤los_total、"
                            + "outcome_settled≤outcome_total、score_cohort_scored≤score_cohort_total、"
                            + "score_scored_n≤score_cohort_scored、dictionary_total≠dataset_column_count）。"
                            + "实际 " + mayDiffer + " 条");
        }

        /**
         * <b>那句「三者不相等不是数据错误，是三种统计单元」必须逐字进 JSON。</b>
         *
         * <p>它要能被整句摘抄进论文方法学章节，故比对的是常量本身，不是
         * {@code contains("三种统计单元")} 这种弱判据——弱判据在被改成
         * 「三者不等是正常的」之后照样绿。
         *
         * <p>同时断言它<b>不在</b> {@code consistency-check.csv} 里作为替代品出现：
         * CSV 是判定材料、读它是为了核对系统算没算错；JSON 是分析配置、
         * 读它是为了写方法学。两年前的人若只能从审计 CSV 里找到 6,623，
         * 他会把它当成校验中间值，而不是研究人群数。
         */
        @Test
        @DisplayName("「三种统计单元」那句逐字进 JSON，且 JSON 里带反引号的原文一字不改")
        void verbatimDenominatorNoteLandsInJson() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String json = text(built.file(PackBuilder.P_CONFIG));

            // JSON 序列化会把 " 转义、把 ` 原样保留，故这里只需按 JSON 的形态比对整段
            String note = PackBuilder.DENOMINATOR_RELATION_NOTE
                    .replace("\\", "\\\\").replace("\"", "\\\"");
            assertTrue(json.contains(note),
                    "analysis-config.json 必须逐字含那句固定一句（PRD §3.4.1 原文，"
                            + "含反引号与粗体标记）：\n" + PackBuilder.DENOMINATOR_RELATION_NOTE
                            + "\n它要能被整句摘抄进方法学章节。改写成「三者不等是正常的」"
                            + "就丢了「是三种统计单元」这个解释");
            assertTrue(PackBuilder.DENOMINATOR_RELATION_NOTE.contains("三种统计单元"),
                    "常量本身必须保留「三种统计单元」四字");
            assertTrue(PackBuilder.DENOMINATOR_RELATION_NOTE.contains("不是数据错误"),
                    "常量本身必须保留「不是数据错误」——这是读者去查数据之前唯一的一道拦阻");
        }

        /**
         * <b>{@code source_api} 的参数名必须与控制器逐字一致。</b>
         *
         * <p>最容易写错的是 {@code groupBy}——写 {@code groupKey} 时接口调不通，
         * 而接收方会以为「系统坏了」，不会想到是包里写错了参数名。
         *
         * <p>断言在常量上做（而不是在产物文本上）：这样改错常量时失败信息直接指向
         * 那一行常量，不必先解压包、再 grep 产物。
         */
        @Test
        @DisplayName("SRC_TABLE1 用 groupBy 而非 groupKey，且全部来源串都是相对路径")
        void sourceApiParamNamesMatchControllers() {
            assertTrue(PackConsistencyChecker.SRC_TABLE1.contains("groupBy="),
                    "SRC_TABLE1 必须用 groupBy（控制器的参数名），实际："
                            + PackConsistencyChecker.SRC_TABLE1);
            assertFalse(PackConsistencyChecker.SRC_TABLE1.contains("groupKey"),
                    "SRC_TABLE1 不得用 groupKey —— 那是响应里的字段名，不是请求参数名。"
                            + "写错时接收方按它调不通，而他会以为「系统坏了」");
            for (String api : List.of(PackConsistencyChecker.SRC_TABLE1,
                    PackConsistencyChecker.SRC_FUNNEL,
                    PackConsistencyChecker.SRC_LOS,
                    PackConsistencyChecker.SRC_OUTCOME,
                    PackConsistencyChecker.SRC_SCORE,
                    PackConsistencyChecker.SRC_MANIFEST,
                    PackConsistencyChecker.SRC_VARIABLES)) {
                assertTrue(api.startsWith("/api/"), "来源串必须以 /api/ 开头：" + api);
                assertFalse(api.contains("://"), "来源串不得带 host：" + api);
            }
        }

        /**
         * <b>行号免责声明必须在 {@code schema.note} 里。</b>
         *
         * <p>分母账本的 {@code definition} 里挂着形如「第 424–426 行」的代码位置。
         * 那是「对着代码核过这段」的凭证，但行号<b>必然随代码改动失效，而失效时
         * 没有任何测试会红</b>（它只是散文）。
         *
         * <p>不说明的后果是具体的：接收方两年后打开包，去核那个行号、核不到，
         * 于是判断「这份包坏了」——而他其实该核的是同一条定义里的 SQL 片段。
         * 一句免责声明把「凭证」与「契约」分开，代价是一行文案。
         *
         * <p><b>为什么断言在产物上而不是常量上：</b>这句话的价值完全在于
         * <b>它出现在包里</b>。写成常量但忘了 {@code root.put} 时，读者一个字都看不到。
         */
        @Test
        @DisplayName("schema.note 必须声明「定义里的代码行号不构成对外契约」")
        void schemaNoteDisclaimsLineNumbers() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode schema =
                    jsonOf(built).get("schema");
            assertNotNull(schema, "analysis-config.json 必须含 schema 节");

            String note = schema.path("note").asText("");
            assertTrue(note.contains("不构成对外契约"),
                    "schema.note 必须声明定义里的代码行号「不构成对外契约」。"
                            + "行号会随代码改动失效且没有测试会红，不声明时接收方"
                            + "核不到行号就会以为包坏了。实际 note：" + note);
            assertTrue(note.contains("行号"),
                    "schema.note 必须点明「行号」二字，否则读者不知道那句免责声明"
                            + "在说什么。实际 note：" + note);
            assertTrue(note.contains("SQL"),
                    "schema.note 必须指出复现时以 SQL 片段为准——只说不构成契约"
                            + "而不给出替代做法，读者会不知道该看什么。实际 note：" + note);
        }
    }

    @Nested
    @DisplayName("C13/C14：evidence 四字段与六项统计口径必须进 JSON")
    class EvidenceAndStatisticsArePresent {

        /**
         * <b>C14：六个阈值必须是数字，不能是散文。</b>
         *
         * <p>读者写方法学时要抄的是判据。散文里读不出 0.05、读不出「n < 8 判非正态」，
         * 于是他按通行做法（Shapiro-Wilk）判，得到的表与包里的表不是同一张——
         * <b>而两份都能发表，只是不同</b>。这是本节最严重的失败形态：
         * 没有任何人报错，两个结果都「看起来对」。
         */
        @Test
        @DisplayName("statistics 含 alpha/min_group_n/smd_balanced 三个数值键")
        void numericThresholdsAreNumbers() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode stats = jsonOf(built).get("statistics");
            assertNotNull(stats, "analysis-config.json 必须含 statistics 节");

            // 断言「是数字」而不是「等于某个值」：值本身由常量决定，
            // 写死数字会让守卫在阈值调整时红，而那时错的是守卫不是实现
            assertTrue(stats.path("alpha").isNumber(),
                    "statistics.alpha 必须是数值（PRD §3.4 要求 = 0.05），"
                            + "实际：" + stats.path("alpha"));
            assertEquals(com.ccr.stats.HypothesisTest.ALPHA,
                    stats.path("alpha").asDouble(), 1e-9,
                    "alpha 必须取自 HypothesisTest.ALPHA，不许写字面量——"
                            + "字面量会在阈值调整时与实现分叉，而分叉的表现是"
                            + "「读者按 0.05 判、平台按新值算」，两份都对，只是不同");
            assertTrue(stats.path("min_group_n").isNumber(),
                    "statistics.min_group_n 必须是数值（PRD §3.4 要求 = 10）");
            assertEquals(com.ccr.stats.HypothesisTest.MIN_GROUP_N,
                    stats.path("min_group_n").asInt(), "min_group_n 必须取自 HypothesisTest");
            assertTrue(stats.path("smd_balanced").isNumber(),
                    "statistics.smd_balanced 必须是数值（PRD §3.4 要求 = 0.1）");
            assertEquals(com.ccr.stats.EffectSize.SMD_BALANCED,
                    stats.path("smd_balanced").asDouble(), 1e-9,
                    "smd_balanced 必须取自 EffectSize.SMD_BALANCED");
        }

        /**
         * <b>{@code normality_rule} 必须显式否定 Shapiro-Wilk。</b>
         *
         * <p>SW 是通行做法，不说「不用 SW」时读者会默认 SW——而 SW 与本平台的
         * 「偏度 ≤1 且峰度 ≤3、n<8 判非正态」在同样数据上会给出不同的分组，
         * 于是 mean±SD 与 median[IQR] 选得不一样，t 与 U 选得不一样。
         *
         * <p>四个数字（1 / 1.5 / 3 / 8）逐个断言：少写任何一个，
         * 读者就少一个判据，而剩下的判据组合出来的结果仍然是「合理」的。
         */
        @Test
        @DisplayName("normality_rule 显式否定 Shapiro-Wilk，且四个阈值数字齐备")
        void normalityRuleRejectsShapiroWilk() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String rule = jsonOf(built).get("statistics").path("normality_rule").asText("");

            assertFalse(rule.isBlank(), "statistics.normality_rule 不得为空");
            assertTrue(rule.contains("Shapiro-Wilk"),
                    "必须显式写出 Shapiro-Wilk：不说「不用它」时读者会默认用它。"
                            + "实际：" + rule);
            assertTrue(rule.contains("不用"),
                    "必须写「不用 Shapiro-Wilk」这个否定，只提名字而不否定"
                            + "等于告诉读者「用 SW」。实际：" + rule);
            for (String num : List.of("1", "1.5", "3", "8")) {
                assertTrue(rule.contains(num),
                        "normality_rule 必须写出阈值 " + num
                                + "（偏度 ≤1 / 整型放宽 1.5 / 峰度 ≤3 / n<8 判非正态）。"
                                + "少任何一个数字，读者就少一条判据。实际：" + rule);
            }
        }

        /**
         * <b>{@code continuous_summary} 与 {@code normality_rule} 不许合并。</b>
         *
         * <p>前者说「表里这个数长什么样」，后者说「凭什么判它正态」。合并成一个键时，
         * 读者看到「正态时给 mean±SD」会以为这里也定义了正态判据——而实际没有。
         * 这正是「你写你的、我按 SW 算」的起点。
         */
        @Test
        @DisplayName("continuous_summary 与 normality_rule 是两个独立键")
        void summaryAndRuleAreSeparate() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode stats = jsonOf(built).get("statistics");

            assertTrue(stats.has("continuous_summary"),
                    "continuous_summary 必须保留——它描述「表里写什么」，"
                            + "与「凭什么判正态」是两件事，不许合并成一个键");
            String summary = stats.path("continuous_summary").asText("");
            assertTrue(summary.contains("均值") && summary.contains("中位数"),
                    "continuous_summary 必须写出正态/偏态两种形态：" + summary);
        }

        /**
         * <b>C14：{@code statistics} 的 11 个目标键逐字齐全，且 4 个旧键名 {@code grep -c} 为 0。</b>
         *
         * <p><b>为什么「键名」本身要断言，而不是只断言内容：</b>验收是按<b>键名</b>取值的。
         * 实现者用近义键名（{@code continuous_test_rule} vs {@code continuous}）时
         * 内容全对、验收取不到键，而实现者会说「我明明写了」。键名统一是更便宜的一边。
         *
         * <p><b>为什么旧键名必须删、不能只加新键：</b>只加不删时同一口径在包里有两份，
         * 某人改新键漏旧键，读者按旧键读到的是过期口径——而两份都在、都读得通。
         */
        @Test
        @DisplayName("C14：statistics 11 键齐全 + 4 个旧键名已删净")
        void statisticsHasExactlyTheDeclaredKeys() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            PackFile cfg = built.file(PackBuilder.P_CONFIG);
            assertNotNull(cfg, "analysis-config.json 不存在");
            String raw = text(cfg);
            com.fasterxml.jackson.databind.JsonNode stats = jsonOf(built).get("statistics");

            // 11 个目标键（10 个口径项 + p_correction 拆出的 p_correction_note）
            List<String> required = List.of(
                    "alpha", "min_group_n", "normality_rule", "continuous", "categorical",
                    "smd", "p_correction", "p_correction_note", "rounding",
                    "los_bucket_max_days", "sofa_usable_missing");
            for (String k : required) {
                assertTrue(stats.has(k), "statistics 缺少键 `" + k + "`。实际键集："
                        + iterableToSet(stats.fieldNames()));
            }

            // 值形态：两个阈值必须是数字、p_correction 必须是三字符字面量
            assertTrue(stats.path("alpha").isNumber(), "alpha 必须是数值 0.05");
            assertTrue(stats.path("min_group_n").isNumber(),
                    "min_group_n 必须是数值 10——写中文段落时 C14 取不到整数，"
                            + "而那句中文应另起一键 min_group_n_rule");
            assertTrue(stats.path("los_bucket_max_days").isNumber(),
                    "los_bucket_max_days 必须是数值（= 90）");
            assertTrue(stats.path("sofa_usable_missing").isNumber(),
                    "sofa_usable_missing 必须是数值（= 1）");
            assertEquals("none", stats.path("p_correction").asText(""),
                    "p_correction 必须是字面量 \"none\"（三字符）。"
                            + "塞整段中文时任何「本包未校正」的断言都只能做子串匹配，"
                            + "而子串匹配在改成「未校正（除亚组分析外）」后照样绿");

            // 旧键名：**在源码文本上**数，不在产物上数——产物里 grep 不到也说明可能压根没写
            for (String old : List.of("continuous_test_rule", "categorical_test_rule",
                    "smd_rule", "p_value_correction")) {
                assertFalse(raw.contains("\"" + old + "\""),
                        "analysis-config.json 不得残留旧键名 `" + old + "`。"
                                + "旧名残留说明有人只加新键没删旧键，那时同一口径在包里有两份");
                assertFalse(stats.has(old), "statistics 不得含旧键 `" + old + "`");
            }
        }

        /**
         * <b>C14：每个键的 {@code stats.put} 写入点必须<em>恰好一处</em>（不是至少一处）。</b>
         *
         * <p><b>为什么「恰好」而不是「至少」——这是第三种伪验收形态（§15 形态三）：</b>
         * {@code LinkedHashMap.put} 同名<b>静默覆盖</b>。写两处时：一处引常量
         * {@code HypothesisTest.ALPHA}、一处写字面量 {@code 0.05}，则「键在不在」全绿、
         * 「值对不对」也绿；而有人改 {@code ALPHA} 时包里仍写 0.05。
         * <b>编译不报、测试不红、产物看着正常</b>——这类错没有任何症状。
         * 唯一能发现它的是「数写入点」。
         *
         * <p><b>为什么必须在 strip 注释后的源码上数（不是 grep 原文件）：</b>
         * 本文件里已有多处历史说明形如「本处曾写成 {@code stats.put("alpha", 0.05)}」——
         * 那是<b>正确的</b>注释，却会让裸 {@code grep -c} 数出 2。若不 strip，
         * 这条断言会逼下一个人删掉解释历史的注释，或者更糟：把注释写含糊。
         * 注释提到某个键名是<b>允许且应该</b>的，只有真正的写入才算写入点。
         *
         * <p><b>为什么还要数总键数：</b>「每键恰好一处」对缺失的键恒真（数到 0 会红，
         * 但若有人把这份清单悄悄删掉一个键，循环就不再覆盖它）。
         * 故另断言<b>目标键在这份清单里恰好 11 个</b>，清单本身被改动时红。
         */
        @Test
        @DisplayName("C14：11 个键各恰好一处 stats.put 写入点（strip 注释后计数）")
        void everyStatisticsKeyHasExactlyOneWritePoint() {
            String src = stripJavaComments(readSource("src/main/java/com/ccr/web/stats/pack/"
                    + "PackTextWriter.java"));

            List<String> keys = List.of(
                    "alpha", "min_group_n", "normality_rule", "continuous", "categorical",
                    "smd", "p_correction", "p_correction_note", "rounding",
                    "los_bucket_max_days", "sofa_usable_missing");
            // 清单本身被改动（少列一个键）时这条红——否则「每键恰好一处」会对
            // 「不在清单里的键」恒真，等于给自己留了一个后门
            assertEquals(11, keys.size(),
                    "目标键清单必须是 11 个（10 个口径项 + p_correction 拆出的 "
                            + "p_correction_note）。改成 10 时最自然的动作是把 "
                            + "p_correction_note 合回 p_correction——那样子串断言又开始假绿");

            for (String k : keys) {
                int n = countOf(src, "stats.put(\"" + k + "\"");
                assertEquals(1, n,
                        "statistics." + k + " 必须**恰好一处**写入点，实际 " + n + " 处。"
                                + "多于一处时 LinkedHashMap 后者静默覆盖前者："
                                + "一处引常量、一处写字面量时，改常量后包里仍写旧值——"
                                + "编译不报、测试不红、产物看着正常。"
                                + "少于一处说明这个键根本没写");
            }
        }

        /**
         * <b>C14：{@code continuous} 必须同时含「检验选择」与「统计量形态」两半。</b>
         *
         * <p>这是「两键并一键」的判据。只查「键都在」时，一个缺了一半的
         * {@code continuous} 照样绿——而读者会缺掉一半判据：只知用 t 还是 U，
         * 不知表里写 {@code mean±SD} 还是 {@code median[IQR]}。
         */
        @Test
        @DisplayName("C14：continuous 两半俱全（检验选择 + 统计量形态）")
        void continuousCarriesBothHalves() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String c = jsonOf(built).get("statistics").path("continuous").asText("");

            assertFalse(c.isBlank(), "statistics.continuous 不得为空");
            // 四十半：检验选择（t / U 的触发条件）
            assertTrue(c.contains("Welch") || c.contains("t 检验"),
                    "continuous 必须写出「用哪个检验」（Welch t / Mann-Whitney U）：" + c);
            assertTrue(c.contains("Mann-Whitney") || c.contains("U"),
                    "continuous 必须写出偏态时用 U 检验：" + c);
            // 后半：统计量形态（表里那一格长什么样）
            assertTrue(c.contains("均值") || c.contains("mean"),
                    "continuous 必须写出正态时报「均值 ± 标准差」：" + c);
            assertTrue(c.contains("中位数") || c.contains("median"),
                    "continuous 必须写出偏态时报「中位数 [Q1, Q3]」：" + c);
        }

        /**
         * <b>C14′①：{@code date_range_semantics} 在 {@code environment} 下，不在
         * {@code statistics} 下、也不另立 {@code time} 节。</b>
         *
         * <p>「两处都写」时两条单向断言全绿，而读者只会看到自己那一节的那一份，
         * 改一处漏另一处——故必须<b>双向</b>断言：在 environment 里有、
         * 在 statistics 与顶层都没有。
         */
        @Test
        @DisplayName("C14′①：date_range_semantics 只在 environment 下，且无 time 节")
        void dateRangeSemanticsLivesInEnvironment() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode root = jsonOf(built);

            assertTrue(root.path("environment").has("date_range_semantics"),
                    "environment 必须含 date_range_semantics——"
                            + "它与 build_timezone 是同一件事的两面（时区决定边界落在哪，"
                            + "语义决定边界开闭），改一边就得改另一边");
            assertTrue(root.path("environment").has("build_timezone"),
                    "environment 必须含 build_timezone（date_range_semantics 与它同节）");
            assertFalse(root.path("statistics").has("date_range_semantics"),
                    "statistics 不得含 date_range_semantics（C14′①）。"
                            + "两处都写时两条断言全绿，而读者只改自己那一节的那一份");
            assertFalse(root.has("time"),
                    "不得另立 time 节——build_timezone 已在 environment 下，"
                            + "新增第二套节名会让「它到底落哪」出现两个都说得通的答案");
        }

        /**
         * <b>C14′③：{@code sofa_usable_missing} 只在 {@code statistics} 下。</b>
         *
         * <p>它曾被考虑过「另开一节讲 SOFA 完整度」。不另开：与
         * {@code los_bucket_max_days} 并列才有意义（两个都是「判读前提」型阈值），
         * 拆开读者会以为它们是两类东西。
         */
        @Test
        @DisplayName("C14′③：sofa_usable_missing 只在 statistics 下")
        void sofaThresholdOnlyInStatistics() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode root = jsonOf(built);

            assertTrue(root.path("statistics").has("sofa_usable_missing"),
                    "statistics 必须含 sofa_usable_missing（与 los_bucket_max_days 并列）");
            // 逐个节查：只断言「不在顶层」会漏掉「在某节里又写一份」
            for (String section : List.of("binding", "filter", "versions", "environment",
                    "evidence", "compiled")) {
                assertFalse(root.path(section).has("sofa_usable_missing"),
                        "`" + section + "` 节不得含 sofa_usable_missing——"
                                + "它只在 statistics 下；两处都写时读者只改一处");
            }
            assertFalse(root.has("sofa_usable_missing"), "顶层不得含 sofa_usable_missing");
        }

        /**
         * <b>C16：{@code INDEX.md} 的缺口声明含五句固定文案，第 5 与 5b <em>恰好一个</em>。</b>
         *
         * <p><b>为什么是「包含常量原文」而不是「意思相近」：</b>动态拼出来的中文会漂移，
         * 而漂移在这类文本上没有症状——不报错，只让一年后的两份包对同一件事有两种说法。
         * 第 5 句更是接收方唯一会直接抄进论文 Limitations 的一句。
         *
         * <p><b>为什么两个都出现即不合格：</b>读者会看到两段互相否定的声明，
         * 并被告知都成立（「共进行 N 次比较」与「未进行组间检验」）。
         */
        @Test
        @DisplayName("C16：INDEX 缺口区五句固定文案；第 5 / 5b 恰好一个；动态小节在后")
        void indexGapSectionCarriesFixedSentences() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String idx = text(built.file(PackBuilder.P_INDEX));
            assertNotNull(idx, "INDEX.md 必须存在");

            // 四句无参数的原样断言
            for (String fixed : List.of(PackTextWriter.GAP_1, PackTextWriter.GAP_2,
                    PackTextWriter.GAP_4)) {
                assertTrue(idx.contains(fixed),
                        "INDEX.md 的缺口声明必须包含固定文案原文（不是意思相近）。"
                                + "缺失的那一句：" + fixed);
            }
            // 第 3 句是模板，按实际产物渲染后再断言
            long dictTotal = PackTextWriter.num(
                    PackConsistencyChecker.denominators(
                            PackMeasures.fromSnapshot(snapshot("2026-11-07 22:00:00")))
                            .get("dictTotal"));
            String gap3 = String.format(java.util.Locale.ROOT, PackTextWriter.GAP_3_TEMPLATE,
                    dictTotal, com.ccr.web.cohort.MetricRegistry.all().size());
            assertTrue(idx.contains(gap3), "INDEX.md 必须包含第 3 句（按实际条数渲染）：" + gap3);

            // 第 5 / 5b：**恰好一个**
            boolean has5 = idx.contains("共进行") && idx.contains("次组间比较");
            boolean has5b = idx.contains("本表未进行组间假设检验（N = 0）");
            assertTrue(has5 ^ has5b,
                    "第 5 与 5b 必须恰好出现一个（实际 has5=" + has5 + ", has5b=" + has5b
                            + "）。两个都在时读者会看到两段互相否定的声明并被告知都成立");

            // 顺序：固定五句必须在动态小节之前
            int fixedAt = idx.indexOf(PackTextWriter.GAP_1);
            int dynamicAt = idx.indexOf("## 本次出包的缺口项");
            assertTrue(fixedAt >= 0, "INDEX.md 里找不到第 1 句");
            assertTrue(dynamicAt > fixedAt,
                    "动态小节「## 本次出包的缺口项」必须在固定五句之后——"
                            + "读者从上往下读，最先要看到的是「这份材料能证明什么」，"
                            + "而不是「这次缺了哪一项」");
        }

        /**
         * <b>C16′：{@code p_correction_note} 与 {@code INDEX.md} 里的同义声明不得矛盾。</b>
         *
         * <p>两处各自演化时，同一次投稿的方法学（读 JSON）与 Limitations（读 INDEX）
         * 会对同一件事有两种说法——而那是同一篇论文的两节。
         */
        @Test
        @DisplayName("C16′：p_correction_note 与 INDEX 未校正声明不矛盾")
        void correctionNoteAgreesWithIndex() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            String note = jsonOf(built).get("statistics").path("p_correction_note").asText("");
            String idx = text(built.file(PackBuilder.P_INDEX));

            assertFalse(note.isBlank(), "p_correction_note 不得为空");
            assertTrue(note.contains("未做多重比较校正"),
                    "p_correction_note 必须声明「未做多重比较校正」：" + note);
            assertTrue(idx.contains("未做多重比较校正") || idx.contains("未校正"),
                    "INDEX.md 的缺口声明必须同样声明未校正（否则方法与 Limitations 矛盾）");
        }

        /**
         * <b>C13：{@code evidence} 四字段齐全，且 {@code status != complete} 时
         * {@code note} 不得为空。</b>
         *
         * <p>空 note 会被读成「没有缺口」，而实际是「有缺口、只是没写说明」。
         * 这两种状态在纸质材料上后果完全不同：前者让方法学章节整段漏掉缺口声明，
         * 而审稿人问的正是那一段。
         */
        @Test
        @DisplayName("evidence 四字段齐全；status≠complete 时 note 非空且来自常量")
        void evidenceSectionIsComplete() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode ev = jsonOf(built).get("evidence");
            assertNotNull(ev, "analysis-config.json 必须含 evidence 节（PRD §3.4.2，P0 必填）。"
                    + "缺它时只读 JSON 写方法学的人会整段漏掉这个缺口");

            for (String key : List.of("status", "missing", "note", "usable_for_publication")) {
                assertTrue(ev.has(key), "evidence 缺字段 " + key);
            }
            assertTrue(ev.path("missing").isArray(),
                    "evidence.missing 必须是数组：读者要逐项核对，"
                            + "一个整串会让他自己 split，而 split 规则靠猜");
            assertFalse(ev.path("status").asText("").isBlank(), "status 不得为空");

            String status = ev.path("status").asText("");
            String note = ev.path("note").asText("");
            assertFalse(note.isBlank(),
                    "evidence.note 不得为空。空 note 会被读成「没有缺口」，"
                            + "而实际是「有缺口但没写说明」——方法学章节会整段漏掉声明");
            if (!"complete".equals(status)) {
                assertTrue(note.contains("缺口") || note.contains("不完整"),
                        "status=" + status + " 时 note 必须点明这是缺口，"
                                + "不许写成「暂无说明」——那句话比空更糟，"
                                + "因为它看起来像填过了。实际：" + note);
                // 【note 有两个合法来源：manifest 透传 / 兜底常量】
                // PRD §3.4.2 要求「直接透传 ManifestService.load() 的 evidenceNote」，
                // 故 manifest 有值时透传是对的；只有在 manifest 为空时才落到兜底常量。
                // 断言「必须等于常量」会把「透传」误判成错——而透传才是 PRD 的原意。
                String manifestNote = String.valueOf(
                        snapshot("2026-11-07 22:00:00").manifest().get("evidenceNote"));
                assertTrue(note.equals(PackTextWriter.EVIDENCE_NOTE_MISSING)
                                || note.equals(manifestNote),
                        "status≠complete 时 note 只有两个合法来源："
                                + "manifest 的 evidenceNote（PRD 要求直接透传）"
                                + "或兜底常量 EVIDENCE_NOTE_MISSING。"
                                + "实际既不是透传值（" + manifestNote + "）"
                                + "也不是常量：" + note);
            }
            // usable_for_publication 的判据是 status，不是「missing 为空」
            assertEquals("complete".equals(status),
                    ev.path("usable_for_publication").asBoolean(),
                    "usable_for_publication 必须恰好等于 status==complete"
                            + "（PRD 的原判据，不另算）");
        }

        /**
         * <b>manifest 没有 {@code evidenceNote} 时必须落到兜底常量。</b>
         *
         * <p>上一条用例走的是「透传」分支（fixture 的 manifest 有 note）。
         * 但真正危险的是<b>没写 note</b> 的那种数据集——那时若 JSON 里是空串，
         * 读者会读成「没有缺口」，而实际是「有缺口、只是没人写说明」，
         * 于是方法学章节整段漏掉声明，而审稿人问的正是那一段。
         *
         * <p><b>为什么这条必须存在：</b>没有它时，兜底常量虽然写在代码里，
         * 却没有任何用例走过它——一条永远不执行的分支，等于不存在。
         */
        @Test
        @DisplayName("manifest 无 evidenceNote 时，note 落到兜底常量而非空串")
        void missingNoteFallsBackToConstant() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            // 直接构造无 note 的输入：fixture 的 snapshot 里带了 note，
            // 故必须绕过它，用 ConfigInput 的最小形态去驱动兜底分支
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            Map<String, Object> noNote = new LinkedHashMap<>(s.manifest());
            noNote.remove("evidenceNote");

            PackTextWriter.ConfigInput in = new PackTextWriter.ConfigInput(
                    s.datasetCode(), s.computeFingerprint(),
                    PackBuilder.fingerprintInputs(),
                    // filter 节：本用例不关心原文，只驱动 evidence 的兜底分支
                    null, s.filter().describe(),
                    PackTextWriter.isEmptyFilter(s.filter().describe(), s.whereClause()),
                    // compiled 节
                    s.whereClause(), s.params(),
                    "deceased", "住院死亡", com.ccr.web.stats.Table1Service.MISSING_GROUP,
                    s.dbEngine(),
                    noNote, Map.of(), null, null,
                    // 本用例不验分母账本，故两个列表都空（与 PackBuilder 的 18 参调用不同）
                    List.of(), List.of());

            String json = new String(PackTextWriter.analysisConfig(in), StandardCharsets.UTF_8);
            com.fasterxml.jackson.databind.JsonNode ev;
            try {
                ev = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(json).get("evidence");
            } catch (Exception e) {
                throw new AssertionError("JSON 解析失败：" + e.getMessage(), e);
            }
            assertEquals(PackTextWriter.EVIDENCE_NOTE_MISSING,
                    ev.path("note").asText(""),
                    "manifest 未给 evidenceNote、且 status≠complete 时，"
                            + "note 必须落到常量 EVIDENCE_NOTE_MISSING，绝不能是空串。"
                            + "空串会被读成「没有缺口」——而实际是「有缺口但没写说明」");
        }

        /**
         * <b>{@code versions} 节只有一个源码提交键：{@code git_commit}（§15 C14″）。</b>
         *
         * <p>曾同时写 {@code git_commit} 与 {@code source_commit}，理由是「新旧包的脚本
         * 都能读」。那个理由不成立：本仓没有任何已固化基线，兼容保护的是<b>空集合</b>；
         * 而多一个键的代价是永久的——将来有人补上 {@code git_commit} 却忘了
         * {@code source_commit}，包里就是「一个说 null 一个说真值」，
         * 而两个键都不在点名清单里，<b>没有任何断言能发现它</b>。
         *
         * <p>正确的兼容手段是已存在的 {@code pack_rule_version}（它存在的理由就是
         * 「两年后能判断缺某字段是格式旧还是包坏了」）。
         */
        @Test
        @DisplayName("versions 只含 git_commit；source_commit 必须为 0")
        void onlyGitCommitInVersions() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode v = jsonOf(built).get("versions");

            assertTrue(v.has("git_commit"),
                    "versions 必须含 git_commit（与 manifest 列名一致，读者对读两份时"
                            + "不必先做一次名字映射）");
            // 写 null 必须配原因：只写 null 会被读成「取数时忘了填」，
            // 而实际是 pom 未接入 git-commit-id 插件——两件事的处置完全不同
            assertEquals(PackTextWriter.GIT_COMMIT_MISSING_REASON,
                    v.path("git_commit_missing_reason").asText(""),
                    "git_commit_missing_reason 必须来自常量");

            // 【这条断言的重点不是「键不在」，而是「双写不再可能」】
            // 双写时包里两个字段说同一件事、内容不同，而没有任何点名清单会查到它
            assertFalse(v.has("source_commit"),
                    "versions 不得含 source_commit（§15 C14″）。"
                            + "同一份 JSON 里两个字段说同一件事、内容不同，"
                            + "正是本类反复在消灭的「两份都对、只是不同」");
            assertFalse(v.has("source_commit_missing_reason"),
                    "versions 不得含 source_commit_missing_reason（它与 git_commit 那份"
                            + "说的是同一件事，各写一遍必然有一处被改）");
        }

        /**
         * <b>{@code los_bucket_max_days} 与 {@code sofa_usable_missing} 缺失时
         * 必须显式失败，不许静默降级。</b>
         *
         * <p><b>在包侧重写字面量 90 / 1 是被架构设计 §5.5.3 明确禁止的</b>：
         * DDL 侧改阈值时包里仍写旧值，于是「复现者按 90 判定、平台按新值算」——
         * 两份结果都对，只是不同，最难查。
         *
         * <p>故本条守的是「要么取到真常量，要么明确失败」。断言形态刻意写成
         * <b>左侧读源码常量、右侧读包内 JSON</b>：两侧都走同一入口时（例如都走反射）
         * 等价于 {@code assertEquals(f(x), f(x))}，改常量两边同时变，永远绿。
         *
         * <p>历史说明（勿据此改回去）：本用例曾红过，当时两个常量是
         * {@code static final}（无 {@code public}），包侧只能反射取值，而反射形态
         * 让断言失效。现已为 {@code public static final}，包侧直接引用，反射入口已删。
         */
        @Test
        @DisplayName("los_bucket_max_days / sofa_usable_missing 必须进 statistics 且与源常量同值")
        void chartThresholdsComeFromSourceConstants() {
            PackBuilder.Built built = build(snapshot("2026-11-07 22:00:00"),
                    "2026-11-07 22:00:00");
            com.fasterxml.jackson.databind.JsonNode stats = jsonOf(built).get("statistics");

            assertAll(
                    () -> assertTrue(stats.has("los_bucket_max_days"),
                            "statistics.los_bucket_max_days 必须存在（PRD §3.4 要求 = 90）。"
                                    + "缺它时复现者不知道「>90d」这一档的边界，"
                                    + "而他自选的边界会让 counted 与图上柱高对不上"),
                    () -> assertTrue(stats.has("sofa_usable_missing"),
                            "statistics.sofa_usable_missing 必须存在（PRD §3.4 要求 ≤1）。"
                                    + "缺它时读者按「六项齐全」筛，得到的 n 与包里不同，"
                                    + "而他会以为自己数据坏了"),
                    // 【左侧必须读源码常量，右侧读包内 JSON】
                    // 本处曾写成 assertEquals(PackTextWriter.chartConstant("LOS_MAX_DAYS"), ...)：
                    // 两侧走同一个反射入口，等价于 assertEquals(f(x), f(x)) —— 把常量从
                    // 90 改成 60，两边同时变，**永绿**。它真正要抓的缺陷是
                    // 「包侧写死字面量 90 而源码已改成 60」，那个缺陷只有
                    // 「一侧读源码、一侧读产物」才抓得住。
                    // 这也是那两个常量必须 public 的真正理由：不 public 就没有这个有效形态，
                    // 只能靠反射，而反射让这条断言失效。
                    //
                    // 注：不要为了「阈值调整时守卫不红」而改回反射。阈值调整时守卫红是对的——
                    // 它会逼人确认「包里确实跟着变了」，而这件事一旦静默，
                    // 就是本类反复在防的那种「两份都对、只是不同」。
                    () -> assertEquals(
                            com.ccr.web.stats.ChartService.LOS_MAX_DAYS,
                            stats.path("los_bucket_max_days").asInt(),
                            "los_bucket_max_days 必须取自 ChartService.LOS_MAX_DAYS，"
                                    + "不许在包侧写 90"),
                    () -> assertEquals(
                            com.ccr.web.stats.ChartService.SOFA_USABLE_MISSING,
                            stats.path("sofa_usable_missing").asInt(),
                            "sofa_usable_missing 必须取自 ChartService.SOFA_USABLE_MISSING，"
                                    + "不许在包侧写 1"));
        }
    }

    @Nested
    @DisplayName("C11：包里 12 件图件必须带本包指纹")
    class FiguresCarryFingerprint {

        /**
         * <b>这条守的是 PRD §9.3 C11 的落地，而不是「代码里有 requireStamped」。</b>
         *
         * <p>为什么必须用<b>真实产物字节</b>断言：{@code requireStamped} 是个抛异常的门，
         * 它「存在并被调用」和它「真的守住了」是两件事。若只断言方法被调用过，
         * 那么将来有人把判据从「值等于 stampFp」放宽成「含 # 计算指纹 一行」，
         * 测试照样绿——而放宽之后，一份<b>旧包</b>的 CSV 复制进来就能过。
         *
         * <p>三张图的 {@code -data.csv} 各查一次，因为它们的首部是三条独立拼装路径
         * （{@code renderLos} / {@code renderOutcome} / {@code renderScore}），
         * 只查一张的话，另外两条漏写指纹不会被发现。
         */
        @Test
        @DisplayName("三张图的 -data.csv 都含本包指纹，且不是别包的指纹")
        void allThreeDataCsvCarryOwnFingerprint() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder.Built built = build(s, "2026-11-07 22:00:00");
            String stampFp = s.computeFingerprint().substring(0, PackBuilder.STAMP_CHARS);

            for (String key : List.of("los", "outcome", "score")) {
                String csv = text(built.file("figures/" + key + "-data.csv"));
                assertTrue(csv.contains("# 计算指纹," + stampFp),
                        "figures/" + key + "-data.csv 首部必须含「# 计算指纹," + stampFp
                                + "」，即<b>本包</b> compute_fingerprint 的前 "
                                + PackBuilder.STAMP_CHARS + " 位。"
                                + "这份 CSV 会被直接贴进 R/SPSS，脱离包之后它是唯一能说明"
                                + "「这份数据属于哪一次出包」的东西。实际首部："
                                + csv.substring(0, Math.min(80, csv.length())));

                // 【反向】：不得含别的 16 位指纹形态。只查「有指纹行」是不够的——
                // 带错包的指纹比不带更难发现，因为它看起来有身份
                assertFalse(csv.contains("# 计算指纹,0000000000000000"),
                        "figures/" + key + "-data.csv 带了占位指纹，说明 restamp 未被真正执行");
            }
        }

        /**
         * <b>反证用：restamp 被绕过时构建必须失败，而不是出一份没身份的包。</b>
         *
         * <p>做法是把「零取数重排版」换成一个<b>直接透传</b>的替身——即模拟
         * 「编排层忘了调 restamp，把 checking 阶段取的原样 Built 递给 builder」。
         * 此时 CSV 首部没有指纹行，{@code requireStamped} 必须抛。
         *
         * <p>若这条绿而上面那条也绿，说明两道门都在位：一道保证「正常路径带指纹」，
         * 一道保证「漏调时出不了包」。
         */
        @Test
        @DisplayName("restamp 被绕过时必须抛 PackBuildException，不得静默出无指纹的包")
        void bypassingRestampFailsBuild() {
            PackSnapshot s = snapshot("2026-11-07 22:00:00");
            PackBuilder lenient = new PackBuilder(code -> fixedManifestRows(),
                    (fetched, stamp) -> fetched);   // 直接透传：模拟漏调 restamp

            PackBuildException e = assertThrows(PackBuildException.class,
                    () -> lenient.build(s, precheck().items(),
                            PackMeasures.fromSnapshot(s),
                            new PackBuilder.ChartFigures(s.los(), s.outcome(), s.score()),
                            spec(), "PK20261107220000001", "2026-11-07 22:00:00"),
                    "漏调 restamp 时必须抛，不得静默出包。"
                            + "静默出包的形态是：包形式上完全合格、SHA256SUMS 逐行通过、"
                            + "只是 12 件图没有身份——而 los.png 会被贴进 PPT，脱离后无法分辨来源");

            assertTrue(e.getMessage().contains("未带本包计算指纹"),
                    "错误文案必须点明「未带本包计算指纹」，而不是笼统的「构建失败」。"
                            + "实际：" + e.getMessage());
        }
    }

    // ================================================================
    // 构造器：真实数据，不用 mock
    // ================================================================

    /**
     * 一份「干净」的 {@link PackSnapshot}。
     *
     * <p><b>三个 {@code Built} 用真实 {@link Figure} + 真实 CSV 文本：</b>
     * 用空字节会让「四格式同源」「图注与数据表一致」这些性质无法被测。
     *
     * @param unusedTime 保留参数只是为了在用例里**显式表达**「时间不进快照」——
     *                   {@link PackSnapshot} 本来就没有时间字段，这是刻意的：
     *                   有的话，确定性从「同一对象两次构建」退化成「两次构建时间相同」
     */
    private static PackSnapshot snapshot(String unusedTime) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("available", true);
        manifest.put("datasetCode", "DS-20261107-001");
        manifest.put("tableName", "research_ds_ds_20261107_001");
        manifest.put("evidenceStatus", "partial");
        manifest.put("missingEvidence", "git_commit, source_watermark");
        manifest.put("evidenceNote", "证据不完整（2 项）");
        manifest.put("cohortFilter", "停留天数：≥3");
        manifest.put("cohortWhereSql", "(s.los_days >= ?)");
        manifest.put("cohortParams", "[3]");
        manifest.put("baseRowCount", 6623L);
        manifest.put("sourceWatermark", null);
        manifest.put("loadBatches", null);
        manifest.put("algorithmVersions", "sofa_1996:first_24h_worst:icu_admission");
        manifest.put("appVersion", "1.2.0");
        manifest.put("gitCommit", null);
        manifest.put("dictionaryVersion", "dim_item@2026-11-01");
        manifest.put("contentHash", "0123456789abcdef0123456789abcdef");
        manifest.put("hashColumns", "stay_id,subject_id,los_days");
        manifest.put("hashAlgorithm", "sha256");
        manifest.put("buildTimezone", "Asia/Shanghai");
        manifest.put("buildTime", "2026-11-07T10:00:00Z");
        manifest.put("buildBy", "zhang.san");

        Map<String, Object> table1 = new LinkedHashMap<>();
        table1.put("placeholder", false);
        table1.put("groupKey", "deceased");
        table1.put("groupLabel", "住院死亡");
        table1.put("groupValues", List.of("存活", "死亡"));
        table1.put("total", 3849L);
        table1.put("filter", "停留天数：≥3");
        table1.put("filterEmpty", false);
        table1.put("note", "整体列与各分组列均来自同一次查询（共 3,849 次停留）");
        table1.put("columnCount", 2);
        table1.put("rows", List.of(
                continuousRow("age", "年龄", "岁", List.of("存活", "死亡")),
                categoricalRow("outcome", "结局", "", List.of("存活", "死亡", "其他"))));

        Map<String, Object> funnel = new LinkedHashMap<>();
        funnel.put("placeholder", false);
        funnel.put("baseAvailable", 6623L);
        funnel.put("finalCount", 3849L);
        funnel.put("consistent", true);
        funnel.put("inconsistencies", List.of());
        funnel.put("note", "口径：停留天数：≥3。n = 3,849 次停留。");
        funnel.put("steps", List.of(
                stepRow("停留天数：≥3", 3849L, 2774L, 6623L),
                stepRow("入 ICU 日期 2020-01-01 – 2023-12-31", 3849L, 0L, 3849L)));

        return new PackSnapshot("DS-20261107-001", "research_ds_ds_20261107_001",
                manifest, filter(),
                table1, funnel,
                chart("los", "停留时长分布", "los.csv", 3849L, 3702L, 3849L, null),
                chart("outcome", "结局构成", "outcome.csv", 3849L, 3849L, null, 3849L),
                chart("score", "SOFA 器官功能分项均值", "score.csv", 3849L, null, null, 288L),
                dictionaryRows(), dictionaryCounts(),
                6623L, 42L,
                "(s.los_days >= ?)", List.of(3),
                null, "预检阶段不重算内容哈希",
                // 计算指纹：本测试用一个固定值模拟 checking 阶段算出的结果。
                // **不是在本测试里算的**：PackBuilder 不算指纹（三个身份分离）
                "f0e1d2c3b4a5968778695a4b3c2d1e0ff0e1d2c3b4a5968778695a4b3c2d1e0f",
                // 方言：与 FakePackDb.metaData() 一致（替身只实现 MariaDB 一侧）。
                // 两边不同值时会出现「包里写 dm、替身按 mysql 拼 SQL」这种
                // 只对着源码读才发现的错位
                PackSnapshotGuardTest.MARIADB);
    }

    /** 与 snapshot 里 funnel/table1 的 WHERE 一致的条件对象 */
    private static CohortFilter filter() {
        // 用真实 CohortFilter（位置构造）而不是空条件：describe() 的输出会进包内回显，
        // 空条件会让「口径回显」这条产物内容永远是「未加任何筛选条件」，
        // 于是「回显是否如实」这件事没被测试覆盖
        return new CohortFilter(null, null, null, java.util.Set.of(),
                null, null, null, null,
                null, null,
                null, null,
                3.0, null,
                false, CohortFilter.DEFAULT_SORT, true, null, null, null, null, null, null, null,
                // 末尾两个是 analysisUnit / indexCase：null 归一成 STAY + NONE，
                // 与改动前逐字节相同。显式写出来是因为位置构造漏参数不报错。
                null, null);
    }

    private static ChartExportService.Built chart(String key, String title, String csvName,
                                                  long cohortTotal, Long total, Long settled,
                                                  Long n) {
        // 真实 Figure：三个后端真渲染，才能暴露「不确定混进字节」的路径。
        // 尺寸用 ChartFigure 的柱状图常量（288×216），与既有导出路径一致
        List<String> cats = List.of("<1d", "1-3d", "3-7d", "7-14d", "14-30d");
        List<Double> vals = List.of(120.0, 340.0, 520.0, 610.0, 430.0);
        List<String> labels = List.of("120", "340", "520", "610", "430");
        String note = "口径：" + (key.equals("score") ? "n = 288 次停留" : "n = 3,849 次停留")
                + "。分母与缺失按图内说明。";
        Figure fig = key.equals("score")
                ? ChartFigure.barsWithRef(title, "n = 288 次 ICU 停留", cats, vals, labels,
                        4.0, "该项满分 4 分", note)
                : ChartFigure.bars(title, "n = 3,849 次 ICU 停留", cats, vals, labels, note);

        Map<String, Object> source = new LinkedHashMap<>();
        source.put("placeholder", false);
        source.put("cohortTotal", cohortTotal);
        if (total != null) {
            source.put("total", total);
        }
        if (settled != null) {
            source.put("settled", settled);
        }
        if (n != null) {
            source.put("n", n);
        }
        // 三图各自的 source 键必须齐全：PackSnapshot.requireClean 只查 error/placeholder，
        // 而一致性判定要读 total/counted/settled/cohortScored/n。缺键时判定读到 0
        source.put("counted", 3702L);
        source.put("missing", 103L);
        source.put("nonPositive", 8L);
        source.put("overMax", 36L);
        source.put("cohortScored", 288L);
        source.put("scope", "停留天数：≥3");
        source.put("note", note);

        StringBuilder csv = new StringBuilder();
        csv.append("# 图表,").append(title).append('\n');
        csv.append("# 口径,停留天数：≥3\n");
        csv.append("# 分母,").append(cohortTotal).append('\n');
        csv.append("档位,例数\n");
        for (int i = 0; i < cats.size(); i++) {
            csv.append(cats.get(i)).append(',').append(vals.get(i).longValue()).append('\n');
        }
        return new ChartExportService.Built(key, fig, title, csvName, csv.toString(), source);
    }

    private static Map<String, Object> continuousRow(String key, String label, String unit,
                                                     List<String> groups) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", key);
        row.put("label", label);
        row.put("group", "基本信息");
        row.put("kind", "continuous");
        row.put("unit", unit);
        row.put("note", "");
        Map<String, Object> overall = new LinkedHashMap<>();
        overall.put("n", 3849);
        overall.put("missing", 0);
        overall.put("mean", 61.2);
        overall.put("sd", 17.8);
        overall.put("median", 62.0);
        overall.put("q1", 50.0);
        overall.put("q3", 74.0);
        overall.put("min", 18.0);
        overall.put("max", 98.0);
        overall.put("normal", false);
        overall.put("display", "62.0 [50.0, 74.0]");
        overall.put("missingRate", 0.0);
        row.put("overall", overall);
        Map<String, Object> byGroup = new LinkedHashMap<>();
        for (String g : groups) {
            Map<String, Object> c = new LinkedHashMap<>(overall);
            c.put("display", g.equals("死亡") ? "66.0 [54.0, 78.0]" : "61.0 [49.0, 73.0]");
            byGroup.put(g, c);
        }
        row.put("byGroup", byGroup);
        row.put("test", testMap("Mann-Whitney U", 0.0812, "数据偏态，用 Mann-Whitney U"));
        row.put("smd", smdMap(0.278, true));
        return row;
    }

    private static Map<String, Object> categoricalRow(String key, String label, String unit,
                                                      List<String> cats) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", key);
        row.put("label", label);
        row.put("group", "结局");
        row.put("kind", "categorical");
        row.put("unit", unit);
        row.put("note", "");
        Map<String, Object> overall = new LinkedHashMap<>();
        overall.put("total", 3849);
        overall.put("missing", 0);
        List<Map<String, Object>> cs = new ArrayList<>();
        long[] ns = {3681, 168, 0};
        for (int i = 0; i < cats.size(); i++) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("label", cats.get(i));
            c.put("n", ns[i]);
            c.put("pct", ns[i] * 100.0 / 3849);
            c.put("display", ns[i] + " (" + String.format(java.util.Locale.ROOT,
                    "%.1f", ns[i] * 100.0 / 3849) + "%)");
            cs.add(c);
        }
        overall.put("categories", cs);
        overall.put("missingRate", 0.0);
        row.put("overall", overall);
        row.put("categories", cats);
        Map<String, Object> byGroup = new LinkedHashMap<>();
        for (String g : List.of("存活", "死亡")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("total", g.equals("死亡") ? 168 : 3681);
            m.put("missing", 0);
            m.put("missingRate", 0.0);
            List<Map<String, Object>> gc = new ArrayList<>();
            for (String c : cats) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("label", c);
                long n = g.equals("死亡") ? (c.equals("死亡") ? 168 : 0)
                        : (c.equals("存活") ? 3681 : 0);
                one.put("n", n);
                one.put("pct", n * 100.0 / (g.equals("死亡") ? 168 : 3681));
                one.put("display", n + " (" + String.format(java.util.Locale.ROOT,
                        "%.1f", n * 100.0 / (g.equals("死亡") ? 168 : 3681)) + "%)");
                gc.add(one);
            }
            m.put("categories", gc);
            byGroup.put(g, m);
        }
        row.put("byGroup", byGroup);
        row.put("test", testMap("χ²", 0.0001, "期望频数 ≥5，用卡方"));
        row.put("smd", smdMap(1.750, true));
        return row;
    }

    private static Map<String, Object> testMap(String method, double p, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("method", method);
        m.put("computed", true);
        m.put("statistic", 1.234);
        m.put("df", 1.0);
        m.put("p", p);
        m.put("pDisplay", p < 0.0001 ? "<0.0001" : String.format(java.util.Locale.ROOT, "%.4f", p));
        m.put("significant", p < 0.05);
        m.put("note", note);
        return m;
    }

    private static Map<String, Object> smdMap(double v, boolean computed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("value", v);
        m.put("computed", computed);
        m.put("balanced", v < 0.1);
        m.put("display", String.format(java.util.Locale.ROOT, "%.3f", v));
        m.put("note", "合并标准差为分母（Austin 2011 口径）");
        return m;
    }

    /** 漏斗步骤行。{@code remaining} 是执行本步后的剩余，{@code excluded} 是本步边际排除 */
    private static Map<String, Object> stepRow(String label, long remaining,
                                               long excluded, long prev) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("label", label);
        row.put("remaining", remaining);
        row.put("excluded", excluded);
        row.put("excludedPercent", prev <= 0 ? null : excluded * 100.0 / prev);
        return row;
    }

    /**
     * 字典行。**总行数必须与 dictionaryCounts 之和一致**，否则守卫会红——
     * 这本身就是它要守的东西，故不能用「随便几行」。
     *
     * <p>用真实行结构（{@code VariableService.variableRow} 的产物形态）：
     * {@code code/name/unit/type/referenceRange/module}，io 模块另带 {@code ioType}。
     */
    private static List<Map<String, Object>> dictionaryRows() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            rows.add(dictRow("drug", "D" + i, "药品" + i, "mg", "数值（带单位）", "正常 0 ~ 10"));
        }
        for (int i = 0; i < 2; i++) {
            rows.add(dictRow("io", "I" + i, "出入量" + i, "ml", "数值（带单位）", null));
        }
        rows.add(dictRow("observe", "O0", "观测0", "", "未声明", null));
        rows.add(dictRow("abs", "A0", "血气0", "", "未声明", "正常 7.35 ~ 7.45"));
        rows.add(dictRow("lab", "L0", "检验0", "mmol/L", "未声明", "正常 3.5 ~ 5.5"));
        return rows;
    }

    private static Map<String, Object> dictRow(String module, String code, String name,
                                               String unit, String type, String ref) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("module", module);
        r.put("code", code);
        r.put("name", name);
        r.put("unit", unit);
        // type / referenceRange 是<b>页面</b>形态（装配后的三态与描述串），
        // 包内字典<b>不用它们</b>（见 PackTextWriter.dictionaryCsv）。
        // 仍写进 fixture，是为了让「包里没用页面形态」这件事可被反证：
        // 若有人改回读 type/referenceRange，列名与列数都会变，守卫当场红
        r.put("type", type);
        r.put("referenceRange", ref);
        // 五个原始列：与 VariableService.listRowsUncapped() 补进来的键同名。
        // 真库里这些列可能为 NULL（risk_min/risk_max 常见），故这里也留空
        r.put("isNumber", "1");
        r.put("valMin", "0");
        r.put("valMax", "100");
        r.put("riskMin", module.equals("lab") ? "3.5" : null);
        r.put("riskMax", module.equals("lab") ? "5.5" : null);
        if (module.equals("io")) {
            r.put("ioType", "i");
        }
        return r;
    }

    /** 逐模块计数。**必须与 {@link #dictionaryRows} 的实际条数逐模块一致** */
    private static Map<String, Long> dictionaryCounts() {
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("drug", 3L);
        m.put("io", 2L);
        m.put("observe", 1L);
        m.put("abs", 1L);
        m.put("lab", 1L);
        return m;
    }

    /** 固定的 manifest 行，替代 {@code ExportService.manifestRows}（那里要连库） */
    private static List<String[]> fixedManifestRows() {
        return List.of(
                new String[]{"证据状态", "不完整（缺项见下方清单；数据集可用，但论文须声明缺口）"},
                new String[]{"数据集编码", "DS-20261107-001"},
                new String[]{"物理表名", "research_ds_ds_20261107_001"},
                new String[]{"基线停留数（分母）", "6623"},
                new String[]{"队列筛选条件", "停留天数：≥3"},
                new String[]{"编译后 WHERE", "(s.los_days >= ?)"},
                new String[]{"绑定参数", "[3]"},
                new String[]{"源码提交", "(未取到)"},
                new String[]{"缺失证据项", "git_commit, source_watermark"});
    }

    private static PackSpec spec() {
        return new PackSpec("DS-20261107-001", "{\"losDaysMin\":3}", filter(), "deceased",
                // 来源 IP 用文档保留段（RFC 5737 的 192.0.2.0/24）。不用内网段是刻意的：
                // tools/scan-secrets.js 会把任何内网 IP 判为阻断，而它拦得对——
                // 真实 IP 一旦进了测试代码就会随仓库扩散。取一个「明确不可路由」的值，
                // 既满足断言需要，又让涉密扫描保持干净。
                "统计科", "论文投稿", null, "zhang.san", "192.0.2.10");
    }

    /**
     * 一份「全部 PASS」的预检结果。
     *
     * <p>构造真实 {@link ConsistencyItem} 而不是 mock：{@code consistencyCsv} 要读
     * 十几个字段，mock 只能覆盖调用点用到的那些，而「用不到的字段」在序列化时
     * 会写空——那是**看起来通过的测试**。
     */
    private static PrecheckResult precheck() {
        List<ConsistencyItem> items = new ArrayList<>();
        items.add(item("table1.vs.datasetRowCount", "队列分母：Table 1 与纳排漏斗", "A",
                "table1.total", 3849L, "funnel.finalCount", 3849L,
                ConsistencyItem.Verdict.PASS,
                // 【必须相等类的差额必须是 null，不是 0】
                // 写 0 会让人以为差额是算出来的；留空表达的是「这类不适用差额」。
                // 真实现（PackConsistencyChecker.equal）也是 ok ? null : aValue-bValue
                null,
                "相等：两侧都是 3,849，且来自同一次取数的两个入口。"));
        items.add(item("where.frozen", "冻结条件比对：本次编译 WHERE 与 manifest 记录", "-",
                "本次 WHERE", "(s.los_days >= ?)", "manifest WHERE", "(s.los_days >= ?)",
                ConsistencyItem.Verdict.PASS, null,
                "逐字相同（只忽略空白差异），绑定参数 JSON 归一后一致。"));
        items.add(item(PackTextWriter.CONTENT_HASH_ITEM_KEY,
                "宽表内容哈希：出包时重算 vs 构建时记录", "-",
                "重算值", "0123456789abcdef", "记录值", "0123456789abcdef",
                ConsistencyItem.Verdict.PASS, null,
                // 与 PackConsistencyChecker.contentHashItem 的 PASS 分支同文案：
                // 它已含 CONTENT_HASH_DISCLAIMER 原文，故序列化处不会补第二次
                "重算的宽表内容哈希与构建时记录相同。"
                        + PackTextWriter.CONTENT_HASH_DISCLAIMER
                        + "——图表的数字来自各自取数，不是宽表算出来的。"));
        // 一条软缺口：证据类 UNKNOWN，允许出包但必须标注（INDEX.md 的缺口声明区靠它）
        items.add(item("source_watermark", "源抽取水位：manifest 是否记录", "-",
                "记录值", null, "应有值", "非空",
                ConsistencyItem.Verdict.UNKNOWN, null,
                "manifest 未记录源抽取水位（数据缺口，增量抽取启用后才有）。"
                        + "故不能证明「从源库重跑可复现」。",
                ConsistencyItem.ItemClass.EVIDENCE));

        Map<String, Long> dens = new LinkedHashMap<>();
        dens.put("base", 6623L);
        dens.put("cohort", 3849L);
        dens.put("table1", 3849L);
        dens.put("los", 3849L);
        dens.put("outcome", 3849L);
        dens.put("score", 3849L);
        dens.put("scoreN", 288L);
        dens.put("dictTotal", 8L);

        Map<String, Long> counts = dictionaryCounts();

        // 用 of() 而不是直接构造：阻断/缺口的判定规则只在那里一处
        // （自己 new 一个 PrecheckResult 会让「哪些项阻断」这条规则出现第二个副本）
        return PrecheckResult.of(items, dens, counts, null);
    }

    private static ConsistencyItem item(String key, String name, String group,
                                        String aLabel, Object aValue, String bLabel,
                                        Object bValue, ConsistencyItem.Verdict v,
                                        Long gap, String explain) {
        return item(key, name, group, aLabel, aValue, bLabel, bValue, v, gap, explain,
                ConsistencyItem.ItemClass.DENOMINATOR);
    }

    private static ConsistencyItem item(String key, String name, String group,
                                        String aLabel, Object aValue, String bLabel,
                                        Object bValue, ConsistencyItem.Verdict v,
                                        Long gap, String explain,
                                        ConsistencyItem.ItemClass cls) {
        return new ConsistencyItem(key, name, group,
                aLabel, aValue, "/api/stats/table1?filter=…（build() 的 raw.size()）",
                bLabel, bValue, "/api/cohort/funnel?filter=…",
                v, gap, explain, cls);
    }

    // ---------------------------------------------------------------- 调用辅助

    /**
     * 出包调用：<b>7 参</b>（snapshot / items / measures / figures / spec / exportCode / time）。
     *
     * <p><b>为什么 items 与 measures 都要传，而且都从同一个 snapshot 派生：</b>
     * 包内校验记录的每一行必须来自本次取数。这里传进去的 {@code precheck().items()}
     * 是从同一份 {@code snapshot} 造出来的（同一个 3,849 / 6,623），故
     * 「校验说 3,849、图里也是 3,849」是结构性的，不是运气。
     *
     * <p><b>figures 走 restamper 而不是 snapshot 里那三个 Built：</b>
     * 取数时还没有指纹，指纹的输入包含取数结果，故顺序必须是
     * 「取数 → 算指纹 → 重排版」。这个辅助方法模拟的就是编排层的那一步。
     */
    private static PackBuilder.Built build(PackSnapshot snapshot, String computedAt) {
        return builder().build(snapshot, precheck().items(),
                PackMeasures.fromSnapshot(snapshot),
                new PackBuilder.ChartFigures(snapshot.los(), snapshot.outcome(), snapshot.score()),
                spec(), "PK20261107220000001", computedAt);
    }

    /**
     * <b>真构建器必须对每一件产物调用一次回调</b>，且顺序与 {@code allPaths} 的声明顺序一致。
     *
     * <p><b>为什么这条必须打在真构建器上、而不是编排层的替身上：</b>替身 {@code Engine}
     * 的回调是测试自己发的，它只证明「编排层会把回调接上」，<b>完全证明不了构建器
     * 会每件都调</b>。我做过一次反证：把 {@code Emitter.add} 里的
     * {@code onFile.accept(file)} 删掉（只 {@code files.add}、不回调），
     * {@code PackServiceGuardTest} 9 例与 {@code PackDeterminismGuardTest} 45 例
     * <b>全绿</b>——因为没有任何断言在看真构建器。那条反证把本用例的必要性直接量出来了。
     *
     * <p><b>为什么不断言「与 INDEX.md 清单顺序一致」：</b>那不可能成立。
     * {@code INDEX.md} 的对照表按 {@code path} 排序（为了与 {@code SHA256SUMS.txt}
     * 两处对读），而组装顺序是 {@code VERIFIED_PATHS} 的声明顺序；两者首个位置就不同
     * （组装第 1 项是 {@code manifest.csv}，INDEX 第 1 项是 {@code INDEX.md} 自己）。
     * 而且回调发生时 {@code INDEX.md}（第 22 件）与 {@code PACK-LOG}（第 24 件）
     * 多数还不存在，按 INDEX 顺序比在物理上无解。故锚定 {@code allPaths}。
     */
    @Test
    @DisplayName("改坏动作：把 Emitter.add 里的 onFile.accept(file) 删掉 → 本用例红（实测：删掉后 54 例全绿）")
    void builderCallsBackOncePerFileInDeclarationOrder() {
        List<String> accepted = new ArrayList<>();
        PackSnapshot s = snapshot("2026-11-07 22:00:00");
        PackBuilder.Built built = builder().build(s, precheck().items(),
                PackMeasures.fromSnapshot(s),
                new PackBuilder.ChartFigures(s.los(), s.outcome(), s.score()),
                spec(), "PK20261107220000001", "2026-11-07 22:00:00",
                f -> accepted.add(f.path()));

        assertEquals(PackBuilder.allPaths(), accepted,
                "回调收到的路径序列必须逐项等于 PackBuilder.allPaths()。"
                        + "期望 " + PackBuilder.allPaths().size() + " 项，实际 " + accepted.size()
                        + " 项：" + accepted + "。"
                        + "少了说明某段 appendXxx 没有走 Emitter（界面进度会停在 23/24，不报错）；"
                        + "多了说明同一件被追加两次；顺序不同说明有人在组装中途插入了一件。"
                        + "**注意：不要改成与 INDEX.md 比对**——INDEX 按 path 排序且含"
                        + "本文件自身与后两件，回调时它们还不存在");

        // 件数交叉核：回调次数必须等于包里实际件数，否则「进度到 100%」与实际件数无关
        assertEquals(built.files().size(), accepted.size(),
                "回调次数必须等于实际产出件数。两者不等时，界面上的「24/24」"
                        + "与手里那份包的件数是两件事——而界面是用户唯一的判断依据");
    }

    /** 带真实 restamper 的构建器。restamper 用 {@code ChartExportService} 的实现，不 mock 字节 */
    private static PackBuilder builder() {

        return new PackBuilder(code -> fixedManifestRows(),
                // 传 null 的 ChartService 是刻意的：restamp 按契约<b>不得取数</b>，
                // 若它偷偷调 charts 的任一方法就会 NPE，于是这条用例当场红。
                // 这比「用 mock 并断言零调用」更直接（不需要 mock 框架）
                new ChartExportService(null)::restamp);
    }

    /**
     * 把 Jackson 的 {@code fieldNames()} 转成有序集合，用于「实际键集」这类失败信息。
     *
     * <p>直接打印 {@code fieldNames()} 会得到一个 Iterator 的 {@code toString}
     * （形如 {@code java.util.LinkedHashMap$LinkedKeyIterator@1f2a3}），
     * 而那句话不带任何键名——读失败信息的人仍不知道缺了什么。
     */
    /**
     * 读一个源码文件的全部文本（UTF-8）。
     *
     * <p><b>为什么路径写成相对仓库根的 {@code src/main/java/...}：</b>Surefire 的
     * 工作目录就是模块根，与 {@code PackTaskStoreTest} 读 {@code deploy/sql} 的做法一致。
     * 找不到时抛 {@link AssertionError} 而不是 IOException——「源码没了或路径改了」
     * 是这条守卫要报的缺陷，不是测试环境问题。
     */
    private static String readSource(String relPath) {
        try {
            return java.nio.file.Files.readString(
                    java.nio.file.Path.of(relPath), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new AssertionError("读不到源码文件 " + relPath + "（结构断言依赖它）："
                    + e.getMessage(), e);
        }
    }

    /**
     * 去掉 Java 的 {@code //} 行注释与 {@code /* *}{@code /} 块注释，保留其余文本。
     *
     * <p><b>为什么不直接用正则删「以 // 开头到行尾」：</b>字符串字面量里可能出现
     * {@code "http://..."}，那样会把半个字符串删掉，于是往后所有计数都错位。
     * 本条按<b>逐字符状态机</b>走（认识双引号与字符常量、认识转义），
     * 比正则可靠，且它对「注释里提到某个方法名」这类情况正是我们要的效果。
     */
    private static String stripJavaComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            // 行注释：跳到行尾（保留换行，行号不变）
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            // 块注释：跳到配对的 */
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(i + 2, n);
                continue;
            }
            // 字符串 / 字符常量：整段照抄，内部的 // 与 /* 都不算注释
            if (c == '"' || c == '\'') {
                char quote = c;
                out.append(c);
                i++;
                while (i < n) {
                    char d = src.charAt(i);
                    out.append(d);
                    i++;
                    if (d == '\\' && i < n) {
                        out.append(src.charAt(i));
                        i++;
                        continue;
                    }
                    if (d == quote) {
                        break;
                    }
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** 统计 {@code needle} 在 {@code haystack} 里的出现次数（非重叠）。 */
    private static int countOf(String haystack, String needle) {
        int n = 0;
        int at = haystack.indexOf(needle);
        while (at >= 0) {
            n++;
            at = haystack.indexOf(needle, at + needle.length());
        }
        return n;
    }

    private static java.util.Set<String> iterableToSet(java.util.Iterator<String> it) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        while (it.hasNext()) {
            out.add(it.next());
        }
        return out;
    }

    /**
     * 取一个 JSON 对象的键名，<b>保持出现顺序</b>。
     *
     * <p><b>为什么返回 {@code List} 而不是 {@code Set}：</b>键集断言在这里有两件事要说——
     * 「恰好这几个」与「顺序没变」。用 Set 会把后者丢掉，而 {@code filter} 节的键序
     * 是给人读的（{@code raw} → {@code described} → {@code is_empty} 是由粗到细），
     * 有人调整顺序时接收方读到的第一句就变了。
     *
     * <p>Jackson 的 {@code ObjectNode} 由 {@code LinkedHashMap} 支撑，故
     * {@code fieldNames()} 的迭代顺序就是写入顺序，可以当顺序依据。
     */
    private static List<String> fieldNames(com.fasterxml.jackson.databind.JsonNode node) {
        assertNotNull(node, "要对键集断言的节点不存在");
        List<String> out = new ArrayList<>();
        java.util.Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            out.add(it.next());
        }
        return out;
    }

    private static String text(PackFile f) {
        assertNotNull(f, "文件不存在");
        return new String(f.bytes(), StandardCharsets.UTF_8);
    }

    /**
     * 把 {@code analysis-config.json} 解析成树。
     *
     * <p><b>为什么不直接 grep 文本：</b>分母账本是嵌套数组，文本断言只能判
     * 「出现过某个 id」，判不出「这一项的 definition 非空」或「项数恰好 13」——
     * 而漏项正是这条守卫要抓的东西。
     *
     * <p>解析失败时抛 {@link AssertionError} 而不是 IOException：文件内容不合法
     * 是本守卫要报的缺陷，不是测试环境问题。
     */
    private static com.fasterxml.jackson.databind.JsonNode jsonOf(PackBuilder.Built built) {
        PackFile f = built.file(PackBuilder.P_CONFIG);
        assertNotNull(f, "analysis-config.json 不存在");
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(new String(f.bytes(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new AssertionError("analysis-config.json 不是合法 JSON：" + e.getMessage(), e);
        }
    }

    private static boolean hasBom(byte[] b) {
        return b != null && b.length >= 3
                && b[0] == (byte) 0xEF && b[1] == (byte) 0xBB && b[2] == (byte) 0xBF;
    }

    /**
     * 复算 {@code pack_fingerprint} 的**输入串**（不是结果）。
     *
     * <p>用它来断言「21 行」「含 manifest.csv」「不含 INDEX.md」——
     * 这三条只有看到输入串才查得出。只看结果是一个 64 位十六进制，
     * 无法判断它覆盖了谁。
     */
    private static String fingerprintInputText(List<PackFile> files) {
        List<PackFile> covered = new ArrayList<>();
        for (PackFile f : files) {
            if (f.verified() && !PackBuilder.P_INDEX.equals(f.path())) {
                covered.add(f);
            }
        }
        covered.sort(java.util.Comparator.comparing(PackFile::path));
        StringBuilder sb = new StringBuilder();
        for (PackFile f : covered) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(f.path()).append(':').append(PackTextWriter.sha256Hex(f.bytes()));
        }
        return sb.toString();
    }

    /**
     * 按 RFC 4180 拆一行 CSV（支持双引号包裹与引号翻倍）。
     *
     * <p><b>为什么不能直接 {@code split(",")}：</b>说明列里常含中文逗号与英文逗号，
     * 而含逗号时 {@code PackTextWriter.csv()} 会加引号。裸 {@code split} 会把一个字段
     * 拆成两三段，于是「列数恰好 11」这种断言在真数据上永远失败，
     * 而失败信息指向列数、真因是拆错了。
     */
    private static String[] splitCsv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }
}
