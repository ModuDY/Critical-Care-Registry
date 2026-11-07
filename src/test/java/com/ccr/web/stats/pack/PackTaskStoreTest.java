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

    @Test
    @DisplayName("SELECT 与 UPDATE 的活动态集合必须逐字同源——单独删任一处行为断言抓不住")
    void zombieSelectAndUpdateShareSameStatusSet() {
        // 【为什么需要这条「逐字相同」的断言，而不是两条 contains】
        // 落地形态是「SELECT 出 id + 逐主键 CAS」，不是批量 UPDATE。于是：
        //   删 SQL_KILL_ZOMBIE 的 IN(...) → 行为仍绿（SELECT 已滤掉 ready 行，
        //                                   只有活动态行进循环，守卫有没有都不影响结果）
        //   删 SQL_ZOMBIE_IDS 的 IN(...)  → 行为仍绿（多选出的 ready/failed 行
        //                                   到 UPDATE 时被它自己的守卫挡住，0 行）
        // 也就是说两条清理行为用例只能抓住「两处同时丢掉」。
        // 这条断言换成守真正的不变量：**SELECT 侧与 UPDATE 侧的活动态集合必须同源**。
        // 同源失守的后果是「选出改不动的行」（日志里报「回收 N 条」而实际只改了 M 条），
        // 或「该判死的没被选中」（那一行永远显示「生成中」）。
        String fromSelect = inClauseOf(PackTaskStore.SQL_ZOMBIE_IDS);
        String fromUpdate = inClauseOf(PackTaskStore.SQL_KILL_ZOMBIE);

        assertAll(
                () -> assertFalse(fromSelect.isEmpty(), "SQL_ZOMBIE_IDS 里找不到 IN (...) 内容"),
                () -> assertFalse(fromUpdate.isEmpty(), "SQL_KILL_ZOMBIE 里找不到 IN (...) 内容"),
                () -> assertEquals(fromSelect, fromUpdate,
                        "两条语句的活动态集合必须逐字相同：不同源会让「选出改不动的行」或"
                                + "「该判死的没被选中」，而这两种失效都不产生报错"),
                // 顺带钉住它与枚举同源（ACTIVE_STATUSES 由 PackStatus.activeCodesSql() 派生）
                () -> assertEquals(PackStatus.activeCodesSql(), fromSelect,
                        "清理用的活动态集合必须由枚举派生，不能在 SQL 里手写一份"));
    }

    @Test
    @DisplayName("markBuilding 只允许从 checking 前进——queued → building 跳步必须是红的")
    void markBuildingRequiresChecking() {
        // 现无任何断言守这条：把 `run_status = 'checking'` 改成 `IN (活动态)` 后，
        // 一个从未 claim 过的 queued 行会被直接推进到 building，
        // 于是「取数校验」整段被跳过而界面显示「正在生成 24 件」——
        // 用户永远拿不到一致性校验的结论，而包照出。
        FakePackDb db = new FakePackDb();
        long queued = db.seed("queued", null, "alice");
        long building = db.seed("building", null, "bob");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        assertAll(
                // 【判据是「取出来的值恰为 checking」，不是「含 checking 字样」】
                // 前者能抓住把它改成 IN (活动态) 的改动（那时正则根本取不到 `= 'x'`），
                // 也能抓住改成 `= 'queued'` 或 `= 'building'` 的改动；
                // 后者（contains）对这三种改动全绿 —— 因为 `IN ('queued', 'checking', ...)`
                // 里同样含 "checking" 字样。
                () -> assertEquals("checking", statusGuardOf(PackTaskStore.SQL_MARK_BUILDING),
                        "前置状态守卫必须恰为 checking：写成 IN (活动态) 会让 queued → building"
                                + " 跳步，而跳步的症状是「claim 的 CAS 白写了」——"
                                + "claim 明明拦住了重复领取，building 却能绕过它"),
                () -> assertTrue(PackTaskStore.SQL_MARK_BUILDING.contains("del_flag = '0'"),
                        "不得推进已软删的任务"),
                // 行为侧：两种不该被推进的行都必须中止
                () -> assertThrows(PackBuildException.class, () -> store.markBuilding(queued, 24),
                        "queued 行不得直接进 building：那等于跳过一致性校验"),
                () -> assertThrows(PackBuildException.class, () -> store.markBuilding(building, 24),
                        "已处于 building 的行再推进一次说明状态机被打断，必须中止"),
                () -> assertEquals("queued", db.row(queued).str("run_status")),
                () -> assertEquals("building", db.row(building).str("run_status")));
    }

    // ------------------------------------------------------------------
    // 软删（del_flag = '0'）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("已软删的行不参与任何状态转移与列表——六条语句各自的守卫都要真的写出来")
    void softDeletedRowsAreInert() {
        // 【原先这条路径零覆盖】seed() 只造 del_flag='0' 的行，全套用例没有一行
        // del_flag='1'，于是从 MARK_BUILDING / PROGRESS / MARK_READY / MARK_FAILED /
        // CHANGE / FIND / LIST_* 任一条删掉 `AND del_flag = '0'` → 一条断言都不红。
        // 软删守卫失守的后果不是「多改一行」，而是**已作废的任务被重新推进并再次外发**：
        // 审计里出现两条 export_code 不同、接收方相同的外发记录，而运维已按软删处理过。
        FakePackDb db = new FakePackDb();
        long dead = db.seedDead("checking", "alice");
        long deadBuilding = db.seedDead("building", "alice");
        long deadQueued = db.seedDead("queued", "alice");
        long deadReady = db.seedDead("ready", "alice");
        // 软删的**活动态**行也要有：markFailed 只在活动态上写，用 ready 行测不出它的软删守卫
        long deadChecking = db.seedDead("checking", "bob");
        db.row(deadReady).f.put("zip_path", "runtime/packs/dead.zip");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        assertAll(
                // 读：find 与两个列表都不得看到软删行
                () -> assertTrue(store.find(dead).isEmpty(), "按 id 读不得返回已软删的行"),
                () -> assertTrue(store.list("mine", "alice", false).isEmpty(),
                        "列表不得含已软删的行（含接收方与用途）"),
                () -> assertTrue(store.list("all", "alice", true).isEmpty(),
                        "管理员列表同样不得含软删行"),
                // claim：软删的 queued 行不得被领取
                () -> assertFalse(store.claim(deadQueued), "已软删的 queued 行不得被领取"),
                () -> assertEquals(0, store.recoverZombies(),
                        "清理只选 del_flag='0' 的活动态行，软删行不该进候选集"),
                () -> assertEquals("queued", db.row(deadQueued).str("run_status"),
                        "已软删的 queued 行不得被清理改动（它本就不该出现在任何集合里）"),
                // 推进：全部必须中止，且不得写库
                () -> assertThrows(PackBuildException.class, () -> store.markBuilding(dead, 24)),
                () -> assertThrows(PackBuildException.class, () -> store.progress(deadBuilding, 5)),
                () -> assertThrows(PackBuildException.class, () -> store.heartbeat(deadBuilding)),
                () -> assertThrows(PackBuildException.class, () -> store.markReady(
                        deadBuilding, "pkX", "f".repeat(64), "runtime/packs/deadbuilding.zip", 24, 1L),
                        "已软删的 building 行不得被置 ready —— 那等于让作废的一行重新对外提供下载"),
                // markFailed 是唯一「0 行可接受」的终态写法（它只在活动态上写，
                // 0 行意味着已终态/已软删 —— 此时写原因反而是错的方向），
                // 但软删行确实不得被它改到：作废的任务不该被一条迟到的错误改写原因，
                // 那会让运维以为这条已作废的记录还在被推进
                () -> {
                    store.markFailed(deadChecking, "迟到的 IO 异常");
                    assertEquals("checking", db.row(deadChecking).str("run_status"),
                            "已软删的活动态行不得被 markFailed 改写");
                    assertNull(db.row(deadChecking).str("last_error"));
                },
                () -> {
                    store.markFailed(deadReady, "迟到的异常");
                    assertEquals("ready", db.row(deadReady).str("run_status"));
                    assertNull(db.row(deadReady).str("last_error"));
                },
                () -> assertEquals("checking", db.row(dead).str("run_status")),
                () -> assertEquals("building", db.row(deadBuilding).str("run_status")),
                () -> assertEquals(0, db.row(deadBuilding).i("done_count")),
                () -> assertEquals(0, db.row(deadBuilding).i("file_count")));
    }

    // ------------------------------------------------------------------
    // 主键回填的主路径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create() 走 getGeneratedKeys 主路径——不靠 export_code 反查兜底")
    void createUsesGeneratedKeys() {
        // 【原先这条主路径零覆盖】假库只在 executeQuery 分支赋值 generated[0]，
        // 而 INSERT 走 executeUpdate → 从不产生 key → generatedKey() 恒 null
        // → 每条用例都在走 idByExportCode 兜底。
        // 真库上真正会走的主路径一次都没被执行过：改 INSERT 列清单、换驱动、
        // 或某些连接参数下 getGeneratedKeys 行为变化，都不会有任何断言提醒。
        // 本用例的判据是「没有执行过反查语句」，而不是「id 有值」——
        // 后者在兜底路径下同样成立，于是它抓不住主路径坏掉。
        FakePackDb db = new FakePackDb();
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        long id = store.create(spec("合作单位", "论文附材料"), "PK20261107080000000001", 24);

        assertAll(
                () -> assertTrue(id > 0, "必须拿到主键，否则任务无法被 submit"),
                () -> assertEquals(1, db.rows.size(), "应只登记一行"),
                () -> assertFalse(db.executed.stream().anyMatch(s -> s.contains("MAX(id)")),
                        "走了 export_code 反查兜底：说明 getGeneratedKeys 没拿到键，"
                                + "而真库主路径（自增键直接回填）因此从未被验证"),
                () -> assertEquals("PK20261107080000000001", db.row(id).str("export_code")));
    }

    // ------------------------------------------------------------------
    // 列宽（假库结构性看不见的那类缺陷）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("last_error 的截断量纲必须与 DDL 列宽的字节口径对齐——DM 侧只装 666 汉字")
    void lastErrorWidthFitsChineseText() throws Exception {
        // 【假库在物理上不可能发现这条】它不模拟 VARCHAR 长度：写 5000 汉字永远「成功」。
        // 而 B 院 DM8 实例 LENGTH_IN_CHAR=0（按字节计），last_error VARCHAR(2000)
        // 只装 666 汉字；应用侧 truncate() 按**字符数**截 2000 —— 防护函数与被防的
        // 东西不在同一量纲。真实后果：markFailed 的 UPDATE 抛 SQLException，
        // 那一行永远卡在 building，界面「已生成 18 / 24」而实际什么都没在跑，
        // 且只在 B 院、只在该原因超 666 汉字时出现。
        // 故这里只能靠解析 DDL 去守，并在两版之间做一致性比对。
        String mysql = readSql("mysql");
        String dm = readSql("dm");

        int mysqlWidth = columnWidth(mysql, "last_error");
        int dmWidth = columnWidth(dm, "last_error");

        assertAll(
                () -> assertTrue(mysqlWidth > 0 && dmWidth > 0,
                        "两版 022 都必须有 last_error 列（mysql=" + mysqlWidth + ", dm=" + dmWidth + "）"),
                () -> assertTrue(mysqlWidth >= PackTaskStore.LAST_ERROR_MAX,
                        "MySQL 侧按字符计，列宽必须 ≥ 截断上限 " + PackTaskStore.LAST_ERROR_MAX
                                + "，否则截断后的值仍然超宽（mysql=" + mysqlWidth + "）"),
                // 一汉字 3 字节：DM 列宽必须能装下「按字符数截到上限」的最坏情况（全中文）
                () -> assertTrue(dmWidth >= PackTaskStore.LAST_ERROR_MAX * 3,
                        "DM 侧按字节计，必须容得下 " + PackTaskStore.LAST_ERROR_MAX
                                + " 个汉字（= " + (PackTaskStore.LAST_ERROR_MAX * 3)
                                + " 字节），否则全中文的失败原因会让 markFailed 的 UPDATE 抛错、"
                                + "任务永远卡在 building（dm=" + dmWidth + "）"),
                // 022 的中文列共四个，逐列验（任何一列退回等值都会让 B 院装不下）
                () -> assertTrue(columnWidth(dm, "recipient") >= columnWidth(mysql, "recipient") * 3),
                () -> assertTrue(columnWidth(dm, "purpose") >= columnWidth(mysql, "purpose") * 3),
                () -> assertTrue(columnWidth(dm, "pack_note") >= columnWidth(mysql, "pack_note") * 3));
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
        // progress 只写「已产出多少」：预期总数由 markBuilding 定一次、之后不变
        // （SQL_PROGRESS 里刻意不写 total_count，见该常量的注释）
        store.progress(id, 18);

        // 走一半时的可观测状态：界面要能显示「已生成 18 / 24」
        assertEquals(18, db.row(id).i("done_count"), "进度必须落库，界面据此显示 18/24");
        // 24 是 markBuilding 写进去的那一次，progress 没有把它改小/改大
        assertEquals(24, db.row(id).i("total_count"),
                "预期总数只有一个写入点（markBuilding）；progress 若也写它，"
                        + "一个传 22 的调用方就能把它静默改小，而 markReady 的"
                        + " done_count = total_count 会跟着一起变小");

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
    @DisplayName("total_count 只能有一个写入点：全套 SQL 里只有 markBuilding 写它")
    void totalCountHasSingleWritePoint() {
        // 【这条守的是 B-2】
        // 让 progress 也写 total_count 会带来第二个写入点，而两个写入点的失效方式不同：
        //   markBuilding 漏传 → 界面 0/0（一眼可见）
        //   progress 漏传/传错 → 界面 18/0，而 18 看起来是正常的
        // 更糟的是它掩盖漂移：常量从 24 改成 22，而 progress 的调用方还传 24，
        // 本条就会把 24 一直刷回去 —— markReady 的 done_count = total_count 用的是
        // 被刷过的 24 ⇒ 校验按 22 数缺件、界面按 24 显示，两边都对不上却都不报错。
        //
        // 判据是「写 total_count 的 SQL 恰好一条」，而不是「progress 不含 total_count」：
        // 后者对「把写入塞进另一条新语句」不敏感，而那种改动同样会造出第二个写入点。
        String[] writeStatements = {
                PackTaskStore.SQL_CREATE, PackTaskStore.SQL_CLAIM,
                PackTaskStore.SQL_MARK_BUILDING, PackTaskStore.SQL_PROGRESS,
                PackTaskStore.SQL_MARK_READY, PackTaskStore.SQL_HEARTBEAT,
                PackTaskStore.SQL_MARK_FAILED, PackTaskStore.SQL_KILL_ZOMBIE,
        };
        int writers = 0;
        for (String sql : writeStatements) {
            if (sql.contains("total_count = ?")) {
                writers++;
            }
        }
        // lambda 捕获要求 effectively final：赋值一次给 final 局部量，
        // 否则整条 assertAll 编译不过（而这个错误会让人以为是断言写错了）
        final int writerCount = writers;

        assertAll(
                () -> assertEquals(1, writerCount,
                        "写 total_count 的语句必须恰好一条（markBuilding）。实际 " + writerCount + " 条"),
                () -> assertTrue(PackTaskStore.SQL_MARK_BUILDING.contains("total_count = ?"),
                        "markBuilding 必须写 total_count：它是这个数字唯一的权威写入点"),
                () -> assertFalse(PackTaskStore.SQL_PROGRESS.contains("total_count"),
                        "progress 不得写 total_count（连读都不要）：它没有理由碰这个列"),
                // SQL_MARK_READY 的 `done_count = total_count` 是「读 total_count 赋值给
                // done_count」，不是写 total_count —— 它必须保留，否则 ready 时进度补不满
                () -> assertTrue(PackTaskStore.SQL_MARK_READY.contains("done_count = total_count"),
                        "markReady 必须把 done_count 补满到 total_count，否则界面显示 18/24 却可下载"));
    }

    @Test
    @DisplayName("markReady 的 WHERE 只允许从 building 前进——否则失败任务会被「救活」")
    void markReadyRequiresBuilding() {
        FakePackDb db = new FakePackDb();
        long failed = db.seed("failed", "渲染失败", "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        // 0 行不再是「安全方向」的一行 warn：它必须中止并说明原因。
        // 原实现只 log.warn，索性留下了一行注释「属于安全方向」——这句话对
        // 「任务不会被误标成成功」成立，对「磁盘上多了一个没人认领的 ZIP」不成立
        PackBuildException e = assertThrows(PackBuildException.class,
                () -> store.markReady(failed, "pkX", "f".repeat(64), "runtime/packs/x.zip", 24, 100L));

        assertAll(
                () -> assertEquals("failed", db.row(failed).str("run_status"),
                        "已失败的任务不得被后续写回改成 ready：它的 ZIP 未必存在，用户下载会拿到 410"),
                () -> assertEquals("渲染失败", db.row(failed).str("last_error")),
                () -> assertTrue(e.getMessage().contains("被判死"),
                        "原因要指出「任务已不归本进程推进」而不是笼统的「更新失败」：" + e.getMessage()));
    }

    @Test
    @DisplayName("markBuilding 影响 0 行必须中止——否则会产出「出了包但对外宣称没出」")
    void markBuildingZeroRowsAborts() {
        // 【这条守的是本表最贵的一次事故形态】
        // 行被判死（启动清理标 failed）→ markBuilding 静默 0 行 → 继续构建 24 件
        // → ZIP 落盘 → 审计行写进 research_export（记成一次真实外发）
        // → markReady 静默 0 行 → 任务行显示 failed「进程重启，任务中断」。
        // 结果是「磁盘上一个包、审计表一次外发、界面上一个失败任务」，
        // 而审计一旦写下撤不回来 —— 比残包更难处置。
        FakePackDb db = new FakePackDb();
        long dead = db.seed("failed", "进程重启，任务中断", "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        PackBuildException e = assertThrows(PackBuildException.class,
                () -> store.markBuilding(dead, 24));

        assertAll(
                () -> assertEquals("failed", db.row(dead).str("run_status"), "不得被改成 building"),
                () -> assertEquals(0, db.row(dead).i("done_count")),
                () -> assertTrue(e.getMessage().contains("任务 " + dead) && e.getMessage().contains("中止"),
                        "异常文案要能定位到具体任务并说明已中止：" + e.getMessage()));
    }

    @Test
    @DisplayName("progress 影响 0 行必须中止——进度写不进去说明这一行已不归本进程推进")
    void progressZeroRowsAborts() {
        FakePackDb db = new FakePackDb();
        long dead = db.seed("failed", "已被清理", "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        assertAll(
                () -> assertThrows(PackBuildException.class, () -> store.progress(dead, 18)),
                () -> assertEquals(0, db.row(dead).i("done_count"), "失败的推进不得写入任何进度"));
    }

    @Test
    @DisplayName("markReady 影响 0 行必须删掉已落盘的 ZIP——否则磁盘上留一个没人认领的包")
    void markReadyZeroRowsDeletesZip() throws Exception {
        // 「不给下载按钮」只解决了界面，没解决磁盘：runtime/packs/ 下的文件
        // 会被运维手工清理/拷贝，一个库里没有对应 ready 行的 ZIP
        // 会被当作正式产出取走，而审计表里查不到它。
        FakePackDb db = new FakePackDb();
        long dead = db.seed("failed", "已被清理", "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        java.nio.file.Path zip = java.nio.file.Files.createTempFile("pack-test-", ".zip");
        java.nio.file.Files.writeString(zip, "PK\u0003\u0004 假的 ZIP 字节");
        assertTrue(java.nio.file.Files.exists(zip), "构造失败：ZIP 必须真的存在，否则这条用例测的是空");

        assertThrows(PackBuildException.class, () -> store.markReady(
                dead, "pkX", "f".repeat(64), zip.toString(), 24, 100L));

        assertAll(
                () -> assertFalse(java.nio.file.Files.exists(zip),
                        "被判死的任务留下的 ZIP 必须删掉：它会被当成正式产出取走，而审计里没有它"),
                () -> assertEquals("failed", db.row(dead).str("run_status")));
    }

    @Test
    @DisplayName("心跳刷新：checking 阶段也要能写心跳——那一段一件文件都不产出")
    void heartbeatWorksInChecking() {
        FakePackDb db = new FakePackDb();
        long id = db.seed("checking", null, "alice");
        db.row(id).f.put("heartbeat_time", null);
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        Instant before = Instant.now().minusSeconds(5);
        store.heartbeat(id);

        java.sql.Timestamp hb = db.row(id).ts("heartbeat_time");
        assertAll(
                () -> assertNotNull(hb, "checking 阶段必须能刷新心跳：否则全量取数超 60 秒就会被误判失联"),
                () -> assertTrue(hb.toInstant().isAfter(before), "心跳必须是当前时刻附近"),
                () -> assertEquals("checking", db.row(id).str("run_status"), "刷心跳不得改状态"),
                // 守卫必须是 IN(活动态) 而不是某一态：checking 之前可能还没走完 claim
                // （queued），之后可能已进 building。限死单一状态会让另两段心跳更新变成
                // 0 行 —— 而 0 行现在会中止出包，症状是「任务在正常跑却被自己中止」
                () -> assertTrue(PackTaskStore.SQL_HEARTBEAT.contains("run_status IN (" + PackStatus.activeCodesSql() + ")"),
                        "心跳守卫必须是完整活动态，不能限死单一状态：" + PackTaskStore.SQL_HEARTBEAT));
    }

    @Test
    @DisplayName("心跳在终态上影响 0 行即中止——已交付的包不该被任何活动态写入碰到")
    void heartbeatOnTerminalAborts() {
        FakePackDb db = new FakePackDb();
        long ready = db.seed("ready", null, "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        assertThrows(PackBuildException.class, () -> store.heartbeat(ready));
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
    @DisplayName("markFailed 绝不能把已交付的 ready 包标成失败——那是「撤回交付」")
    void markFailedNeverTouchesReady() {
        // 形态：一个迟到的异常（拿到旧 taskId 的重试路径、超时后的兜底 catch）
        // 落在一条已 ready 的行上。若 ACTIVE_STATUSES 放宽到含 ready，
        // 用户手里的包会被标成 failed，而 ZIP 还在、审计也在 ——
        // 界面说「失败」，文件却是好的，事后没人能判断该信哪边。
        // 这与「0 行被静默吞掉」是对偶：那边是「救不活」，这边是「不该死的死了」。
        FakePackDb db = new FakePackDb();
        long ready = db.seed("ready", null, "alice");
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        store.markFailed(ready, "迟到的 IO 异常");

        assertAll(
                () -> assertEquals("ready", db.row(ready).str("run_status"),
                        "已交付的包不得被一次迟到的错误标成失败"),
                () -> assertNull(db.row(ready).str("last_error"),
                        "失败原因也不得写进去：页面会显示「已交付」却带着一条失败原因"));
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
    @DisplayName("活动态但心跳为 NULL 判 stale——这是对库里残留 legacy 行的兜底")
    void nullHeartbeatIsStale() {
        // 【这条断言在这个方向上仍然成立，但它的角色变了】
        // 原先它被当成主路径的预期：create() 不写心跳，于是「每个新任务天生 stale」，
        // 而这条用例把这个错误固化成了正确行为。现在正常写入路径一定会写心跳
        // （见 createWritesHeartbeat），这条只剩「库里存在 legacy 行」的兜底意义：
        // 那些行确实该被判失联，因为没有任何线程会去补它们的心跳。
        PackTaskStore.PackTaskRow never = row(PackStatus.CHECKING, null);
        assertTrue(never.staleAt(Instant.now(), 60),
                "从未写过心跳的活动态行说明它没被真正推进过，按「不在跑」处理");
    }

    @Test
    @DisplayName("create() 之后立刻读回，heartbeat_time 必须非 null——主路径不许产出 stale 行")
    void createWritesHeartbeat() {
        // 【这条守的是「每个新任务落库即已失联」】
        // 不写心跳时该列为 NULL，而 NULL 心跳被判 stale（保守判据，方向本身是对的）。
        // 两条叠起来：单线程池串行排队下第 2 个任务排队 40 秒，整段 heartbeat=NULL，
        // 页面从一开始就显示「生成中（已失联）」+[重新生成]；用户点了又生成一行、
        // 又排队，级联。架构设计 §1 第 12 行给出了这个判据作为 60 s 阈值的依据
        // （「阈值贴太近会出现大量假的『已失联』，用户就不再相信这个标记」）——
        // 而这条缺陷恰恰造出了它要防的现象，成因不是阈值而是初值为空。
        FakePackDb db = new FakePackDb();
        PackTaskStore store = new PackTaskStore(db.registry(), props());

        Instant before = Instant.now().minusSeconds(1);
        long id = store.create(spec("合作单位", "论文附材料"), "PK20261107080000000001", 24);

        PackTaskStore.PackTaskRow row = store.find(id).orElseThrow();
        assertAll(
                () -> assertNotNull(row.heartbeatTime(),
                        "队列里等着也是活着：queued 必须写一次心跳，否则新任务从落库那刻就 stale"),
                () -> assertTrue(row.heartbeatTime().isAfter(before),
                        "心跳必须是登记时刻，不能是构造时的旧值"),
                () -> assertFalse(row.staleAt(Instant.now(), 60),
                        "刚登记的任务必须不是 stale —— 这是本条用例的唯一目的"));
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

    @Test
    @DisplayName("活动态 SQL 集合由枚举派生：新增活动态时 SQL 侧不可能漏改")
    void activeCodesSqlIsDerivedFromEnum() {
        // 手写一份 "'queued', 'checking', 'building'" 与本枚举是两个独立的真相来源。
        // 漂移的失效方式极隐蔽：清理按手写集合走、界面「生成中」按枚举走，
        // 落在差集里的状态会被两边都当成正常——它永远显示「生成中」而线程早已消失。
        // 故这里同时钉住三件事：取值、数量、以及「不含终态」。
        assertAll(
                () -> assertEquals("'queued', 'checking', 'building'", PackStatus.activeCodesSql(),
                        "取值与顺序都必须稳定：它会被拼进 SQL 文本，顺序变了日志/断言的 diff 就无意义"),
                () -> assertEquals(3, PackStatus.activeCodesSql().split(",").length,
                        "活动态恰好三个：queued / checking / building"),
                () -> assertFalse(PackStatus.activeCodesSql().contains("ready"),
                        "ready 是终态，不得进活动态集合：否则已交付的包会被清理/心跳改到"),
                () -> assertFalse(PackStatus.activeCodesSql().contains("failed"),
                        "failed 是终态，不得进活动态集合：否则失败行会被反复改写原因"),
                // 派生关系本身的证据：枚举里每个 active()==true 的取值都必须出现在串里
                () -> {
                    for (PackStatus s : PackStatus.values()) {
                        String quoted = "'" + s.code() + "'";
                        assertEquals(s.active(), PackStatus.activeCodesSql().contains(quoted),
                                "活动态集合与 active() 必须严格同源，不一致的取值是 " + s);
                    }
                });
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /**
     * 截出 SQL 里第一处 {@code IN (...)} 括号内的原文（含引号）。
     *
     * <p><b>为什么不写成「断言都含活动态」：</b>语义断言在三条语句里都写得「对」
     * 时也能通过，而逐字比对能抓住「一处加了 {@code 'queued'} 另一处没加」这种
     * 半截改动 —— 那正是这条路径真实的失效形态（SELECT 侧多选出一个状态、
     * UPDATE 侧不需要它，于是日志报「回收 N 条」而实际只改了 M 条）。
     */
    private static String inClauseOf(String sql) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)\\bIN\\s*\\(([^)]*)\\)").matcher(sql);
        return m.find() ? m.group(1).trim() : "";
    }

    /**
     * 取出 {@code run_status = 'x'} 里的 {@code x}；没有这种形态时返回 {@code "<none>"}。
     *
     * <p><b>为什么要「取值」而不是「含字样」：</b>{@code contains("'checking'")}
     * 对三种错误改动全绿 —— 改成 {@code IN ('queued','checking','building')}、
     * 改成 {@code = 'queued'} 之后的拼接串里都可能含 checking 字样（前者），
     * 而后者虽然不含，但 {@code contains("checking")}（不带引号）仍会命中列注释。
     * 取值断言对这几种改动一个都不放过，且失败信息里能直接看到实际值。
     *
     * <p>返回 {@code "<none>"} 而不是 null/空串：让 {@code IN (...)} 形态的改动
     * 在失败信息里读成「实际是 <none>」，一眼看出「守卫根本不是等值形态」。
     */
    private static String statusGuardOf(String sql) {
        // 【只能查 WHERE 之后的部分，这是本方法唯一的难点】
        // UPDATE 语句里 `run_status = '...'` 会出现两次：一次在 SET（写目标状态），
        // 一次在 WHERE（写前置状态守卫）。若对整条 SQL 找第一个匹配，
        // 取到的必然是 SET 里的目标状态——于是这条断言变成了
        // 「目标状态是 building」，而它想守的是「前置状态恰为 checking」。
        // 更糟的是这种失败看着像实现写错（expected checking / was building），
        // 工程师第一反应是去改 SQL 而非改测试。
        String where = sql == null ? "" : sql;
        int at = where.toUpperCase(java.util.Locale.ROOT).indexOf("WHERE");
        if (at >= 0) {
            where = where.substring(at);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)run_status\\s*=\\s*'(\\w+)'").matcher(where);
        return m.find() ? m.group(1) : "<none>";
    }

    /** 读 022 的某一方言版本（相对仓库根，与既有 SqlManifestTest 同一读法） */
    private static String readSql(String dialect) throws java.io.IOException {
        return java.nio.file.Files.readString(
                java.nio.file.Path.of("deploy/sql", dialect, "022_research_pack_task.sql"),
                java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 取某列声明里的宽度数字。
     *
     * <p>只认「列名 + 空白 + 类型(VARCHAR/BIGINT/...)」的行首形态，避免把注释里
     * 「last_error VARCHAR(2000) 只装 666 汉字」这句解释文字当成列定义——
     * 那种误匹配会让断言在**列真的改窄了**之后依然通过。
     */
    private static int columnWidth(String ddl, String column) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\s*" + java.util.regex.Pattern.quote(column)
                        + "\\s+[A-Za-z]+\\s*\\((\\d+)\\)")
                .matcher(ddl);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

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
