package com.ccr.web.stats.pack;

import com.ccr.web.cohort.CohortFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 研究包编排层的三条结构守卫。
 *
 * <p>这三条守的都是<b>「看起来能跑、但会产出两份不同的包共用一个名字」</b>
 * 这一类缺陷。它们不靠跑通流程来验证——流程跑通时缺陷恰恰不可见：
 * 包里 24 件齐备、校验清单逐行通过，只有把两份材料并排读才发现数字不一致。
 *
 * <p><b>每一条都能被一个具体的改坏动作反证</b>，改法写在各自的 {@code @DisplayName} 后。
 * 「改了不会红」的守卫等于没有守卫，故这里刻意避免「只断言方法存在」这种
 * 恒真写法。
 */
@DisplayName("出包编排层结构守卫")
class PackServiceGuardTest {

    private static final Path SERVICE_SRC =
            Path.of("src/main/java/com/ccr/web/stats/pack/PackService.java");

    private static final Path BUILDER_SRC =
            Path.of("src/main/java/com/ccr/web/stats/pack/PackBuilder.java");

    // ================================================================
    // 守卫一：组装只能走构建器，而构建器里必须查「取数是否干净」
    // ================================================================

    @Nested
    @DisplayName("守卫一：requireClean 只在构建器里，出包路径只有两条")
    class CleanCheckHasOneHome {

        /**
         * 这条守卫的形态为什么是「构建器里有 requireClean + 编排层只有两处 build 调用」，
         * 而不是任务书里最初的「runTask 体内出现 requireClean()」：
         *
         * <p><b>因为后者防不住真正要防的那件事。</b>要在编排层里查一遍
         * {@code requireClean()}，只是把同一条规则写到第二个地方；而
         * 「将来有人另加一条出包路径绕过 {@code PackBuilder.build}」时，
         * 那条新路径根本不经过 {@code runTask}，于是 {@code runTask} 里有没有
         * 那一句<b>与它毫无关系</b>。反过来，新路径若直接调
         * {@code PackBuilder.build}，它自动被 {@code requireClean()} 拦住——
         * 所以真正有效的判据是两件事：<b>规则只有一份</b>（在构建器里），
         * 且<b>所有组装都经过构建器</b>（编排层里对 {@code build} 的调用点数目固定且都在已知的两个方法内）。
         *
         * <p>再加一条：若将来有人在 {@code runTask} 里<p>也</p>补一句
         * {@code requireClean()}，本组第一条会红（它断言那里<b>不</b>出现）。这不是
         * 洁癖——两处各查一次时，删掉其中任何一处测试都还是绿的，
         * 而「删掉的是构建器那一处」意味着此后所有路径都失去保护。
         */
        @Test
        @DisplayName("改坏动作：把 PackBuilder.build 里的 snapshot.requireClean(); 删掉 → 本用例红")
        void builderStillChecksClean() throws IOException {
            // build 现在有两个重载（6 参、8 参）。**不能只截第一个方法体**：
            // 6 参那个是纯委托（`return build(..., f -> {})`），它本来就没有
            // requireClean —— 截它会得到一句恒真也恒假都不对的断言。
            //
            // 正确的判据是「这条规则在主路径上恰好一份」：
            //   · 有且只有一个 build 重载体内出现 requireClean()（防「两处各查一次」）；
            //   · 其余重载必须是纯委托（体内出现 `return build(`）。
            // 后者比「也存在方法体」更严：若某个重载自己拼产物，它就不委托了，
            // 而那正是「新增第三条出包路径」的形态。
            List<String> bodies = methodBodies(BUILDER_SRC, "build");
            assertTrue(bodies.size() >= 2,
                    "build 必须保留 6 参与 8 参两个重载（前者给不关心进度的调用点），"
                            + "实际找到 " + bodies.size() + " 个");
            int withClean = 0;
            for (String body : bodies) {
                if (body.contains("requireClean()")) {
                    withClean++;
                }
            }
            assertEquals(1, withClean,
                    "在 " + bodies.size() + " 个 build 重载里，requireClean() 必须**恰好**出现一次。"
                            + "它是「取数是否干净」这条规则的唯一落点：删掉之后，"
                            + "Table 1 超上限会产出一份 0 行且合法的 CSV，"
                            + "看起来像「这批人没有任何变量」——比报错危险得多；"
                            + "而出现两次时，删掉其中一处测试仍会绿，"
                            + "而删掉的可能正是主路径那一处。实际 " + withClean + " 处");

            // 委托的那个重载必须真的委托：若它自己拼产物，新增路径就绕过了
            // requireClean / 指纹 stamping / 24 件齐备校验
            for (String body : bodies) {
                if (!body.contains("requireClean()")) {
                    assertTrue(body.contains("return build("),
                            "不含 requireClean 的 build 重载必须是纯委托（体内含 `return build(`）。"
                                    + "它若自己组装，就是第三条出包路径——而新路径不经过"
                                    + "requireClean、不经过指纹 stamping、也不经过 24 件齐备校验，"
                                    + "产出的包在形式上仍然合格。实际方法体：" + body);
                }
            }
        }

        @Test
        @DisplayName("改坏动作：在 runTask 体内加一句 s.requireClean(); → 本用例红")
        void runnerDoesNotDuplicateTheCheck() throws IOException {
            String body = methodBody(SERVICE_SRC, "runTask");
            assertFalse(body.contains("requireClean"),
                    "runTask 体内不得再查一次 requireClean()：那是同一条规则的第二份副本。"
                            + "两处并存时，删掉构建器那一处测试仍全绿——而那时所有组装路径"
                            + "都已失去保护。规则只有一份，且在 PackBuilder.build 里。");
        }

        @Test
        @DisplayName("改坏动作：在 PackService 里新写一个方法直接调 checker.fetch + 自己拼 ZIP → 本用例红")
        void allAssemblyGoesThroughBuilder() throws IOException {
            String src = stripComments(SERVICE_SRC);
            // 数「调组装」的次数：只允许 runTask 与 rebuild 两处，都走 engine.build
            int buildCalls = count("engine.build(", src);
            assertEquals(2, buildCalls,
                    "出包组装必须只有两条路径（任务内 runTask、下载时 rebuild），且都经 engine.build。"
                            + "实测 " + buildCalls + " 处。新增第三条路径时，它多半会绕过"
                            + "PackBuilder.build —— 于是 requireClean、指纹 stamping、24 件齐备"
                            + "校验全部失效，而产出的包形式上仍然合格。");

            // 两条调用必须分别落在两个已知方法体内，防止「某一处被删、另两处各调一次」
            assertTrue(methodBody(SERVICE_SRC, "runTask").contains("engine.build("),
                    "runTask 体内必须有一处 engine.build：任务内组装只能走构建器。");
            assertTrue(methodBody(SERVICE_SRC, "rebuild").contains("engine.build("),
                    "rebuild 体内必须有一处 engine.build：磁盘未命中时的重建只能走构建器。"
                            + "若它自己拼文件，重建出来的包会与任务内那份在格式上分叉——"
                            + "而 pack_id 校验只比对内容哈希，分叉的格式不一定被它抓住。");
        }
    }

    // ================================================================
    // 守卫二：抢不到任务时不得抛异常
    // ================================================================

    /**
     * 抢不到任务（{@code claim} 更新 0 行）是<b>正常并发</b>，不是错误。
     *
     * <p>改坏动作有两条，都会被这条用例抓住：
     * <ol>
     *   <li>把 <code>if (!store.claim(id)) return;</code> 改成 <code>throw ...</code>
     *       → 本用例因「抛了异常」而红；</li>
     *   <li>删掉那句 return、让它继续往下跑 → 本用例因「多执行了语句」
     *       （心跳、markFailed 或任何取数动作）而红。</li>
     * </ol>
     *
     * <p><b>为什么断言「只执行了一条语句」而不是「markFailed 没被调用」：</b>
     * 后者只能抓住第二条改法；而漏掉 return 之后的第一个副作用是
     * {@code heartbeat}，不是 {@code markFailed}——那时任务会被一条
     * 「刷新心跳」的语句悄悄续命，界面继续显示生成中。
     * 断言执行条数把整条路径封死，比逐个点名某个方法更严。
     */
    @Test
    @DisplayName("改坏动作：把 claim 返回 false 时的 return 改成 throw，或删掉 return 让它继续跑 → 本用例红")
    void claimFalseIsBenign() {
        FakePackDb db = new FakePackDb();
        // 已处于 checking：claim 的 CAS 只认 queued，故这次一定返回 false
        long taskId = db.seed(PackStatus.CHECKING.code(), null, "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        EngineSpy engine = new EngineSpy();
        // 真实审计写入器：替代 null 替身，好让「没抢到却继续跑」这条改法失败在
        // 一句说得清的断言上（执行条数），而不是失败在一个 NPE 上
        PackAuditWriter audit = new PackAuditWriter(db.registry(), props());
        PackService service = new PackService(store, null, engine, audit,
                Path.of("runtime/packs-test"));

        service.runTask(taskId);   // 必须正常返回，不抛

        assertEquals(1, db.executed.size(),
                "抢不到任务后只能执行那条 claim 语句，随后的任何写库动作都意味着"
                        + "「没抢到却继续推进」——那会让同一个任务被两个线程各推一步"
                        + "（而这只能从进度数字跳格看出来，事后无从复现）。实际执行了："
                        + db.executed);
        assertFalse(engine.touched,
                "抢不到任务后不得取数：一次全量取数是几十秒与数十条查询，"
                        + "在必然放弃的路径上做这件事，会在两人同时点「生成」时把库压垮。");
        assertEquals(PackStatus.CHECKING.code(), db.row(taskId).str("run_status"),
                "状态必须原样留在 checking，不得被本条路径改成 failed——"
                        + "那是另一个线程正在跑的任务。");
    }

    // ================================================================
    // 守卫三：重建时 pack_id 不一致必须拒绝
    // ================================================================

    /**
     * 磁盘文件被清理后，下载端点只能按登记条件重算一份。重算结果的
     * {@code pack_id} 与记录不同，说明数据已经变了——此时必须拒绝，不能交出字节流。
     *
     * <p>改坏动作：把 {@code rebuildChecked} 里那段
     * <code>if (expected != null && ... !expected.equals(actual)) throw new StaleException(...)</code>
     * 删掉（或把 {@code !} 去掉）→ 本用例红，且红在最早的一处：
     * 「本该拒绝却返回了字节」。这个改法在真实环境里的表现是：
     * 用户重新下载「旧包」，拿到的却是按今天的数据算出来的新包，
     * 包内数字与论文里已引用的不一致，而两份文件同名。
     *
     * <p><b>为什么同时断言「没有落盘」：</b>只抛异常不落盘还不够——
     * 若有人把落盘挪到校验之前，下一轮下载会在磁盘上命中
     * 「名字是旧包、内容是今天的数据」的文件，而那时这次校验根本不会再跑。
     * 落盘必须在校验之后，故这里对目录内容也做一次断言。
     */
    @Test
    @DisplayName("改坏动作：删掉 rebuildChecked 里的 pack_id 比对（或去掉那个 !）→ 本用例红")
    void rebuildWithDifferentPackIdMustRefuse(@TempDir Path tmp) throws IOException {
        FakePackDb db = new FakePackDb();
        long taskId = db.seed(PackStatus.READY.code(), null, "alice");
        // 记录里的身份
        db.row(taskId).f.put("pack_id", "pkOLD0000000");
        db.row(taskId).f.put("export_code", "PK20261107000000000001");

        PackTaskStore store = new PackTaskStore(db.registry(), props());
        PackTaskStore.PackTaskRow row = store.find(taskId).orElseThrow();

        // 重算得到另一个身份：数据已变
        EngineSpy engine = new EngineSpy();
        engine.packId = "pkNEW1111111";
        PackAuditWriter audit = new PackAuditWriter(db.registry(), props());
        PackService service = new PackService(store, null, engine, audit, tmp);
        PackDownloadService downloads = new PackDownloadService(service, audit);
        int auditRowsBefore = db.rows.size();

        PackDownloadService.StaleException e = assertThrows(
                PackDownloadService.StaleException.class,
                () -> downloads.regenerate(row),
                "重算得到的包标识与记录不一致时必须拒绝：两份不同的材料共用一个名字，"
                        + "而用户会拿新包替换论文里已引用的旧包。");

        assertEquals("pkOLD0000000", e.expectedPackId(),
                "拒绝理由必须点出记录中的标识，用户才能对上自己手里的那份");
        assertEquals("pkNEW1111111", e.actualPackId(),
                "拒绝理由必须点出重算得到的标识，否则无法说明「已变成另一份」");

        try (var stream = Files.list(tmp)) {
            assertEquals(0, stream.count(),
                    "身份不一致时不得落盘：落盘之后下一轮下载会在磁盘上命中"
                            + "「名字是旧包、内容是今天的数据」的文件，而那时校验不会再跑一遍。");
        }
        assertFalse(engine.zipCalled,
                "身份不一致时连打包都不该做：打了包却没人能拿，"
                        + "只会让内存峰值在失败路径上翻倍。");
        assertEquals(auditRowsBefore, db.rows.size(),
                "身份不一致时不得写审计：那一行会记成一次「重新生成」并带上一份"
                        + "从未交出去的包的大小，而审计只增不删——这条假记录会永久留存。");
    }

    @Test
    @DisplayName("对照：身份一致时必须正常交出字节（防止上一条被写成「永远拒绝」）")
    void rebuildWithSamePackIdServes(@TempDir Path tmp) throws IOException {
        FakePackDb db = new FakePackDb();
        long taskId = db.seed(PackStatus.READY.code(), null, "alice");
        db.row(taskId).f.put("pack_id", "pkSAME000000");
        PackTaskStore store = new PackTaskStore(db.registry(), props());
        PackTaskStore.PackTaskRow row = store.find(taskId).orElseThrow();

        EngineSpy engine = new EngineSpy();
        engine.packId = "pkSAME000000";        // 与记录一致
        // 用真实审计写入器：FakePackDb 不区分表名（它整个替身只有一张内存表），
        // 故这里验的是「确实写了一行」，而不是「写进了哪张表」——
        // 目标表由 SQL 里的表名决定，那一点只能靠读代码或真库联调确认。
        PackAuditWriter audit = new PackAuditWriter(db.registry(), props());
        PackService service = new PackService(store, null, engine, audit, tmp);
        PackDownloadService downloads = new PackDownloadService(service, audit);
        int auditRowsBefore = db.rows.size();

        PackDownloadService.Served served = downloads.regenerate(row);

        assertEquals(PackDownloadService.Served.REGENERATED, served.source(),
                "重算产出的来源标记必须如实：用户有权知道这份是今天复现的，不是当初那份");
        assertEquals("pkSAME000000", served.packId());
        assertTrue(served.bytes().length > 0, "一致时必须交出字节，否则下载端点永远拿不到包");
        assertTrue(engine.zipCalled, "一致时必须真的打包：交出去的是 ZIP 字节，不是组装结果");
        try (var stream = Files.list(tmp)) {
            assertEquals(1, stream.count(), "一致时必须落盘一份，供后续下载直接命中");
        }
        assertEquals(auditRowsBefore + 1, db.rows.size(),
                "一致时必须新写一行审计：重新生成是一次真实的外发动作，"
                        + "而审计的意义正是「这一次外发」有记录。");
    }

    // ================================================================
    // 替身与工具
    // ================================================================

    /**
     * 记录「有没有被碰过」的引擎替身。
     *
     * <p><b>为什么用一个会记账的替身，而不是一调就抛的替身：</b>
     * 「一调就抛」只能证明「某条路径没被走到」，一旦它被走到，测试红的原因是
     * 一个异常而不是一句说得清的话。记账之后断言可以点名<b>是哪一步被碰了</b>，
     * 而这正是这条守卫要守的东西（取数 / 打包是否在放弃路径上发生）。
     *
     * <p><b>{@code paths} 与 {@code callBackPerFile} 是给进度守卫用的：</b>
     * 前者决定这件包「有几件」，后者决定「回调有没有真的每件都调」。
     * 两者分开是因为反证需要的正是「件数正确而回调没调」这一组合——
     * 若只用一个开关，反证会变成「件数也不对」，那时红的原因指向件数而不是回调。
     */
    static final class EngineSpy implements PackService.Engine {

        boolean touched;
        boolean zipCalled;
        String packId = "pkSAME000000";

        /** 组装产出的件数（按 {@link PackBuilder#TOTAL_FILES} 造，避免写死 24） */
        List<String> paths = PackBuilder.allPaths();
        /** {@code false} = 模拟「回调写了但只有最后一次生效」那种坏接线 */
        boolean callBackPerFile = true;

        @Override
        public PackSnapshot fetch(PackSpec spec) {
            touched = true;
            return snapshot();
        }

        @Override
        public List<ConsistencyItem> check(PackSnapshot s) {
            touched = true;
            return List.of();
        }

        @Override
        public String fingerprintOf(PackSnapshot s) {
            touched = true;
            return "fpfpfpfp";
        }

        @Override
        public PackBuilder.Built build(PackSnapshot s, List<ConsistencyItem> items,
                                       PackMeasures measures, PackSpec spec,
                                       String exportCode, String computedAt,
                                       java.util.function.Consumer<PackFile> onFile) {
            touched = true;
            // 造真实的 PackFile：回调的入参必须是真的产物，否则
            // 「回调被调了但拿到的是 null」这种错在替身里看不出来
            List<PackFile> files = new ArrayList<>();
            for (String p : paths) {
                PackFile f = new PackFile(p, PackFile.Kind.GENERATED, true,
                        new byte[] {(byte) p.length()});
                files.add(f);
                if (callBackPerFile) {
                    // **在追加之后立刻调**，与本类文档里那句「append 之后立刻」同形
                    onFile.accept(f);
                }
            }
            return new PackBuilder.Built(files, "packfp", packId, "fpfpfpfp",
                    files.size(), files.size());
        }

        @Override
        public byte[] zip(List<PackFile> files) {
            zipCalled = true;
            return new byte[]{1, 2, 3};
        }

        /** 最小可用快照：本组用例只关心身份比对，不关心取数内容 */
        private static PackSnapshot snapshot() {
            return new PackSnapshot("DS-TEST-001", "t", Map.of("available", true),
                    CohortFilter.empty(), Map.of(), Map.of(), null, null, null,
                    List.of(), Map.of(), 0L, 0L, "", List.of(), null, null, null,
                    PackSnapshotGuardTest.MARIADB);
        }
    }

    // ================================================================
    // 守卫四：进度必须被真实数据驱动，而不是只有 0 与 24
    // ================================================================

    /**
     * <b>组装期间每产出一件就写一次 {@code done_count} 与心跳。</b>
     *
     * <p><b>这条守卫防的是什么：</b>原先 {@code runTask} 只在组装完写一次
     * {@code store.progress(taskId, built.fileCount())}，于是界面上的
     * {@code done_count} 只有 0 与 24 两个取值——「已生成 18/24」
     * <b>从来没被真实数据驱动过</b>，它是一个二值动画。而 {@code markBuilding}
     * 到 {@code markReady} 之间是 24 件组装 + ZIP 压缩，十几到二十几秒的静默期，
     * 恰好落在 60 秒心跳阈值的邻居：「任务在正常跑却被判成已失联」这类缺陷
     * 只在慢库上出现，而代码看起来完全正确。
     *
     * <p><b>为什么断言的是「序列」而不是「最终值」：</b>最终值 24 在两种接线
     * （每件都调 / 只在最后调一次）下<b>都成立</b>。只有序列能分辨它们。
     * 这就是「值对不代表做法对」在本条上的落点。
     */
    @Nested
    @DisplayName("守卫四：进度按件推进（不是只有 0 与 24）")
    class ProgressIsPerFile {

        /**
         * <b>正例：{@code progress} 的实参序列必须是 1..24 的递增</b>（末尾不加额外一项）。
         *
         * <p><b>反证方式（已实测，见 {@link #callBackOffCollapsesToTwoValuedColumn}）：</b>
         * 把 {@code PackService.runTask} 里的回调改成空实现 {@code f -> { }}、
         * 并在组装后补一次 {@code store.progress(taskId, built.fileCount())}，
         * 本用例立刻红，实测 {@code expected: <[1, 2, …, 24]> but was: <[24]>}。
         * <b>没有这条反证，「回调写了」与「回调写了但只有最后一次生效」无法区分。</b>
         *
         * <p><b>为什么这里的 {@code was:} 是 {@code [24]} 而不是 {@code [0, 24]}：</b>
         * 因为本用例断言的是 <b>{@code progress()} 的实参</b>，而 {@code 0} 从来没被作为
         * 实参传进去过——它是 {@code markBuilding} 之前那一行的初始列值。
         * team-lead 原判据里的「序列变成 {@code [0, 24]}」描述的是 <b>{@code done_count}
         * 这一列的值序列</b>（含 seed 初值），那是另一条断言对象，由
         * {@link #callBackOffCollapsesToTwoValuedColumn} 单独守。
         * 两条都留下，因为它们的反证力不同：实参序列能抓「回调没接上」，
         * 列值序列能抓「界面看到的那个数」。
         */
        @Test
        @DisplayName("改坏动作：回调改成 f -> {} 并在组装后补一次 progress → 本用例红（实测 was: [24]）")
        void progressAdvancesPerFile() {
            ProgressProbe probe = runAndProbe(true, new EngineSpy());

            assertEquals(expectedRamp(), probe.doneWrites,
                    "progress(taskId, done) 的实参序列必须是 1.." + PackBuilder.TOTAL_FILES
                            + " 的逐个递增。实际序列：" + probe.doneWrites + "。"
                            + "若它是空的或只有一个 24，说明回调没有被真实接上——"
                            + "而那种包完全合格（24 件齐备、校验全过），"
                            + "只是界面上的进度条永远只有两头。");
        }

        /**
         * <b>{@code done_count} 这一列的取值序列——team-lead 那条判据的可执行形态。</b>
         *
         * <p><b>它与上一条的区别是断言对象：</b>上一条看 {@code progress()} 被调用时
         * 传了什么，这一条看 <b>库里那一列在每次写入之后读回来是什么</b>。后者多出来
         * 一个 {@code 0}，因为 {@code seed} 把行造成 {@code done_count=0}；
         * 前者没有 0，因为 {@code progress(0)} 从未被调用。
         *
         * <p><b>为什么这一条值得单独存在（不只是上一条的重复）：</b>
         * 上一条抓不到 {@code SQL_PROGRESS} 写错列的情形——
         * 例如把 {@code SET done_count = ?} 写成 {@code SET done_count = total_count}，
         * 那时 {@code progress(1..24)} 照传，实参序列完全正确，而界面永远显示 24/24。
         * 本条在每次写入后回读列值，故它能看见「传给 SQL 的值」与「落到列上的值」不一致。
         *
         * <p><b>关于 team-lead 原判据里的 {@code [0, 24]}——这里有一处必须说清的差异。</b>
         * 那条判据描述的形态是「回调关掉 + 组装后补一次 {@code progress(fileCount)}」，
         * 我实测过它确实产生 {@code [0, 24]}。但那是<b>旧实现</b>的形态；现在的实现
         * 除了回调之外还有一道 {@code done != fileCount 就中止}，故回调关掉时
         * <b>列值停在 {@code [0]} 并抛异常</b>，走不到补写那一步。
         *
         * <p>于是本用例断言 {@code [0]} 而不是 {@code [0, 24]}——
         * <b>当前实现比那条判据更严，断言旧的宽松形态会把它判成失败</b>。
         * 而 {@code [0, 24]} 作为<b>失败信息</b>留在这里：一旦有人去掉那道中止、
         * 又补上「组装后写一次」的兜底，列值就会变成 {@code [0, 24]}，本用例当场红。
         */
        @Test
        @DisplayName("done_count 列值 = [0,1,…,24]；回调关掉时停在 [0] 并中止（若见 [0,24] 说明有人补了兜底）")
        void doneCountColumnAdvancesPerFile() {
            ProgressProbe perFile = runAndProbe(true, new EngineSpy());
            ProgressProbe off = runAndProbe(false, new EngineSpy());

            // 正向：列值序列 = seed 的 0 加上 1..24
            List<Integer> expectedColumns = new ArrayList<>();
            expectedColumns.add(0);
            expectedColumns.addAll(expectedRamp());
            assertEquals(expectedColumns, perFile.columnWrites,
                    "每件回调时 done_count 的列值序列必须是 [0, 1, …, " + PackBuilder.TOTAL_FILES
                            + "]（0 是 seed 的初值，不是某次写入）。实际 " + perFile.columnWrites
                            + "。中间缺值说明某次 progress 的 UPDATE 被 WHERE 挡掉了——"
                            + "SQL_PROGRESS 的 WHERE 含 run_status = 'building'，"
                            + "状态没推进到 building 时它 0 行且不抛异常");

            // 反证：回调关掉 → 列值不得越过初值，且必须中止
            assertEquals(List.of(0), off.columnWrites,
                    "回调一次都不发时，done_count 必须停在初值 0。实际 " + off.columnWrites
                            + "。**若这里是 [0, " + PackBuilder.TOTAL_FILES + "]，说明有人"
                            + "在组装后补了一次 progress(fileCount())——那正是要禁掉的形态："
                            + "界面只有两端，中间 23 个状态从来没出现过**。"
                            + "**若这里是 1.." + PackBuilder.TOTAL_FILES + " 的递增，说明回调根本没关掉，"
                            + "本反证无效**（那时这条断言测的不是兜底，是别的东西）");
            assertNotNull(off.abortedWith,
                    "回调次数与实际产出不等时必须中止。实际未中止，列值 " + off.columnWrites
                            + "。不中止的后果是任务照常走到 ready，而界面停在 0/24——"
                            + "包里 24 件齐备、校验全过，只有进度是错的");
        }

        /**
         * <b>反证：回调一次都不被调时，{@code progress} 必须被调 <em>0</em> 次——而不是 1 次 {@code 24}。</b>
         *
         * <p><b>这条断言的对象是「次数」，不是「最终值」。</b>{@code 24} 这个最终值在两种
         * 实现下都成立（每件都调 / 只在最后调一次），故断言最终值测不出区别。
         * 而「{@code progress} 是否被调到」只有一种实现下为假：
         * <b>计数只能来自回调</b>。若实现里还留着「循环结束后补一次 {@code fileCount()}」
         * 的兜底，回调没接上时就会漏出那一次——<b>那一次的存在本身就是「回调没接上」的证据。</b>
         *
         * <p><b>另一个被这条一起守住的东西：{@code done != fileCount} 时中止。</b>
         * 本组用例喂的是「替身声明产出 24 件、但一次回调都不发」，
         * 这正是「某段 {@code appendXxx} 漏了走回调」的真实形态。此时若继续出包，
         * 得到的包完全合格（24 件齐备、校验全过），只是界面上的进度停在 23/24——
         * 不报错、不红任何断言。故必须抛。
         *
         * <p><b>实测：</b>实现抛的是
         * {@code [assemble] 进度回调被触发 0 次，而实际产出 24 件}。
         */
        @Test
        @DisplayName("改坏动作：回调一次都不调 → progress 调用次数必须为 0（不是 1 次 24），且出包中止")
        void withoutPerFileCallBackProgressNeverFires() {
            ProgressProbe probe = runAndProbe(false, new EngineSpy());

            assertEquals(0, probe.doneWrites.size(),
                    "{@code progress} 必须被调 0 次。实际 " + probe.doneWrites.size()
                            + " 次，序列 " + probe.doneWrites + "。"
                            + "非 0 说明计数没有跟着回调走——它很可能是从 "
                            + "built.fileCount() 读来的，即「循环结束后补一次」那种兜底。"
                            + "而那次补写的存在，恰恰证明回调没接上");

            assertEquals(PackBuilder.TOTAL_FILES, probe.declaredFileCount,
                    "本反证的前提是「替身声明产出 24 件、却一次回调都不发」——"
                            + "两个数不等时本用例测的就不是「回调没接上」，而是「件数也不对」，"
                            + "红的原因会指向件数");

            assertNotNull(probe.abortedWith,
                    "回调次数（0）与实际产出（24）不等时必须中止出包。"
                            + "中止的证据是抛出的报文：" + probe.abortedWith);
            assertTrue(probe.abortedWith.contains("进度回调"),
                    "中止原因必须点名「进度回调」，而不是笼统的组装失败——"
                            + "页面只显示这一列原因，写「出包失败」等于让用户在没有信息时重试。实际："
                            + probe.abortedWith);
        }

        /**
         * <b>心跳也必须跟着每件走，不能只靠 {@code progress}。</b>
         *
         * <p>本项目的 {@code SQL_PROGRESS} 确实同时写了 {@code heartbeat_time}，
         * 故严格说回调里的 {@code store.heartbeat()} 是冗余的。但方向是刻意选的：
         * 危险的是反过来（只刷心跳、进度不动）——那会得到「界面说 18/24
         * 但心跳比 18 更晚」这种两列互相矛盾的记录。
         *
         * <p>断言用「心跳次数 ≥ 件数」而不是「恰好等于」：将来有人在相邻步骤
         * 补一次心跳（合理）不该让这条红。**这是一条刻意留了余量的断言**，
         * 理由写在消息里，避免后来人把它「收紧」成等号后又被下一次合理改动打红。
         */
        @Test
        @DisplayName("组装期间心跳次数 ≥ 件数（只刷进度不刷心跳会被这条抓住）")
        void heartbeatFollowsEachFile() {
            ProgressProbe probe = runAndProbe(true, new EngineSpy());
            assertTrue(probe.heartbeatWrites >= PackBuilder.TOTAL_FILES,
                    "组装期间 heartbeat(taskId) 至少要被写 " + PackBuilder.TOTAL_FILES
                            + " 次（每件一次）。实际 " + probe.heartbeatWrites + " 次。"
                            + "心跳不足的症状不是报错，而是「任务在正常跑却被界面判成已失联」——"
                            + "用户点「重新生成」于是又排一个任务，原来那个还在跑。");
        }
    }

    /** 一次 {@code runTask} 里记下的两类写入，外加「出包被中止」的证据 */
    private static final class ProgressProbe {
        /** {@code progress()} 的<b>实参</b>序列（0 不会出现在这里：从没调过 progress(0)） */
        final List<Integer> doneWrites = new ArrayList<>();
        /**
         * {@code done_count} 这一列<b>写完之后读回来</b>的取值序列，含 {@code seed} 的初值。
         *
         * <p>它与 {@link #doneWrites} 不是同一件事：实参序列对了而 SQL 写错列时，
         * 这一列会照实暴露（例如写成 {@code SET done_count = total_count}，
         * 实参仍是 1..24，而列值永远是 24）。
         */
        final List<Integer> columnWrites = new ArrayList<>();
        int heartbeatWrites;
        /** 替身声明的件数（用来证明「次数 0」不是「件数也不对」） */
        int declaredFileCount;
        /** 中止原因；{@code null} 表示 runTask 正常返回 */
        String abortedWith;
    }

    /** 期望的 done 序列：1..N 递增，末尾 {@code markReady} 再写一次 N */
    private static List<Integer> expectedRamp() {
        List<Integer> out = new ArrayList<>();
        for (int i = 1; i <= PackBuilder.TOTAL_FILES; i++) {
            out.add(i);
        }
        // markReady 的 SQL 里 `done_count = total_count`，FakePackDb 会按 SQL 文本
        // 解析 SET 片段并按 total_count 的当前值落库，故这里不需要额外补一项
        return out;
    }

    /**
     * 跑一次 {@code runTask}，从假库的行里读回 {@code done_count} 的写入序列。
     *
     * <p><b>为什么从行里读、而不是给 store 换一个记账替身：</b>
     * 换替身只能证明「调用了某个方法」，而真正要证明的是
     * 「<b>库里的 done_count 真的经过了每个中间值</b>」——
     * 一个写错的 SQL（比如 {@code SET done_count = total_count}）在替身层面
     * 完全看不出问题，而在真库上界面永远显示 24。
     *
     * <p>故本探针在假库的 {@code applyUpdate} 之后读回该列的实际值。
     * 它比断言「调用了几次」更严：调用次数对、SQL 写错时，这里会红。
     */
    private static ProgressProbe runAndProbe(boolean perFile, EngineSpy engine) {
        engine.callBackPerFile = perFile;
        FakePackDb db = new FakePackDb();
        long taskId = db.seed(PackStatus.QUEUED.code(), null, "alice");
        ProgressProbe p = new ProgressProbe();
        // seed 之后、任何写入之前的列值。**必须在这里取**：它证明 [0, 24] 里的那个 0
        // 不是某次 progress(0) 写进去的，而是 markBuilding 之前那一行的初值
        p.columnWrites.add(db.row(taskId).i("done_count"));
        probe.set(p);

        PackTaskStore store = new PackTaskStore(db.registry(), props()) {
            // 记录两类写入。**覆盖父类方法而不是包一层**：包一层会在
            // 「父类某处调自己的方法」时漏记，而漏记的表现是绿。
            @Override
            public void progress(long id, int done) {
                super.progress(id, done);
                ProgressProbe cur = probe.get();
                if (cur != null) {
                    cur.doneWrites.add(done);
                    // 回读列值。**必须在 super.progress 之后**：这条断言要的是
                    // 「落到库里的数字」，不是「准备写进去的数字」
                    cur.columnWrites.add(db.row(id).i("done_count"));
                }
            }

            @Override
            public void heartbeat(long id) {
                super.heartbeat(id);
                ProgressProbe cur = probe.get();
                if (cur != null) {
                    cur.heartbeatWrites++;
                }
            }
        };

        PackAuditWriter audit = new PackAuditWriter(db.registry(), props());
        PackService service = new PackService(store, null, engine, audit,
                Path.of("runtime/packs-test-progress"));
        p.declaredFileCount = engine.paths.size();
        try {
            service.runTask(taskId);
        } catch (PackBuildException e) {
            // 中止是**预期**的一种结局（回调次数 != 件数时必须中止）。
            // 记下报文供断言点名原因，而不是让异常逃出去变成本组的意外失败
            p.abortedWith = e.getMessage();
        } finally {
            probe.remove();
        }
        return p;
    }

    /** 探针的中转（匿名子类读它，故不能用局部变量） */
    private static final ThreadLocal<ProgressProbe> probe = new ThreadLocal<>();

    private static com.ccr.config.DataSourceProperties props() {
        com.ccr.config.DataSourceProperties p = new com.ccr.config.DataSourceProperties();
        p.getResearch().getSchemas().setResearch("zing_ccr_db_prod");
        return p;
    }

    /**
     * 截出一个方法的<b>方法体</b>（`{` 到配对的 `}`）。
     *
     * <p><b>为什么不能全类 grep：</b>本类与构建器的注释里为了说明问题会引用
     * {@code requireClean()}、{@code builder.build} 这些字样——全文搜索会被注释
     * 骗过，于是「代码里已经没有这句」但守卫仍然绿。截方法体之前先剥掉注释，
     * 两道保险都保留：剥注释防「被注释骗过」，截方法体防「被别的方法骗过」。
     *
     * <p>找不到方法时<b>抛错而不是返回空串</b>：返回空串会让下面每条
     * {@code contains} 断言都变成「反向断言恰好成立」，于是一次改名就能让守卫
     * 静默失效。
     */
    private static String methodBody(Path file, String name) throws IOException {
        List<String> all = methodBodies(file, name);
        if (all.isEmpty()) {
            throw new AssertionError("在 " + file.getFileName() + " 里找不到方法 " + name
                    + "：本守卫依赖方法名作为定位锚点，改名必须同步改守卫。");
        }
        return all.get(0);
    }

    /**
     * 截出<b>同名方法的所有重载</b>的方法体，按出现顺序返回。
     *
     * <p><b>为什么需要「所有重载」这个形态：</b>只取第一个会在「新增了重载」时
     * 静默地守着一个方法——而真正走的那条路径是另一个。这个错的表现是
     * 「守卫全绿而主路径无人看守」，与「守卫写错了」不同，它不报错。
     */
    private static List<String> methodBodies(Path file, String name) throws IOException {
        String src = stripComments(file);
        Pattern p = Pattern.compile(
                "(?m)^    (?:public |private |static |final |protected )*[\\w\\.<>,\\[\\]\\s]+\\b"
                        + Pattern.quote(name) + "\\s*\\(");
        Matcher m = p.matcher(src);
        List<String> out = new ArrayList<>();
        while (m.find()) {
            // 【必须排掉调用点】正则的 `[\w\.<>,\[\]\s]+` 会把 `            return ` 也吃进来，
            // 于是 `return build(...)` 被当成一个「方法声明」，随后 indexOf('{')
            // 找到了 lambda 的 `{ }` —— 得到一个空方法体，断言莫名其妙地红。
            // 这条坑的形态值得记：**同一条正则同时匹配「声明」与「调用」时，
            // 报错会指向一个语义完全无关的位置。**
            // 判据用「以 return 开头 / 含 =」而不是「含 .」：后者会误杀掉
            // `private static PackTextWriter.ConfigInput xxx(` 这类限定类型名的声明。
            String head = src.substring(m.start(), m.end()).trim();
            if (head.startsWith("return") || head.contains("=")) {
                continue;
            }
            int open = src.indexOf('{', m.end());
            if (open < 0) {
                throw new AssertionError(name + " 的方法签名后没有方法体");
            }
            int depth = 0;
            for (int i = open; i < src.length(); i++) {
                char c = src.charAt(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        out.add(src.substring(open, i + 1));
                        break;
                    }
                }
            }
        }
        return out;
    }

    /**
     * 剥掉 {@code //}、{@code /* *}{@code /} 与 {@code /** *}{@code /} 注释，但保留换行。
     *
     * <p>保留换行是为了「方法体」的范围仍然可读；不保留会让下面的计数
     * 与截取都失去位置感。字符串字面量里的 {@code //} 会被误伤——
     * 本组守卫扫的两个文件里没有这种写法，故不为此引入一个词法分析器。
     */
    private static String stripComments(Path file) throws IOException {
        String src = Files.readString(file);
        String noBlock = src.replaceAll("(?s)/\\*.*?\\*/", "");
        return noBlock.replaceAll("//[^\\n]*", "");
    }

    private static int count(String needle, String haystack) {
        int n = 0;
        int i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }

}
