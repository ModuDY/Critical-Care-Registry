package com.ccr.web.stats.pack;

import com.ccr.web.cohort.CohortFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
            String body = methodBody(BUILDER_SRC, "build");
            assertTrue(body.contains("requireClean()"),
                    "PackBuilder.build 体内必须查 requireClean()：它是「取数是否干净」这条规则"
                            + "的唯一落点。删掉之后，Table 1 超上限会产出一份 0 行且合法的 CSV，"
                            + "看起来像「这批人没有任何变量」——比报错危险得多。");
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
     */
    static final class EngineSpy implements PackService.Engine {

        boolean touched;
        boolean zipCalled;
        String packId = "pkSAME000000";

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
                                       String exportCode, String computedAt) {
            touched = true;
            return new PackBuilder.Built(List.of(), "packfp", packId, "fpfpfpfp", 0, 0);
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
                    List.of(), Map.of(), 0L, 0L, "", List.of(), null, null, null);
        }
    }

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
        String src = stripComments(file);
        Pattern p = Pattern.compile(
                "(?m)^    (?:public |private |static |final |protected )*[\\w\\.<>,\\[\\]\\s]+\\b"
                        + Pattern.quote(name) + "\\s*\\(");
        Matcher m = p.matcher(src);
        if (!m.find()) {
            throw new AssertionError("在 " + file.getFileName() + " 里找不到方法 " + name
                    + "：本守卫依赖方法名作为定位锚点，改名必须同步改守卫。");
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
                    return src.substring(open, i + 1);
                }
            }
        }
        throw new AssertionError(name + " 的方法体没有配对的右花括号");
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
