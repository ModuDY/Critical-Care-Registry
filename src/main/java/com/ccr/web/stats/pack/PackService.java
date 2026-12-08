package com.ccr.web.stats.pack;

import com.ccr.web.ExportService;
import org.springframework.beans.factory.annotation.Autowired;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.pack.PackTaskStore.PackTaskRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 出包的编排核心：<b>一个任务从「排到队」走到「磁盘上有包」的唯一路径</b>。
 *
 * <p>本类只做接线，不搬任何判定逻辑。判定在 {@link PackConsistencyChecker}，
 * 组装在 {@link PackBuilder}，状态在 {@link PackTaskStore}。这样每一段的失效
 * 都能单独复现，而「哪一步错」不会在层与层之间丢失。
 *
 * <h2>一、为什么步骤顺序是这个顺序</h2>
 *
 * <p>顺序错了不会报错，只会产出<b>一个数字不自洽的包</b>——形式上完全合格
 * （校验记录全 PASS、校验清单也齐），只有把包内两份文件并排读才发现
 * 「这张图的分母是 6,623、那份报告说是 6,624」。故顺序写在代码里：
 * <pre>
 * claim → 心跳 → 全量取数（唯一一次）→ 心跳 → checking → 判定（零额外取数）
 *       → 分母 → 计算指纹 → 写回快照 → building(24) → 组装 24 件（每件一次进度+心跳）
 *       → 打包字节 → 落盘 → ready → 写审计
 * </pre>
 *
 * <p><b>为什么「取数」只能有一次：</b>判定与组装必须读同一个快照对象。
 * 若判定时取一次、组装时再取一次，两次之间隔着几十秒（组装 24 件的时间），
 * 期间可能有人在重建数据集。于是「校验确认的分母」与「写进图里的分母」
 * 不是同一批人，而包看起来完全正常。<b>「两次取数结果相等」也不行</b>——
 * 相等只是碰巧，它靠运气而不是结构。
 *
 * <p><b>为什么指纹必须在判定之后算：</b>指纹的输入包含取数结果
 * （{@code table1.total}、{@code los.total}、{@code outcome.settled}、{@code score.n} 等），
 * 那些值只有取数之后才存在；且它们必须与判定读的是同一份数字。
 * <b>把指纹算在取数之前</b>会得到一个几乎恒定的值——那等于指纹什么都没覆盖，
 * 却看起来覆盖了一切，比不算更危险。
 *
 * <p><b>为什么只写回 {@code withFingerprint}、不写第二个字段：</b>
 * 内容哈希由判定内部算出并使用（它读的是宽表的当前状态），本类不去碰它。
 * 同一字段由两处各写一次，就会出现「判定用的哈希」与「报告里写的哈希」
 * 是两次不同查询的结果——而两次之间宽表可能刚被重写。
 *
 * <h2>二、心跳为什么在这几个位置</h2>
 *
 * <p>任务失联的判定是「活动态且心跳超过 60 秒未更新」。取数与组装这两段各要跑
 * 几十秒，而这两段内部是本类调不动的方法（取数在判定器里、组装在构建器里），
 * 中间插不进心跳。故必须在每段的<b>前后各写一次</b>：
 * <ul>
 *   <li>{@code claim} 之后立刻一次——刚领到任务就写，避免「已开始跑但心跳还是旧的」；</li>
 *   <li>取数开始前一次、结束后一次——这一段是全程最长的静默期（一件产物都没产出，
 *       连进度都刷不了）；</li>
 *   <li>进入组装前一次（{@code markBuilding} 顺带写心跳）；</li>
 *   <li><b>组装期间每产出一件一次</b>——跟着 {@code PackBuilder} 的进度回调走。
 *       这一段是 24 件组装 + 十几秒排版，只靠「前后各一次」不够：
 *       前后两次之间的间隔本身就会超过 60 秒（慢库上实测）。</li>
 * </ul>
 * 漏掉任何一次的症状都不是「报错」，而是「任务在正常跑却被界面判成已失联」，
 * 用户点了「重新生成」于是又排一个任务，原来那个还在跑——这类缺陷只在慢库上出现，
 * 而代码看起来完全正确。
 *
 * <h2>三、为什么 {@code claim} 的 0 行是良性的、而 {@code ready} 的 0 行是致命的</h2>
 *
 * <p>两者语义相反，必须分开处理：
 * <ul>
 *   <li>{@code claim} 返回 false = 另一个线程先领到了同一个任务。这是<b>正常并发</b>，
 *       本方法直接返回，不抛异常——抛错会让调用方在重试里打转，甚至重复跑一次全量取数。</li>
 *   <li>{@code markReady} 抛 {@code PackBuildException} = 这一行已被判死
 *       （启动清理标了失败，或被人为软删）。此时<b>必须让它抛出去</b>：
 *       若在这里吞掉，得到的是「磁盘上有包、审计表里记了一次外发、界面说这个任务失败」——
 *       出了包却对外宣称没出，而审计撤不回来，比出一份残包更难处置。</li>
 * </ul>
 *
 * <h2>四、预检与组成为什么各取一次数</h2>
 *
 * <p>预检（{@link #precheck}）会先取数再判定，而组装时会<b>重新取数、重新判定</b>
 * ——这不是重复劳动，是刻意的。
 * 预检与组装之间隔着用户读差异表、改分组、犹豫的几分钟，期间数据可能被重算。
 * 把预检结果存起来给组装用，等于把「同一批数字算两次都对、但两次不同」这条
 * 唯一不可接受的形态反向实现：包会声称「校验通过」，而校验通过的那批数
 * 已经不在包里了。
 *
 * <h2>五、审计的顺序与失败处置</h2>
 *
 * <p>审计在<b>任务落 ready 之后</b>写。反过来会得到「审计已记外发、任务却标失败」——
 * 那是一个不可撤的状态：外发记录在，文件却没人认领。写审计失败时本类不回滚任务、
 * 不删包，只记 error 并抛出，让调用方把「包已生成、审计缺失」这件事说清楚。
 * <b>宁可让人知道有一处缺失，也不要抹掉已经存在的东西。</b>
 */
@Service
public class PackService {

    private static final Logger log = LoggerFactory.getLogger(PackService.class);

    /** 默认存放目录（相对进程工作目录）。容器与单机共用同一形态，无需额外配置 */
    public static final String DEFAULT_STORAGE_DIR = "runtime/packs";

    /** 存放目录的系统属性名，供目录不可写时外挂覆盖 */
    public static final String STORAGE_DIR_PROPERTY = "ccr.pack.storage-dir";

    /**
     * 编排调用的四个动作（另加打包），收成一个可替换的接口。
     *
     * <p><b>为什么做成接口而不是直接注入两个实现类：</b>「抢不到任务」与
     * 「重建得到另一个包」这两种情形只在并发与数据变更时出现，用真实现无法稳定复现
     * （前者要真的两个线程同时冲进来，后者要真的有人在取数与组装之间改库）。
     * 把路径上的动作收成有明确入参出参的几个方法，替身才能在毫秒级精确构造这两幕——
     * 而它们正是<b>唯一</b>会让人看到「两份不同的包共用一个名字」的地方。
     *
     * <p>真实装配是 {@link #engineOf()}。
     */
    public interface Engine {

        /** 全量取数。**一个任务只允许调用一次** */
        PackSnapshot fetch(PackSpec spec);

        /** 判定。**零额外取数**，只读传入的快照 */
        List<ConsistencyItem> check(PackSnapshot s);

        /** 计算指纹。输入含取数结果，故只能在取数之后调用 */
        String fingerprintOf(PackSnapshot s);

        /**
         * 组装 24 件，<b>每产出一件回调一次</b>。**不得取数**，只用传入的快照。
         *
         * <p><b>为什么进度回调要穿过这一层，而不是让构建器直接写库：</b>
         * 构建器不知道 {@code taskId}，也不该知道——它是「24 件产物」的纯函数，
         * 一旦它能写库，两次同快照构建就不再逐字节相同（中途会改任务行）。
         * 回调把「哪件好了」交回编排层，再由编排层决定写不写库。
         *
         * <p><b>为什么是一个件一件地回调，而不是「全部做完再报一次」：</b>
         * {@code markBuilding} 到 {@code markReady} 之间是 24 件组装 + ZIP 压缩，
         * 十几到二十几秒的静默期。只报一次的话，界面上的 {@code done_count}
         * 只有 0 与 24 两个值，「已生成 18/24」从来不被真实数据驱动——
         * 那是一个二值动画，而它恰好落在 60 秒心跳阈值的邻居。
         */
        PackBuilder.Built build(PackSnapshot s, List<ConsistencyItem> items, PackMeasures measures,
                               PackSpec spec, String exportCode, String computedAt,
                               Consumer<PackFile> onFile);

        /**
         * 不要进度的组装。
         *
         * <p>默认实现委托给带回调那个（传空实现），而不是反过来：
         * 反过来会让「真实装配忘了转发回调」变成一个不报错、不红测试的漏项，
         * 症状只是界面进度停在 {@code 0/24} 直到 {@code ready}。
         * 这条默认方法是给「下载时重建」用的——那条路径没有任务行可更新。
         */
        default PackBuilder.Built build(PackSnapshot s, List<ConsistencyItem> items,
                                       PackMeasures measures, PackSpec spec,
                                       String exportCode, String computedAt) {
            return build(s, items, measures, spec, exportCode, computedAt, f -> { });
        }

        /** 打包为 ZIP 字节 */
        byte[] zip(List<PackFile> files);
    }

    private final PackTaskStore store;
    private final PackConsistencyChecker checker;
    private final PackAuditWriter audit;
    private final Engine engine;
    private final Path storageDir;

    /**
     * 通知引擎。可空 —— 用 setter 注入而不是构造参数，理由有二：
     * <ol>
     *   <li>既有单测用包级构造器（{@code new PackService(store, checker, engine, audit, dir)}）
     *       造替身，加构造参数会把十几个测试一起改；</li>
     *   <li>出包与通知是两件事：没有通知引擎时出包必须照常可用，
     *       而不是启动失败。</li>
     * </ol>
     * 空值一律走"不发通知"，绝不 NPE。
     */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

    /**
     * 生产装配。
     *
     * <p><b>为什么这里收 {@code ExportService} 与 {@code ChartExportService}、
     * 而不是直接收一个 {@link PackBuilder}：</b>构建器本身不是容器组件
     * （它的构造参数是两个函数式接口），在容器里没有它这个 bean。
     * 而它需要的两件事——{@code manifest.csv} 的行来源与「零取数重排版」——
     * 正好是这两个既有服务上的方法。在这里拼一次，既不需要为构建器额外注册
     * 一个容器组件（那会让它的两个依赖成为容器里凭空多出的两个可选择实现），
     * 也不需要把构建器的公开契约改成一个能注入的形态。
     */
    @Autowired
    public PackService(PackTaskStore store, PackConsistencyChecker checker,
                       ExportService exports, ChartExportService charts,
                       PackAuditWriter audit) {
        this(store, checker, engineOf(checker, new PackBuilder(
                        exports::manifestRows, charts::restamp)), audit, storageDir());
    }

    /** 供测试换替身与换目录；生产路径走上面那个构造器 */
    PackService(PackTaskStore store, PackConsistencyChecker checker, Engine engine,
                PackAuditWriter audit, Path storageDir) {
        this.store = store;
        this.checker = checker;
        this.engine = engine;
        this.audit = audit;
        this.storageDir = storageDir;
    }

    /**
     * 真实装配：取数与判定交给判定器，组装交给构建器，打包交给打包器。
     *
     * <p>三者收在一个方法里，是因为它们必须<b>一起被换掉或一起被保留</b>：
     * 只换判定、保留构建，得到的包会「按替身的结论、用真实的数」——
     * 那种混合体没有任何真实场景对应，而它会让人误以为守卫生效了。
     */
    static Engine engineOf(PackConsistencyChecker checker, PackBuilder builder) {
        return new Engine() {
            @Override
            public PackSnapshot fetch(PackSpec spec) {
                return checker.fetch(spec);
            }

            @Override
            public List<ConsistencyItem> check(PackSnapshot s) {
                return checker.check(s);
            }

            @Override
            public String fingerprintOf(PackSnapshot s) {
                return checker.fingerprintOf(s);
            }

            @Override
            public PackBuilder.Built build(PackSnapshot s, List<ConsistencyItem> items,
                                           PackMeasures measures, PackSpec spec,
                                           String exportCode, String computedAt,
                                           Consumer<PackFile> onFile) {
                // 三张图只从快照取一次：builder 会对其做零取数重排版（打指纹）
                return builder.build(s, items, measures,
                        new PackBuilder.ChartFigures(s.los(), s.outcome(), s.score()),
                        spec, exportCode, computedAt, onFile);
            }

            @Override
            public byte[] zip(List<PackFile> files) {
                return PackZipWriter.write(files);
            }
        };
    }

    /**
     * ZIP 存放目录。
     *
     * <p><b>为什么可被系统属性覆盖：</b>部署形态里进程工作目录可能不可写。
     * 目录不可写的症状是「所有任务都停在落盘那一步」，而错误信息只会说权限不足——
     * 留一个属性出口比让人去改代码或改工作目录好。
     */
    public static Path storageDir() {
        return Path.of(System.getProperty(STORAGE_DIR_PROPERTY, DEFAULT_STORAGE_DIR));
    }

    // ================================================================
    // 同步预检
    // ================================================================

    /**
     * 同步预检：一次全量取数 + 一次判定，结果<b>不进包、不复用于组装</b>。
     *
     * <p>会全量取数（含 Table 1 表体与一万余项变量字典），故可能耗时数秒；
     * 但它是「现在能不能出包」的唯一答案，任何缓存版本都会在数据被重算后
     * 给出一个过期的绿灯。
     *
     * @throws PackRefused 数据集不存在 / 未就绪 / 无快照证据——那三种情形
     *                     连「校验什么」都无从谈起，不该伪装成一份「未通过」的报告
     */
    public PrecheckResult precheck(PackSpec spec) {
        return checker.precheck(spec);
    }

    /**
     * 带课题上下文的预检：多判一项「课题快照与数据集口径是否同一批人」。
     *
     * <p>只在用户从课题里发起出包时调用。产品上「出表/出图用课题快照、
     * 出包强制数据集」两面并存，这一项就是并存的不变量——两侧条件分叉时
     * 阻止出包，而不是产出一份分母已经过期的包。
     */
    public PrecheckResult precheck(PackSpec spec, String projectCode) {
        return checker.precheck(spec, projectCode);
    }

    // ================================================================
    // 主流程
    // ================================================================

    /**
     * 执行一个已登记的任务。
     *
     * <p>调用方是 {@link PackWorker} 的线程池；本类抛出的异常由它翻译成任务状态。
     * <b>不要把异常在这里吞掉再自己标失败</b>：那样「哪一步失败」的信息会丢，
     * 而页面只显示这一列原因，丢掉的恰好是用户唯一能看到的东西。
     *
     * @param taskId 任务主键
     */
    public void runTask(long taskId) {
        // 【0 行 = 别人抢先，良性】不抛异常，直接退让。抛错会让调用方重试，
        // 而重试会再跑一次全量取数
        if (!store.claim(taskId)) {
            log.info("任务 {} 已被其他线程领取，本次不执行", taskId);
            return;
        }
        store.heartbeat(taskId);

        PackTaskRow row = store.find(taskId).orElseThrow(() -> new PackBuildException("claim",
                "任务已被领取但读不到任务行（id=" + taskId + "），无法确定出包条件，已中止。", null));
        PackSpec spec = specOf(row);
        String exportCode = row.exportCode();
        String computedAt = PackAuditWriter.nowText();

        // 取数开始前的最后一次心跳：此后有几十秒没有任何产出
        store.heartbeat(taskId);
        PackSnapshot s = engine.fetch(spec);            // 全量取数，唯一一次
        // 取数结束后先把心跳打上，再推进状态。顺序反了会在「状态推进失败」时
        // 留下一个刚刷过的心跳，掩盖真正的失败点
        store.heartbeat(taskId);
        // claim 已把状态推到 checking；这里显式声明「现在开始校验」。
        // 它同时是幂等的（已处于 checking 时 0 行且不抛异常）
        store.markChecking(taskId);

        List<ConsistencyItem> items = engine.check(s);   // 零额外取数
        PackMeasures measures = PackMeasures.fromSnapshot(s);

        // 指纹在判定之后算：输入含取数结果，且要与判定读同一份数字
        String fp = engine.fingerprintOf(s);
        s = s.withFingerprint(fp);

        store.heartbeat(taskId);
        // 预期件数按本次规格派生：1 张附加图时是 28，不是 24。
        // 基础数仍只有 PackFile 一处，编排层不写 24+N 字面量
        store.markBuilding(taskId,
                PackFile.fileTotalWith(spec.extraFigureSpecs().size()));

        // 【进度：每件产物产出后立刻写 done_count，并顺带写一次心跳】
        // 原先这里只在组装完写一次 store.progress(taskId, built.fileCount())，
        // 于是 done_count 只有 0 与 24 两个取值——「已生成 18/24」这个显示
        // 从来没被真实数据驱动过，而那段静默正好落在 60 秒心跳阈值的邻居。
        //
        // 两个动作都在回调里做，且**顺序固定**（先进度、后心跳）：
        //  progress 的 WHERE 已含 heartbeat_time 的更新，故严格说心跳是冗余的；
        //  但冗余方向是安全的——真正危险的是反过来（只刷心跳、进度不动），
        //  那会得到「界面说 18/24 但心跳比 18 更晚」这种两列互相矛盾的记录。
        //
        // 计数用回调实参自己累加，**不读 built.files().size()**：
        //  读最终列表等于「组装完才知道进度」，回到只报一次的老问题。
        int[] done = {0};
        PackBuilder.Built built = engine.build(s, items, measures, spec, exportCode, computedAt,
                file -> {
                    done[0]++;
                    store.progress(taskId, done[0]);
                    store.heartbeat(taskId);
                });

        // 走到这里必须已经恰好推进过 TOTAL_FILES 次：少于它说明某个 appendXxx
        // 漏了走回调，而症状只是界面进度停在 23/24——不报错、不红测试。
        // 多于此则说明同一件被追加了两次（那份包会件数不符，但先在这里说清原因）
        if (done[0] != built.fileCount()) {
            throw new PackBuildException("assemble",
                    "进度回调被触发 " + done[0] + " 次，而实际产出 " + built.fileCount()
                            + " 件。两者必须相等：少于它意味着某段 appendXxx 没有走回调，"
                            + "症状只是界面进度停在 23/24；多于它意味着同一件产物被追加两次。", null);
        }

        byte[] zip = engine.zip(built.files());
        Path zipPath = writeZip(taskId, built.packId(), zip);

        // 落终态：0 行会抛，且已删掉刚落盘的 ZIP。**不 catch**，理由见类注释第三节
        store.markReady(taskId, built.packId(), fp, zipPath.toString(),
                built.fileCount(), zip.length);

        // 审计在 ready 之后写：反过来会得到「审计已记外发、任务却标失败」的不可撤状态
        writeAudit(row, spec, built, items, zip.length, computedAt, null);

        // 出包完成 → 通知课题组。
        // 【为什么放在 markReady 之后】只有库里已经是 ready 的包才该出现在通知里；
        // 放在前面的话，用户点通知进去会看到一个还在"排队中"的任务。
        // 【为什么整块包 try/catch】通知失败不许拖垮出包 —— 用户会重新出一次包，
        // 而第二次也会因为同一个通知缺陷再失败一次（NotifyEngine 内部已全包，
        // 这里是第二道防线：字段拼错、Map 构造是非受检异常也算）。
        try {
            if (notifyEngine != null) {
                java.util.Map<String, Object> ctx = new java.util.LinkedHashMap<>();
                ctx.put("bizType", "PACK");
                ctx.put("bizCode", built.packId());
                ctx.put("datasetCode", spec.datasetCode());
                ctx.put("packCode", built.packId());
                ctx.put("actor", spec.user());
                // 【为什么必须补 projectCode】RULE-PACK-DONE 的 receivers 是
                // @owner,@members，而 NotifyEngine.resolveReceivers 只从 **ctx 顶层**
                // 取 projectCode（NotifyEngine:451）。这里原先没有这个键，
                // 于是 @owner/@members 一律解析为空 → 通知一条都发不出去，
                // 与 RULE-PACK-FAILED 种子注释里自述过的坑完全相同。
                // 出包任务行只记 datasetCode，所以回查 research_dataset.project_code。
                String projCode = store.projectCodeOf(spec.datasetCode()).orElse(null);
                if (projCode != null) {
                    ctx.put("projectCode", projCode);
                } else {
                    // 查不到课题（数据集未挂课题 / 表未建 / 行已删）时：
                    // 不放 projectCode，改挂 @admins 兜底 —— 宁可让管理员多收一条，
                    // 也不要让「包已就绪」这件事静默消失。
                    ctx.put("receiverFallback", "@admins");
                    log.warn("出包完成通知未解析出课题，退到 @admins: datasetCode={}, packId={}",
                            spec.datasetCode(), built.packId());
                }
                java.util.Map<String, Object> vars = new java.util.LinkedHashMap<>();
                vars.put("packCode", built.packId());
                vars.put("fileCount", built.fileCount());
                vars.put("datasetCode", spec.datasetCode());
                vars.put("groupKey", spec.groupKey());
                ctx.put("vars", vars);
                notifyEngine.emit("PACK_DONE", ctx);
            }
        } catch (Exception ignored) {
            log.warn("出包完成通知未发出（不影响出包结果）: taskId={}", taskId);
        }

        log.info("任务 {} 出包完成（包 {}，{} 件，{} 字节）", taskId, built.packId(),
                built.fileCount(), zip.length);
    }

    /**
     * 从任务行还原出包条件。
     *
     * <p><b>为什么不把条件对象存在内存里传给执行体：</b>执行体可能在下一次启动之后
     * 才被调用（僵尸清理会把残留任务全部判死，但重新发起需要按原条件重出），
     * 而内存里的输入随进程消失。库里的三列（数据集编码、条件原文、分组键）
     * 就是「这次要出的是哪一批人」的唯一落点。
     *
     * <p><b>为什么用原文重新解析，而不是找一份缓存的已解析对象：</b>重新解析
     * 与用户当时提交的是同一串条件文本；若在出包时另拼一套条件，
     * 「用的是这组条件」这句话就无法自证。
     *
     * @throws PackRefused 条件原文已不可解析（列被写坏、或解析器白名单收窄）
     */
    static PackSpec specOf(PackTaskRow row) {
        if (row == null) {
            throw new PackRefused("任务行缺失，无法还原出包条件。");
        }
        // 附加图规格必须从任务行还原，不能重向 HTTP 要：重生成/download 重建都走这里，
        // 少还原就等于「同一批次的图悄悄少了几件」，而包名和审计都看不出来。
        // 老任务该列为 NULL → fromJson 归一成空列表，仍走 24 件路径。
        List<PackSpec.ExtraFigureSpec> extras;
        try {
            extras = PackExtraFigures.fromJson(row.extraFiguresJson());
        } catch (IllegalArgumentException e) {
            throw new PackRefused("任务登记的附加图规格已损坏，无法按原条件重出包："
                    + e.getMessage() + "。请重新发起出包，不要沿用这个任务。",
                    List.of("extra_figures_json 无法解析"));
        }
        try {
            return new PackSpec(row.datasetCode(), row.filterJson(),
                    CohortFilterParser.parse(row.filterJson()), row.groupKey(),
                    row.recipient(), row.purpose(), null, row.exportBy(), row.exportIp(), extras);
        } catch (CohortFilterParser.InvalidFilterException e) {
            throw new PackRefused("任务登记的条件原文已不可解析，无法按原条件重出包："
                    + e.getMessage() + "。请重新发起出包（不要沿用这个任务）。",
                    List.of("filter_json 与当前条件字段白名单不兼容"));
        }
    }

    // ================================================================
    // 供下载与重生成共用
    // ================================================================

    /**
     * 在内存里完整重出一份包（不落盘、不改任务状态、不写审计）。
     *
     * <p>下载端点磁盘未命中时用它当场重建。与 {@link #runTask} 的差别恰好是
     * 这三件事都不用做：产物要先用 {@code pack_id} 与任务记录比对，
     * 比不过就不许交出去；比得过才落盘与写第二行审计。
     *
     * <p><b>为什么它也重新取数：</b>磁盘上的字节已不存在，唯一能给出的
     * 「这份包」只能按登记时的条件重新算出来。而算的时候必须<b>同时</b>给出
     * 本次算出的 {@code pack_id}——它就是「还是不是同一份包」唯一可验证的判据。
     *
     * @param row        任务行（条件与身份都从它还原）
     * @param computedAt 出包时间文本
     */
    PackBuilder.Built rebuild(PackTaskRow row, String computedAt) {
        PackSpec spec = specOf(row);
        PackSnapshot s = engine.fetch(spec);
        List<ConsistencyItem> items = engine.check(s);
        PackMeasures measures = PackMeasures.fromSnapshot(s);
        s = s.withFingerprint(engine.fingerprintOf(s));
        return engine.build(s, items, measures, spec, row.exportCode(), computedAt);
    }

    /** 本次编排使用的引擎，供下载服务复用同一条取数与组装路径 */
    Engine engine() {
        return engine;
    }

    /** 组装结果打包成字节。下载与任务共用同一条打包语句，避免两处 ZIP 形态分叉 */
    byte[] zipOf(PackBuilder.Built built) {
        return engine.zip(built.files());
    }

    // ================================================================
    // 落盘与审计
    // ================================================================

    /**
     * 把 ZIP 写到 {@code <目录>/<pack_id>_<taskId>.zip}。
     *
     * <p><b>为什么先写临时文件再改名：</b>直接写目标文件时，写到一半失败会留下
     * 一个名字完全正常、大小非零、内容半截的 ZIP。用户从目录里看到它会当作正式产出
     * 发出去，接收方解压得到「文件已损坏」，而系统里没有任何线索指向它。
     *
     * <p><b>为什么文件名带 {@code pack_id}：</b>这个目录会被人直接浏览。名字里
     * 没有内容身份时，两份不同时刻的包在文件管理器里长得一样，只能靠时间戳猜——
     * 而时间戳恰好是这个包唯一不该用来判断的东西。
     */
    Path writeZip(long taskId, String packId, byte[] zip) {
        String base = safeName(packId) + "_" + taskId;
        Path target = storageDir.resolve(base + ".zip");
        Path tmp = storageDir.resolve(base + ".zip.part");
        try {
            Files.createDirectories(storageDir);
            Files.write(tmp, zip);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                // 网络盘与部分容器挂载不支持原子改名。退化成普通移动仍比
                // 「直接写目标文件」安全：临时文件里已经是完整字节
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                log.warn("清理临时文件失败：{}", tmp, ignored);
            }
            throw new PackBuildException("writeZip",
                    "落盘失败：" + e.getMessage() + "（目录 " + storageDir + "）。"
                            + "目录不可写或空间不足时，所有任务都会停在这一步。", e);
        }
    }

    /**
     * 写审计行。失败时<b>不回滚、不删包</b>，只记 error 并抛出。
     *
     * <p>此时 ZIP 已在磁盘、任务已是 ready、用户已可下载。回滚状态会让
     * 「磁盘上有包、界面说没出」成立——那份包会被当作正式产出使用，
     * 而系统里没有它的任何痕迹。<b>把真相说清楚（包已生成、审计缺失）
     * 比抹掉已经存在的东西好。</b>
     */
    void writeAudit(PackTaskRow row, PackSpec spec, PackBuilder.Built built,
                    List<ConsistencyItem> items, long zipBytes, String computedAt, String extra) {
        String verdict = itemBlocks(items) ? "FAIL" : "PASS";
        try {
            audit.writePack(row.exportCode(), row.datasetCode(), spec.recipient(), spec.purpose(),
                    spec.note(), row.exportBy(), row.exportIp(), built.fileCount(), zipBytes,
                    verdict, computedAt, extra);
        } catch (SQLException e) {
            log.error("任务 {} 的包已生成，但外发审计写入失败（批次 {}）：{}",
                    row.taskId(), row.exportCode(), e.toString(), e);
            throw new PackBuildException("audit",
                    "包已生成（" + built.packId() + "），但外发审计写入失败：" + e.getMessage()
                            + "。包可下载，但本次外发缺审计记录，请立即联系管理员补记。", e);
        }
    }

    /** 校验项里是否有阻断项。判据用 {@code blocks()}，不在这里重算规则 */
    static boolean itemBlocks(List<ConsistencyItem> items) {
        if (items == null) {
            return false;
        }
        for (ConsistencyItem it : items) {
            if (it.blocks()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 包身份转成文件名安全形态。
     *
     * <p>{@code pack_id} 是 {@code pk} + 十六进制，本就安全；这里仍过滤一遍，
     * 是因为将来若有人把数据集编码也拼进文件名，路径分隔符会变成目录穿越。
     */
    public static String safeName(String s) {
        if (s == null || s.isBlank()) {
            return "pack";
        }
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    // ================================================================
    // 创建与查询
    // ================================================================

    /**
     * 预检通过后登记一个任务。
     *
     * <p><b>为什么先预检再登记：</b>预检不通过时若先落了任务行，界面会出现一条
     * 「失败但什么都没做」的记录，而用户下次会针对它点「重新生成」。
     * 校验没过的组合重复点多少次都一样，故不落行。
     *
     * <p><b>提交给线程池的动作不在这里做</b>：本类不持有 {@code PackWorker}
     * （那会成 {@code PackService → PackWorker → PackService} 的构造环），
     * 由控制器在拿到 taskId 后提交。
     *
     * @return 已登记的任务主键
     * @throws PackRefused 接收方/用途缺失或预检不通过（附逐条阻断原因）
     */
    public long create(PackSpec spec) {
        if (!spec.auditable()) {
            throw new PackRefused("必须填写数据接收方与用途：这是外发审计的依据，"
                    + "缺它则事后无法回答「这份数据给了谁、用来做什么」。",
                    List.of("数据接收方或数据用途为空"));
        }
        PrecheckResult pre = precheck(spec);
        if (!pre.ok()) {
            throw new PackRefused("预检未通过，不出包。共 " + pre.blocks().size() + " 项阻断。",
                    pre.blocks());
        }
        String exportCode = PackAuditWriter.nextExportCode();
        long taskId = store.create(spec, exportCode,
                PackFile.fileTotalWith(spec.extraFigureSpecs().size()));
        log.info("已登记出包任务 {}（数据集 {}，批次 {}）", taskId, spec.datasetCode(), exportCode);
        return taskId;
    }

    /** 任务是否存在且属于该账号（管理员可见全部）。非本账号一律返回 empty，由控制器转 404 */
    public Optional<PackTaskRow> find(long taskId, String user, boolean admin) {
        return store.find(taskId).filter(r -> admin || (user != null && user.equals(r.exportBy())));
    }

    /** 当前账号是否有活动态任务；用于「已被受理过」的判据 */
    public Optional<PackTaskRow> activeTaskOf(String user) {
        if (user == null || user.isBlank()) {
            return Optional.empty();
        }
        for (PackTaskRow r : store.list("mine", user, false)) {
            if (r.active()) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }

    /** 任务列表。{@code scope=all} 需要管理员，由存储层直接拒绝并抛错（不静默降级） */
    public List<PackTaskRow> tasks(String scope, String user, boolean admin) {
        return store.list(scope, user, admin);
    }

    /** 磁盘上的 ZIP 路径；记录不存在时为 empty */
    public Optional<Path> zipPathOf(PackTaskRow row) {
        if (row == null || row.zipPath() == null || row.zipPath().isBlank()) {
            return Optional.empty();
        }
        Path p = Path.of(row.zipPath());
        return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }
}
