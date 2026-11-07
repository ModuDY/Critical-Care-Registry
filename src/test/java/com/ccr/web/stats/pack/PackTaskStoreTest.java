package com.ccr.web.stats.pack;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出包任务的持久化与僵尸回收（T7.2a）。
 *
 * <p><b>这组用例守的是「界面不许显示生成中而实际什么都没在跑」这条硬约束。</b>
 * 它不能靠人工验收兜住：缺陷形态是「任务停在 building、页面转圈、没有报错」，
 * 而所有人都会以为是「包比较大、再等等」。
 *
 * <p>因此这里刻意测三件看起来很枯燥的事：
 * <ol>
 *   <li>启动清理<b>不看心跳</b>——重启后内存线程池一定是空的，
 *       任何残留的活动态行都是死行。若按「心跳超过 N 分钟」去清，
 *       心跳还新的那些行会被漏掉，永远显示「生成中」。</li>
 *   <li>清理<b>不碰</b> ready/failed 行——把已交付的包标成失败，
 *       用户会以为文件坏了而删掉手里的包。</li>
 *   <li>未接上的 <b>workerAlive</b> 必须能说出「服务没起」，而不是让任务停在 queued。</li>
 * </ol>
 *
 * <p><b>为什么用替身而不是连真库：</b>本段（T7.2a）不得新增依赖（pom 里没有 H2），
 * 而连开发库会让用例依赖环境（CI/新装机没有那个实例）。替身按 SQL 文本解释行为，
 * 详见 {@link FakePackDb} 的类注释——它不替 SQL 补谓词，故守卫条件被删会红。
 */
class PackTaskStoreTest {

    // ------------------------------------------------------------------
    // 僵尸回收
    // ------------------------------------------------------------------

    @Test
    @DisplayName("启动清理：queued/checking/building 三行全变 failed，ready 行不受影响")
    void recoverZombiesKillsAllActiveRows() {
        FakePackDb db = new FakePackDb();
        long queued = db.seed("queued", null, "alice");
        long checking = db.seed("checking", null, "bob");
        long building = db.seed("building", null, "carol");
        long ready = db.seed("ready", null, "dave");
        long failed = db.seed("failed", "上次已失败", "erin");

        PackTaskStore store = new PackTaskStore(db.registry(), props());

        int killed = store.recoverZombies();

        assertAll(
                () -> assertEquals(3, killed, "只应回收 3 条活动态行"),
                () -> assertEquals("failed", db.row(queued).str("run_status"),
                        "queued 行必须被回收：重启后线程池是空的，没人会再执行它"),
                () -> assertEquals("failed", db.row(checking).str("run_status"),
                        "checking 行必须被回收：取数已断开，无法续跑"),
                () -> assertEquals("failed", db.row(building).str("run_status"),
                        "building 行必须被回收：已产出的 18 件在内存里，随进程消失"),
                // ready 不动：把已交付的包标成失败，用户会以为文件坏了而删掉手里的包
                () -> assertEquals("ready", db.row(ready).str("run_status"),
                        "ready 行不是僵尸：它是已交付的包，清理它等于撤回交付"),
                // failed 原本就失败：再写一次会把原来的原因覆盖成「进程重启」，
                // 而那条原因才是用户重试时需要看的
                () -> assertEquals("上次已失败", db.row(failed).str("last_error"),
                        "已失败行的原因不得被清理覆盖：那正是用户重试时要看的"));
    }

    @Test
    @DisplayName("被回收的行必须写明原因，且文案要求用户重新生成")
    void recoveredRowsCarryActionableMessage() {
        FakePackDb db = new FakePackDb();
        long building = db.seed("building", null, "alice");

        new PackTaskStore(db.registry(), props()).recoverZombies();

        String why = db.row(building).str("last_error");
        assertAll(
                () -> assertNotNull(why, "必须写 last_error：页面只显示这一列，不显示栈"),
                () -> assertFalse(why.isBlank(), "空原因等于让用户对着一个失败任务猜"),
                // 「请重新生成」是给用户的下一步动作。只写「任务中断」会让用户
                // 以为系统已经自动处理了，于是他就等在那里
                () -> assertTrue(why.contains("重启") || why.contains("中断"),
                        "原因要指向真实机理（进程重启/任务中断），而不是笼统的「出包失败」：" + why),
                () -> assertTrue(why.contains("重新生成"),
                        "必须给出下一步动作：用户需要知道该点「重新生成」而不是等：" + why));
    }

    @Test
    @DisplayName("启动清理不按心跳判断——心跳很新的活动态行同样是死行")
    void recoveryIgnoresHeartbeatFreshness() {
        // 这条是「按时间窗清理」的反证：若判据写成「心跳超过 N 分钟」，
        // 重启后刚写过心跳的那一行会被放过，它永远显示「生成中」，
        // 而对应的线程根本不存在。这正是硬约束要消灭的形态。
        FakePackDb db = new FakePackDb();
        long building = db.seed("building", null, "alice");
        db.row(building).f.put("heartbeat_time",
                java.sql.Timestamp.from(Instant.now().plusSeconds(3600)));

        int killed = new PackTaskStore(db.registry(), props()).recoverZombies();

        assertAll(
                () -> assertEquals(1, killed, "心跳是未来的也应被回收：重启后一定是死行"),
                () -> assertEquals("failed", db.row(building).str("run_status")));
    }

    @Test
    @DisplayName("干净退出时回收条数为 0，且不写任何原因")
    void cleanShutdownRecoversNothing() {
        FakePackDb db = new FakePackDb();
        long ready = db.seed("ready", null, "alice");

        int killed = new PackTaskStore(db.registry(), props()).recoverZombies();

        assertAll(
                () -> assertEquals(0, killed),
                () -> assertNull(db.row(ready).str("last_error"), "ready 行不该被写原因"));
    }

    @Test
    @DisplayName("清理语句必须带 run_status IN (活动态) 守卫——删掉它会连已交付的包一起清")
    void killStatementCarriesStatusGuard() {
        // 断言 SQL 文本而不是行为：上述行为用例在「替身自己实现只改活动态」时
        // 也会通过，从而掩盖「SQL 里的守卫被删」。这是本项目既有纪律
        // （JdbcEtlTaskStoreTest 同样按 SQL 常量断言）的延续。
        assertAll(
                () -> assertTrue(PackTaskStore.SQL_KILL_ZOMBIE.contains("run_status IN ("),
                        "清理语句必须限定活动态，否则 ready/failed 会被一起改写"),
                () -> assertTrue(PackTaskStore.SQL_KILL_ZOMBIE.contains("del_flag = '0'"),
                        "不得清已软删的行"),
                () -> assertTrue(PackTaskStore.SQL_ZOMBIE_IDS.contains("run_status IN ("),
                        "查询侧与更新侧必须判同一组状态，否则会选出改不动的行"),
                // 「不看时间」是这条设计的核心决定，写进断言防回归
                () -> assertFalse(PackTaskStore.SQL_ZOMBIE_IDS.toLowerCase().contains("heartbeat"),
                        "清理判据不得看心跳：重启后心跳新旧与「线程还在不在」无关"));
    }

    // ------------------------------------------------------------------
    // 状态机
    // ------------------------------------------------------------------

    @Test
    @DisplayName("领取是 CAS：第二次领取影响 0 行（同一任务不能被推进两次）")
    void claimIsCompareAndSet() {
        FakePackDb db = new FakePackDb();
        long id = db.seed("queued", null, "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        boolean first = store.claim(id);
        boolean second = store.claim(id);

        assertAll(
                () -> assertTrue(first, "第一次领取必须成功"),
                () -> assertFalse(second, "第二次领取必须失败：已是 checking，不存在「再抢一次」"),
                () -> assertEquals("checking", db.row(id).str("run_status")));
    }

    @Test
    @DisplayName("claim 的 WHERE 必须含 run_status='queued' 与 del_flag='0'")
    void claimStatementCarriesGuards() {
        assertAll(
                () -> assertTrue(PackTaskStore.SQL_CLAIM.contains("run_status = 'queued'"),
                        "缺这条件会让 building/ready 的任务被重新领取并再跑一次"),
                () -> assertTrue(PackTaskStore.SQL_CLAIM.contains("del_flag = '0'"),
                        "不得推进已软删的任务"));
    }

    @Test
    @DisplayName("全流程推进：queued → checking → building → ready，终态字段齐备")
    void happyPathAdvancesThroughStates() {
        FakePackDb db = new FakePackDb();
        long id = db.seed("queued", null, "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        store.claim(id);
        store.markBuilding(id, 24);
        store.progress(id, 18, 24);

        // 走一半时的可观测状态：界面要能显示「已生成 18 / 24」
        assertEquals(18, db.row(id).i("done_count"), "进度必须落库，界面据此显示 18/24");
        assertEquals(24, db.row(id).i("total_count"), "预期总数由调用方传入，不在本类复制");

        store.markReady(id, "pk0123456789ab", "f".repeat(64),
                "runtime/packs/pk0123456789ab_1.zip", 24, 1234567L);

        PackTaskStore.PackTaskRow row = store.find(id).orElseThrow();
        assertAll(
                () -> assertEquals(PackStatus.READY, row.status()),
                () -> assertTrue(row.downloadable(), "ready 且有路径才可下载"),
                () -> assertEquals(24, row.doneCount(), "ready 时进度必须补满，否则界面会显示 18/24 却不可下载"),
                () -> assertEquals(24, row.fileCount()),
                () -> assertEquals(1234567L, row.fileSize()),
                () -> assertEquals("pk0123456789ab", row.packId()),
                () -> assertNull(row.lastError(), "成功任务不得残留旧的失败原因"),
                () -> assertFalse(row.staleAt(Instant.now(), 60), "终态没有失联概念"));
    }

    @Test
    @DisplayName("markReady 的 WHERE 只允许从 building 前进——否则失败任务会被「救活」")
    void markReadyRequiresBuilding() {
        FakePackDb db = new FakePackDb();
        long failed = db.seed("failed", "渲染失败", "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        store.markReady(failed, "pkX", "f".repeat(64), "runtime/packs/x.zip", 24, 100L);

        assertAll(
                () -> assertEquals("failed", db.row(failed).str("run_status"),
                        "已失败的任务不得被后续写回改成 ready：它的 ZIP 未必存在，用户下载会拿到 410"),
                () -> assertEquals("渲染失败", db.row(failed).str("last_error")));
    }

    @Test
    @DisplayName("markFailed 必须能从三个活动态各自落到 failed")
    void markFailedAcceptsAllActiveStates() {
        // 失败可能发生在三处：提交前参数校验（queued）、一致性校验 FAIL（checking）、
        // 渲染/落盘失败（building）。若 WHERE 写死单一前置状态，另两处的更新会变成
        // 0 行，任务卡在原地而界面继续显示「生成中」。
        FakePackDb db = new FakePackDb();
        long a = db.seed("queued", null, "alice");
        long b = db.seed("checking", null, "bob");
        long c = db.seed("building", null, "carol");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        store.markFailed(a, "接收方未填");
        store.markFailed(b, "跨组分母不等");
        store.markFailed(c, "渲染 figures/los.png 失败");

        assertAll(
                () -> assertEquals("failed", db.row(a).str("run_status")),
                () -> assertEquals("failed", db.row(b).str("run_status")),
                () -> assertEquals("failed", db.row(c).str("run_status")),
                () -> assertTrue(db.row(b).str("last_error").contains("分母"),
                        "原因要保留业务语义，页面直接显示这一句"));
    }

    @Test
    @DisplayName("超长失败原因必须截断——否则 UPDATE 失败，任务永远卡在 building")
    void lastErrorIsTruncated() {
        FakePackDb db = new FakePackDb();
        long id = db.seed("building", null, "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        String huge = "异常".repeat(5000);
        store.markFailed(id, huge);

        String stored = db.row(id).str("last_error");
        assertAll(
                () -> assertEquals("failed", db.row(id).str("run_status"),
                        "超长原因若不截断，UPDATE 会失败，任务就卡在原状态"),
                () -> assertEquals(PackTaskStore.LAST_ERROR_MAX, stored.length(),
                        "必须截到列宽 " + PackTaskStore.LAST_ERROR_MAX));
    }

    // ------------------------------------------------------------------
    // 心跳 / stale
    // ------------------------------------------------------------------

    @Test
    @DisplayName("心跳超阈值即 stale：界面必须能说出「生成中（已失联）」")
    void staleAfterHeartbeatTimeout() {
        PackTaskStore.PackTaskRow fresh = row(PackStatus.BUILDING,
                Instant.parse("2026-11-07T08:00:50Z"));
        PackTaskStore.PackTaskRow stale = row(PackStatus.BUILDING,
                Instant.parse("2026-11-07T07:00:00Z"));

        Instant now = Instant.parse("2026-11-07T08:01:01Z");

        assertAll(
                // 11 秒前的心跳不该被判失联：正常出包里单件产物最长约 1 秒，
                // 阈值若贴得太近，界面上会出现大量假的「已失联」，用户就不再相信这个标记
                () -> assertFalse(fresh.staleAt(now, 60), "11 秒前的心跳不该被判失联"),
                () -> assertTrue(stale.staleAt(now, 60), "1 小时前的心跳必须判失联"));
    }

    @Test
    @DisplayName("活动态但心跳为 NULL 判 stale——保守方向，不许声称在跑")
    void nullHeartbeatIsStale() {
        PackTaskStore.PackTaskRow never = row(PackStatus.CHECKING, null);
        assertTrue(never.staleAt(Instant.now(), 60),
                "从未写过心跳的活动态行说明它没被真正推进过，按「不在跑」处理");
    }

    @Test
    @DisplayName("终态永不失联：failed 已明确失败、ready 已交付")
    void terminalStatesNeverStale() {
        Instant now = Instant.parse("2026-11-07T09:00:00Z");
        assertAll(
                () -> assertFalse(row(PackStatus.READY, null).staleAt(now, 60)),
                () -> assertFalse(row(PackStatus.FAILED, null).staleAt(now, 60)));
    }

    // ------------------------------------------------------------------
    // 列表与账号过滤
    // ------------------------------------------------------------------

    @Test
    @DisplayName("scope=mine 只返回自己的任务；scope=all 需管理员")
    void listRespectsScope() {
        FakePackDb db = new FakePackDb();
        db.seed("ready", null, "alice");
        db.seed("failed", "渲染失败", "alice");
        db.seed("ready", null, "bob");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        List<PackTaskStore.PackTaskRow> mine = store.list("mine", "alice", false);
        List<PackTaskStore.PackTaskRow> all = store.list("all", "alice", true);

        assertAll(
                () -> assertEquals(2, mine.size(), "研究者只看自己的出包记录（含接收方与用途）"),
                () -> assertTrue(mine.stream().allMatch(r -> "alice".equals(r.exportBy()))),
                () -> assertEquals(3, all.size(), "管理员可看全部"));
    }

    @Test
    @DisplayName("非管理员请求 scope=all 必须报错，不得静默降级")
    void nonAdminCannotListAll() {
        // 静默降级会让调用方以为「看的是全部」，从而在界面上给出错误的范围声明——
        // 那种错误不会被任何人发现，因为列表本身看起来完全正常
        PackTaskStore store = new PackTaskStore(new FakePackDb().registry(), props());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> store.list("all", "alice", false));
        assertTrue(e.getMessage().contains("管理员"), e.getMessage());
    }

    @Test
    @DisplayName("scope=mine 缺账号时报错——空账号会匹配到所有 export_by 为空的行")
    void mineRequiresUser() {
        PackTaskStore store = new PackTaskStore(new FakePackDb().registry(), props());
        assertThrows(IllegalArgumentException.class, () -> store.list("mine", "  ", false));
    }

    @Test
    @DisplayName("列表按创建时间倒序，取最近 50 条")
    void listIsRecentFirst() {
        FakePackDb db = new FakePackDb();
        long older = db.seed("ready", null, "alice");
        db.row(older).f.put("create_time",
                java.sql.Timestamp.from(Instant.parse("2026-11-01T00:00:00Z")));
        long newer = db.seed("ready", null, "alice");
        db.row(newer).f.put("create_time",
                java.sql.Timestamp.from(Instant.parse("2026-11-07T00:00:00Z")));

        List<PackTaskStore.PackTaskRow> rows =
                new PackTaskStore(db.registry(), props()).list("mine", "alice", false);

        assertEquals(newer, rows.get(0).taskId(), "最近一次出包必须排在最前，用户找的就是它");
    }

    // ------------------------------------------------------------------
    // create / 必填
    // ------------------------------------------------------------------

    @Test
    @DisplayName("登记任务：初值由代码写入（0 / 传入总数），且必须落库能读回")
    void createPersistsTask() {
        FakePackDb db = new FakePackDb();
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        long id = store.create(spec("合作单位", "论文附材料"), "PK20261107080000000001", 24);

        PackTaskStore.PackTaskRow row = store.find(id).orElseThrow();
        assertAll(
                () -> assertEquals(PackStatus.QUEUED, row.status()),
                () -> assertEquals(0, row.doneCount()),
                () -> assertEquals(24, row.totalCount(),
                        "初值必须是传入的总数：列表页要立刻能显示「已生成 0 / 24」"),
                () -> assertEquals("PK20261107080000000001", row.exportCode()),
                () -> assertEquals("DS-20261107-001", row.datasetCode(),
                        "任务表存裸编码，不带 pack: 前缀"),
                () -> assertEquals("deceased", row.groupKey(),
                        "空分组键回落 deceased（PRD 已决事项 4：与页面默认一致）"),
                () -> assertEquals("alice", row.exportBy()),
                () -> assertFalse(row.downloadable(), "queued 不可下载"));
    }

    @Test
    @DisplayName("接收方/用途为空时拒绝登记——它们是外发审计的唯一依据")
    void createRequiresRecipientAndPurpose() {
        PackTaskStore store = new PackTaskStore(new FakePackDb().registry(), props());

        assertAll(
                () -> assertThrows(IllegalArgumentException.class,
                        () -> store.create(spec("  ", "用途"), "PK1", 24)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> store.create(spec("接收方", ""), "PK1", 24)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> store.create(new PackSpec(" ", "{}",
                                com.ccr.web.cohort.CohortFilter.empty(), "deceased",
                                "接收方", "用途", null, "alice", "ip"), "PK1", 24),
                        "空 datasetCode 在建 PackSpec 时就被拒，不会走到写库"),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> store.create(spec("接收方", "用途"), "PK1", 0),
                        "totalFiles 为 0 会让进度条永远显示 0/0"));
    }

    // ------------------------------------------------------------------
    // SQL 常量约束（与既有 JdbcEtlTaskStoreTest 同一纪律）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SQL 常量不得写死 schema 名，必须走 {schema} 占位符")
    void sqlTemplatesCarryNoSchemaName() {
        String[] templates = {
                PackTaskStore.SQL_CREATE, PackTaskStore.SQL_ID_BY_EXPORT_CODE,
                PackTaskStore.SQL_CLAIM, PackTaskStore.SQL_MARK_BUILDING,
                PackTaskStore.SQL_PROGRESS, PackTaskStore.SQL_MARK_READY,
                PackTaskStore.SQL_MARK_FAILED, PackTaskStore.SQL_ZOMBIE_IDS,
                PackTaskStore.SQL_KILL_ZOMBIE, PackTaskStore.SQL_FIND,
                PackTaskStore.SQL_LIST_ALL, PackTaskStore.SQL_LIST_MINE,
        };
        for (String sql : templates) {
            assertAll(
                    () -> assertFalse(sql.contains("zing_ccr_db_prod"),
                            "SQL 常量写死 schema 名，换院改名后所有出包操作会以「表不存在」失败：" + sql),
                    () -> assertTrue(sql.contains("{schema}"),
                            "SQL 常量应带 {schema} 占位符，由构造时按配置填入：" + sql));
        }
    }

    @Test
    @DisplayName("列表 SQL 不得写死 LIMIT——DM8 侧必须走 ROWNUM")
    void listSqlHasNoHardcodedLimit() {
        assertAll(
                () -> assertFalse(PackTaskStore.SQL_LIST_ALL.toUpperCase().contains("LIMIT"),
                        "LIMIT 是 MySQL 专有语法，DM8 上会语法错误"),
                () -> assertFalse(PackTaskStore.SQL_LIST_MINE.toUpperCase().contains("LIMIT")));
    }

    @Test
    @DisplayName("{schema} 占位符按配置替换，换一家医院的 schema 名也能用")
    void bindUsesConfiguredSchema() {
        String bound = PackTaskStore.bind("ccr_res_x", PackTaskStore.SQL_FIND);
        assertAll(
                () -> assertTrue(bound.contains("FROM ccr_res_x.research_pack_task"), bound),
                () -> assertFalse(bound.contains("{schema}"), "占位符必须被完全替换掉：" + bound));
    }

    @Test
    @DisplayName("判定失联的阈值只有一处定义——两处各写一个字面量迟早漂移")
    void staleThresholdIsSingleSourced() {
        assertEquals(60, PackTaskStore.HEARTBEAT_STALE_SECONDS,
                "60 秒：正常出包 40 秒，单件最长约 1 秒，取 60 秒不会因某件慢一点就误报");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 只填 schema，不填 url：本组用例全程不建池（替身覆盖 getResearch） */
    private static com.ccr.config.DataSourceProperties props() {
        com.ccr.config.DataSourceProperties p = new com.ccr.config.DataSourceProperties();
        p.getResearch().getSchemas().setResearch("zing_ccr_db_prod");
        return p;
    }

    /** 一份最小可用输入：只在本组用例里用，故意不带条件（空条件等于不筛选） */
    private static PackSpec spec(String recipient, String purpose) {
        // 来源 IP 用文档保留段（RFC 5737 的 192.0.2.0/24）。不用内网段是刻意的：
        // tools/scan-secrets.js 会把任何内网 IP 判为阻断，而它拦得对——
        // 真实 IP 一旦进了测试代码就会随仓库扩散。取一个「明确不可路由」的值，
        // 既满足断言需要，又让涉密扫描保持干净。
        return new PackSpec("DS-20261107-001", "{}",
                com.ccr.web.cohort.CohortFilter.empty(), null,
                recipient, purpose, null, "alice", "192.0.2.10");
    }

    private static PackTaskStore.PackTaskRow row(PackStatus status, Instant heartbeat) {
        return new PackTaskStore.PackTaskRow(1L, "DS-TEST-001", "{}", "deceased",
                null, "PK1", null, "接收方", "用途", status, 18, 24, 0, 0L, null,
                heartbeat, null, "alice", "ip", Instant.parse("2026-11-07T07:00:00Z"));
    }
}
