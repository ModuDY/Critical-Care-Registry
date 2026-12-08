package com.ccr.web.stats.pack;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.QueryDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 研究包出包任务的持久化（{@code research_pack_task}）。
 *
 * <p><b>为什么任务必须落库，而不是放内存 Map：</b>出包是 40 秒左右的多步编排，
 * 进程重启后内存任务表必然产生僵尸——用户看到的不是「任务丢了」，
 * 而是「已生成 18 / 24」停在那里，且没有任何可重试的对象（它不在库里，
 * 连重试的目标都没有）。库是既有基础设施，零新增运维面；
 * 附带收益是 {@code /app/pack} 的历史任务列表跨重启成立。
 *
 * <p><b>状态转移一律用 CAS（{@code WHERE id=? AND run_status=?...}），
 * 不做「先查后改」：</b>先查后改在并发下会让同一个任务被两个线程各自推进
 * 一步，而这种错误不抛异常、只在进度数字上表现成「跳格」，
 * 事后无法从日志复现。CAS 让「没抢到」变成可观测的 0 行更新。
 *
 * <p><b>SQL 写成 {@code static final} 常量：</b>与 {@code JdbcEtlTaskStore} 同一理由——
 * 让「WHERE 里的守卫条件被误删」这件事能被单测拦住。它被删掉时功能不会立刻报错，
 * 只会在并发或重启场景下偶发「一个任务被推进两次」/「僵尸行永不清除」。
 *
 * <p><b>为什么 schema 名走 {@code {schema}} 占位符：</b>README 铁律 1 要求
 * 代码内不得出现 schema 名，而它本就是配置项
 * （{@code datasources.research.schemas.research}）。
 */
@Service
public class PackTaskStore {

    private static final Logger log = LoggerFactory.getLogger(PackTaskStore.class);

    /**
     * {@code last_error} 的**字符数**截断上限，与 MySQL 侧列宽一致（2000）。
     *
     * <p>超长会让 UPDATE 直接失败，而失败的那条恰是「为什么标 failed」——
     * 于是任务永远卡在 building，界面还显示「生成中」。
     *
     * <p><b>注意这个数字的量纲是「字符」，而列宽的量纲依方言而变：</b>
     * MySQL 侧 {@code VARCHAR(2000)} 按字符计（utf8mb4 下 2000 汉字完全装得下）；
     * DM8 侧本实例 {@code LENGTH_IN_CHAR=0}（按字节计），故 dm 版 022 的列宽
     * 必须是 2000 × 3 = 6000（见该 DDL 的注释与 {@code docs/事实层与DQ列契约.md}）。
     * 若两侧都写 2000，那么 {@code truncate()} 是**按字符数**截的，而库是按**字节数**
     * 收的 —— 防护函数与被防的东西不在同一量纲，任何超过 666 汉字的失败原因
     * 都会在 B 院让 UPDATE 抛错、任务永久卡在 building。
     * 这条无法在本项目的假库测试里发现（它不模拟长度，见 {@code FakePackDb} 的类注释），
     * 只能靠 {@code PackTaskStoreTest.lastErrorWidthFitsChineseText} 解析两版 DDL 去守。
     */
    static final int LAST_ERROR_MAX = 2000;

    /**
     * 心跳判定失联的阈值（秒）。
     *
     * <p><b>为什么是 60 秒：</b>正常出包全程 40 秒左右，单件产物最长的是字典 CSV
     * 序列化（约 1 秒量级）。取 60 秒意味着「一次心跳都没刷到」才判失联，
     * 不会因为某件产物慢一点就误报；同时也不会让用户对着一个死任务干等数分钟。
     *
     * <p><b>这里只留一份：</b>架构文档把常量集中在构建器里，但心跳判定发生在
     * 任务存储与接口两侧，两边各写一个字面量迟早漂移——而漂移的后果是
     * 「同一个任务在列表里失联、在详情页不失联」。
     */
    public static final int HEARTBEAT_STALE_SECONDS = 60;

    /** 列表默认取最近多少条。分页属后续任务（架构 §17.6），本版固定 50 */
    static final int LIST_LIMIT = 50;

    /**
     * 启动清理时「必死」的状态集合。
     *
     * <p><b>由 {@link PackStatus#activeCodesSql()} 派生，而不是手写字符串。</b>
     * 原先是手写的 {@code "'queued', 'checking', 'building'"}，它与
     * {@code PackStatus.active()} 构成两个独立的真相来源。两者一旦漂移，
     * 失效方式极隐蔽：清理按手写集合走、界面「生成中」按枚举走，
     * 落在差集里的那个状态会被<b>两边都当成正常</b>——它永远显示「生成中」，
     * 而线程早已随进程消失，且没有任何现场信号指向这个矛盾。
     * 派生之后「新增活动态忘了改这里」在物理上不可能发生。
     *
     * <p>它同时被 {@code SQL_MARK_FAILED} / {@code SQL_ZOMBIE_IDS} /
     * {@code SQL_KILL_ZOMBIE} 三条语句共用：SELECT 侧与 UPDATE 侧的活动态集合
     * 由此必须同源（{@code PackTaskStoreTest} 里有逐字比对守卫）。
     */
    static final String ACTIVE_STATUSES = PackStatus.activeCodesSql();

    private static final String SCHEMA_PLACEHOLDER = "{schema}";

    /** 任务行读取用的列清单，{@code find} 与 {@code list} 共用，避免两处字段顺序错位 */
    private static final String COLUMNS =
            "id, dataset_code, filter_json, extra_figures_json, group_key, pack_id, export_code, fingerprint, "
                    + "recipient, purpose, run_status, done_count, total_count, file_count, "
                    + "file_size, zip_path, heartbeat_time, last_error, export_by, export_ip, "
                    + "create_time ";

    /**
     * 登记一个出包任务。
     *
     * <p>{@code total_count} 显式写入调用方传入的 {@code totalFiles}，不靠 DDL 的
     * {@code DEFAULT 24}。<b>为什么：</b>DDL 的默认值是一份独立的「24」，
     * 而包内文件总数唯一的真相来源是构建器的常量（{@code PackBuilder.FILE_TOTAL}）。
     * 若这里依赖默认值，改了构建器而忘改 DDL 会出现「进度显示 24、实际产出 22」——
     * 而两者的差值在界面上看不出来。DDL 里的 {@code DEFAULT 24} 因此只作为
     * 「有人绕过本类直接 INSERT」时的安全网，不是真相来源。
     *
     * <p><b>{@code heartbeat_time} 必须在 INSERT 时写入 {@code now}。</b>
     * 不写它时该列为 NULL，而 {@link PackTaskRow#staleAt} 对 NULL 心跳返回 true
     * （见那里「不许声称在跑」的保守判据）。两条叠起来的后果是：
     * <b>每一个刚登记的 queued 任务，落库那一刻就已经是「已失联」</b>。
     * 单线程池串行排队让这在两人以上同时出包时成为常态——第 2 个任务排队 40 秒，
     * 整段心跳为 NULL，页面从一开始就显示「生成中（已失联）」并给出「重新生成」；
     * 用户点了又生成一行、又排队，级联。
     * 故 <b>queued 也算一次心跳</b>：在队列里等着也是活着，它与「线程死了」是两件事。
     */
    static final String SQL_CREATE =
            "INSERT INTO " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "(dataset_code, filter_json, extra_figures_json, group_key, export_code, recipient, purpose, "
                    + " pack_note, run_status, done_count, total_count, file_count, file_size, "
                    + " export_by, export_ip, del_flag, create_by, create_time, update_time, "
                    + " heartbeat_time) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'queued', 0, ?, 0, 0, ?, ?, '0', ?, ?, ?, ?)";

    /**
     * 取回刚插入行的 id。
     *
     * <p><b>为什么需要这条兜底：</b>MySQL/MariaDB 与 DM8 都能返回自增键，但
     * 两家的驱动在「批量/多值 INSERT」与某些连接参数下会给出空结果集。
     * 拿不到 id 时任务就无法被 submit，用户会看到一个永远 queued 的任务。
     * 故失败时按 {@code export_code} 反查。
     *
     * <p><b>【{@code MAX(id)} 不串行的唯一性来源是 DDL 约束，不是编码器不碰撞】</b>
     * 唯一性来自 022 表上的 {@code uq_research_pack_task_export} 唯一约束 ——
     * <b>不是</b>「编码器保证同毫秒内不重复」。编码器（{@code yyyyMMddHHmmssSSS}
     * + 3 位序号）只是<b>尽力而为</b>：并发一高，同毫秒内的序号可能用尽或重入，
     * 碰撞是概率问题而不是「不会发生」。
     * 编码器负责把碰撞概率压到接近 0，约束负责把「接近」变成「不可能」——
     * <b>两者缺一，{@code MAX(id)} 就会串到同 {@code export_code} 的另一行</b>：
     * 没有约束时重号会静默写进两行，而本方法读到较大的那个 id，
     * 于是两个任务行共享一个 export_code，审计 join 出重复记录才暴露。
     */
    static final String SQL_ID_BY_EXPORT_CODE =
            "SELECT MAX(id) FROM " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "WHERE export_code = ?";

    /** queued → checking 的 CAS。改动这里等于去掉「同一任务不能被推进两次」的保证 */
    static final String SQL_CLAIM =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "SET run_status = 'checking', heartbeat_time = ?, update_time = ? "
                    + "WHERE id = ? AND run_status = 'queued' AND del_flag = '0'";

    /** checking → building，同时写入预期文件总数 */
    static final String SQL_MARK_BUILDING =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "SET run_status = 'building', total_count = ?, heartbeat_time = ?, "
                    + "    update_time = ? "
                    + "WHERE id = ? AND run_status = 'checking' AND del_flag = '0'";

    /**
     * 逐件刷新进度与心跳。
     *
     * <p>只允许从 building 更新：checking 阶段确件数没有意义，
     * 若允许它写入，界面会出现「校验还没完但已经 6/24」。
     *
     * <p><b>【这里刻意不写 {@code total_count}】</b>{@code total_count} 的权威值只在
     * {@link #SQL_MARK_BUILDING} 写一次，之后不变。本条语句若也写它，同一个「24」
     * 就有了第二个写入点，而两个写入点的失效方式不同：
     * <ul>
     *   <li>{@code markBuilding} 漏传 → 界面显示 {@code 0/0}（一眼可见）；</li>
     *   <li>{@code progress} 漏传/传错 → 界面显示 {@code 18/0}，而 {@code done_count}
     *       看起来是正常的，这个 0 会被读成「还没开始算总数」。</li>
     * </ul>
     * <b>更糟的是它会把 {@code total_count} 的漂移掩盖掉：</b>若构建器常量从 24 改成 22，
     * 而 {@code progress} 的调用方还传着 24，本条语句就会把 24 一直刷回去；
     * 而 {@code SQL_MARK_READY} 的 {@code done_count = total_count} 用的是被刷过的 24
     * ⇒ 校验按 22 数缺件、界面按 24 显示进度，两边都对不上却都不报错。
     * 故本语句只写「已产出多少」（{@code done_count}），不写「应该产出多少」。
     */
    static final String SQL_PROGRESS =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "SET done_count = ?, heartbeat_time = ?, update_time = ? "
                    + "WHERE id = ? AND run_status = 'building' AND del_flag = '0'";

    /**
     * building → ready，落到终态并记录产物身份。
     *
     * <p>只从 building 前进：若允许从 failed 改 ready，一条已明确失败的任务
     * 会被后来的某次写回「救活」，而它对应的 ZIP 未必存在——用户点下载会拿到 410。
     */
    static final String SQL_MARK_READY =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "SET run_status = 'ready', pack_id = ?, fingerprint = ?, zip_path = ?, "
                    + "    file_count = ?, file_size = ?, done_count = total_count, "
                    + "    heartbeat_time = ?, update_time = ?, last_error = NULL "
                    + "WHERE id = ? AND run_status = 'building' AND del_flag = '0'";

    /**
     * 只刷心跳（不动进度）。
     *
     * <p>checking 阶段一件「文件」都不产出，故没有 {@code progress} 可调；
     * 那一段（12 次 COUNT + 5 万行 Table 1 + 10,672 项字典）是全程最长的，
     * 没有这条语句时它一行心跳都不写。
     */
    static final String SQL_HEARTBEAT =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "SET heartbeat_time = ?, update_time = ? "
                    + "WHERE id = ? AND run_status IN (" + ACTIVE_STATUSES + ") "
                    + "  AND del_flag = '0'";

    /**
     * 任意活动态 → failed。
     *
     * <p><b>为什么守卫是 {@code IN (活动态)} 而不是某个具体状态：</b>
     * 失败可能发生在 queued（提交前的参数校验）、checking（校验 FAIL）
     * 与 building（渲染/落盘失败）三个位置。写死单一前置状态会让另外两处的
     * 失败更新变成 0 行，任务就卡在原地，而界面继续显示「生成中」。
     */
    static final String SQL_MARK_FAILED =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "SET run_status = 'failed', last_error = ?, heartbeat_time = ?, "
                    + "    update_time = ? "
                    + "WHERE id = ? AND run_status IN (" + ACTIVE_STATUSES + ") "
                    + "  AND del_flag = '0'";

    /**
     * 启动清理：找出所有「残留的活动态行」。
     *
     * <p><b>判据里没有任何时间条件，这是刻意的。</b>服务重启后内存里的线程池
     * 一定是空的，任何 queued/checking/building 都是死行——不存在「刚启动
     * 但确实有一个任务正在跑、心跳还很新」这种情形。若按「心跳超过 N 分钟」
     * 去清，重启后心跳还新的那些行会被漏掉，它们会永远显示「生成中」，
     * 而这正是硬约束「不允许界面显示生成中而实际什么都没在跑」要消灭的形态。
     */
    static final String SQL_ZOMBIE_IDS =
            "SELECT id FROM " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "WHERE del_flag = '0' AND run_status IN (" + ACTIVE_STATUSES + ") "
                    + "ORDER BY id";

    /**
     * 逐行判死。
     *
     * <p><b>为什么不做一条大 {@code UPDATE ... WHERE run_status IN (...)}：</b>
     * 两个理由，都来自现场需要而非风格偏好。① 需要逐行留下 id 日志，
     * 运维才能回答「我昨天那个包为什么没了」——一条批量 UPDATE 只能给出条数；
     * ② 架构文档 §17.3 明确「{@code UPDATE … WHERE run_status IN (…)} 需在 DM8
     * 实测一次」，而 SELECT 索引查询 + 单主键定位更新是两院方言都最保守的形态，
     * 没有未验证的组合。多出的往返次数在这里是启动期一次性、且只针对死行。
     *
     * <p>守卫仍保留 {@code run_status IN (活动态)}：SELECT 与 UPDATE 之间
     * 若有并发推进（同进程内不可能，将来多实例则可能），CAS 保证不误伤。
     */
    static final String SQL_KILL_ZOMBIE =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "SET run_status = 'failed', last_error = ?, heartbeat_time = ?, "
                    + "    update_time = ? "
                    + "WHERE id = ? AND run_status IN (" + ACTIVE_STATUSES + ") "
                    + "  AND del_flag = '0'";

    /** 单行读取；{@code isStale} 与详情接口都走它 */
    static final String SQL_FIND =
            "SELECT " + COLUMNS + "FROM " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "WHERE id = ? AND del_flag = '0'";

    /**
     * 列表查询的两条形态。
     *
     * <p><b>为什么「看全部」与「只看自己」是两个常量而不是拼一个可选片段：</b>
     * 账号过滤是权限边界，拼接式写法一旦在某个分支漏掉 {@code export_by}，
     * 研究者就会在列表里看到别人的出包记录（含接收方与用途）。
     * 两个独立常量让「哪条 SQL 没有账号条件」在代码评审时一眼可见。
     */
    static final String SQL_LIST_ALL =
            "SELECT " + COLUMNS + "FROM " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "WHERE del_flag = '0' "
                    + "ORDER BY create_time DESC, id DESC";

    static final String SQL_LIST_MINE =
            "SELECT " + COLUMNS + "FROM " + SCHEMA_PLACEHOLDER + ".research_pack_task "
                    + "WHERE del_flag = '0' AND export_by = ? "
                    + "ORDER BY create_time DESC, id DESC";

    private final DataSourceRegistry registry;

    /** 按配置填好 schema 名的最终 SQL，构造时替换一次 */
    private final String sqlCreate;
    private final String sqlIdByExportCode;
    private final String sqlClaim;
    private final String sqlMarkBuilding;
    private final String sqlProgress;
    private final String sqlMarkReady;
    private final String sqlHeartbeat;
    private final String sqlMarkFailed;
    private final String sqlZombieIds;
    private final String sqlKillZombie;
    private final String sqlFind;
    private final String sqlListAll;
    private final String sqlListMine;

    public PackTaskStore(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        String schema = props.getResearch().getSchemas().getResearch();
        if (schema == null || schema.isBlank()) {
            // 空值留到执行期会变成 "{schema}.research_pack_task" 这样的语法错误，
            // 报错信息完全不指向「配置少填了一项」
            throw new IllegalStateException(
                    "datasources.research.schemas.research 未配置，无法定位研究包任务表");
        }
        this.sqlCreate = bind(schema, SQL_CREATE);
        this.sqlIdByExportCode = bind(schema, SQL_ID_BY_EXPORT_CODE);
        this.sqlClaim = bind(schema, SQL_CLAIM);
        this.sqlMarkBuilding = bind(schema, SQL_MARK_BUILDING);
        this.sqlProgress = bind(schema, SQL_PROGRESS);
        this.sqlMarkReady = bind(schema, SQL_MARK_READY);
        this.sqlHeartbeat = bind(schema, SQL_HEARTBEAT);
        this.sqlMarkFailed = bind(schema, SQL_MARK_FAILED);
        this.sqlZombieIds = bind(schema, SQL_ZOMBIE_IDS);
        this.sqlKillZombie = bind(schema, SQL_KILL_ZOMBIE);
        this.sqlFind = bind(schema, SQL_FIND);
        this.sqlListAll = bind(schema, SQL_LIST_ALL);
        this.sqlListMine = bind(schema, SQL_LIST_MINE);
    }

    /** 把模板里的 schema 占位符换成实际值 */
    static String bind(String schema, String template) {
        return template.replace(SCHEMA_PLACEHOLDER, schema);
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /**
     * 登记一个任务并返回其 id。
     *
     * <p>入参是 {@link PackSpec} 而不是逐字段：任务行要写下的正是「一次出包的输入快照」，
     * 拆成 9 个位置参数会让调用点出现一长串同类型字符串，漏填一处不会报错，
     * 只会让某个字段静默为 null（例如 {@code purpose} 为空，审计行就无法回答「给了谁」）。
     *
     * <p>接收方与用途的必填校验在 {@link PackSpec#auditable()} 与
     * {@code research_export.recipient/purpose NOT NULL} 两处同时成立：
     * 前者给出可读的拒绝理由，后者是最后的兜底。
     *
     * @param spec       出包输入快照
     * @param exportCode 审计批次号，由既有编码器生成；同一任务的重生成必须换新值
     * @param totalFiles 预期文件总数（由构建器常量传入，见 {@link #SQL_CREATE} 的注释）
     * @return 新任务的主键
     */
    public long create(PackSpec spec, String exportCode, int totalFiles) {
        if (spec == null) {
            throw new IllegalArgumentException("PackSpec 不能为空");
        }
        if (!spec.auditable()) {
            // 与 research_export 同一纪律：允许留空等于让审计退化成事后无法回答「给了谁」
            throw new IllegalArgumentException(
                    "必须填写数据接收方与用途（导出的审计依据）");
        }
        requireText(exportCode, "export_code");
        requireText(spec.datasetCode(), "dataset_code");
        if (totalFiles <= 0) {
            throw new IllegalArgumentException("totalFiles 必须为正数，否则进度条永远显示 0/0");
        }

        Instant now = Instant.now();
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(sqlCreate,
                    Statement.RETURN_GENERATED_KEYS)) {
                int i = 1;
                ps.setString(i++, spec.datasetCode());
                ps.setString(i++, spec.filterJson());
                // 附加图规格与 filter_json 同一纪律：原文入库、重放不再向 HTTP 要。
                // 空规格写 NULL，升级前的老任务行与该形态完全一致
                ps.setString(i++, PackExtraFigures.toJson(spec.extraFigureSpecs()));
                ps.setString(i++, spec.groupKey());
                ps.setString(i++, exportCode);
                ps.setString(i++, spec.recipient());
                ps.setString(i++, spec.purpose());
                ps.setString(i++, spec.note());
                ps.setInt(i++, totalFiles);
                ps.setString(i++, spec.user());
                ps.setString(i++, spec.ip());
                ps.setString(i++, spec.user());
                ps.setTimestamp(i++, Timestamp.from(now));
                ps.setTimestamp(i++, Timestamp.from(now));
                // 第 15 个参数：heartbeat_time。理由见 SQL_CREATE 的注释——
                // 不写它，这一行从落库那一刻就 stale
                ps.setTimestamp(i, Timestamp.from(now));
                ps.executeUpdate();

                Long fromKeys = generatedKey(ps);
                if (fromKeys != null) {
                    return fromKeys;
                }
            }
            Long byCode = idByExportCode(c, exportCode);
            if (byCode == null) {
                throw new IllegalStateException(
                        "任务已登记但取不到主键（export_code=" + exportCode
                                + "）：取不到 id 就无法提交执行，任务会永远停在 queued");
            }
            return byCode;
        } catch (SQLException e) {
            throw new IllegalStateException("登记出包任务失败: " + e.getMessage(), e);
        }
    }

    /**
     * 领取任务：{@code queued → checking} 的 CAS。
     *
     * @return true 表示本次抢到；false 表示已被领取或状态不符（不抛异常——
     *         「没抢到」是正常竞态，抛错会让调用方在重试里打转）
     */
    public boolean claim(long taskId) {
        Instant now = Instant.now();
        return update(sqlClaim, taskId, ps -> {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setLong(3, taskId);
        }, "领取出包任务");
    }

    /**
     * 置为 checking，忽略「是否抢到」。
     *
     * <p>{@link #claim} 的语义别名：编排层进入取数阶段时只需要「把状态推进到
     * checking」，不关心 CAS 的返回值（它会紧接着自行判断任务是否真的归自己推进）。
     * 提供两个入口是因为两处的意图不同——一个在问「抢到了没有」，
     * 另一个在说「现在开始校验了」。若合并成一个，编排层就会被迫接收一个
     * 与自己无关的布尔值，并在两处写下互相矛盾的注释。
     *
     * <p><b>注意它不是幂等的：</b>只有 {@code queued} 才能转 {@code checking}，
     * 已处于 checking 时调用返回 0 行（不抛异常）。
     */
    public void markChecking(long taskId) {
        claim(taskId);
    }

    /**
     * {@code checking → building}，写入预期文件总数。
     *
     * <p><b>影响 0 行时抛 {@link PackBuildException}，不再静默丢弃返回值。</b>
     * 这里与 {@link #claim} 的语义恰好相反，必须分开看：
     * <ul>
     *   <li>{@code claim} 的 0 行 = 别人抢先了，我退让即可 → 良性，返回 false；</li>
     *   <li>终态/中间态推进的 0 行 = <b>这一行已被判死</b>（被启动清理标 failed、
     *       或被人为软删）→ 继续出包的全部动作都不再受控。</li>
     * </ul>
     *
     * <p>静默的后果链（每一环都已在现场发生过一次）：行被判死 → 本方法静默 0 行
     * → 继续构建 24 件 → ZIP 落盘 → 审计行写入 {@code research_export}
     * （记成一次<b>真实外发</b>）→ {@code markReady} 静默 0 行 → 任务行显示
     * {@code failed}「进程重启，任务中断」。用户看到的是「磁盘上一个包、
     * 审计表一次外发、界面上一个失败任务」。
     * 核心不变量是「宁可不出包，不可出残包或错包」，而这里产出的是
     * <b>「出了包但对外宣称没出」——比残包更难处置，因为审计已经记了外发，撤不回来</b>。
     *
     * @param total 预期文件数（24）。由调用方从构建器的常量传入，
     *              本类不复制这个数字——两处各写一份必然漂移
     * @throws PackBuildException 该行已不在 checking（已被判死）
     */
    public void markBuilding(long taskId, int total) {
        Instant now = Instant.now();
        boolean ok = update(sqlMarkBuilding, taskId, ps -> {
            ps.setInt(1, total);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setTimestamp(3, Timestamp.from(now));
            ps.setLong(4, taskId);
        }, "置出包任务为 building");
        requireAlive(taskId, ok, "置为 building");
    }

    /**
     * 刷新进度与心跳。
     *
     * <p><b>心跳与进度合在同一条 UPDATE 里：</b>分成两条会在「进度写了、心跳没写」
     * 的中断点留下「进度在动但被判失联」的矛盾状态，而这两列本就是同一件事
     * （这一件产物确实产出完了）的两个侧面。
     *
     * <p><b>签名只有 {@code done}，没有 {@code total}：</b>预期总数由
     * {@link #markBuilding} 定一次、之后不变（理由见 {@link #SQL_PROGRESS}）。
     * 保留一个 {@code total} 参数等于给调用方一个「顺手把总数也写一下」的机会，
     * 而那个机会一旦被用上，{@code total_count} 就有了第二个写入点。
     * 接口上不存在的参数，比注释里「请不要传错」更难违反。
     *
     * <p><b>0 行致命</b>（理由见 {@link #markBuilding}）：进度写不进去说明
     * 这一行已不归本进程推进，继续产出只会得到一份不受控的包。
     *
     * @param done 已产出文件数
     * @throws PackBuildException 该行已不在 building（已被判死）
     */
    public void progress(long taskId, int done) {
        Instant now = Instant.now();
        boolean ok = update(sqlProgress, taskId, ps -> {
            ps.setInt(1, done);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setTimestamp(3, Timestamp.from(now));
            ps.setLong(4, taskId);
        }, "刷新出包进度");
        requireAlive(taskId, ok, "刷新进度 " + done);
    }

    /**
     * 落终态 ready。
     *
     * <p><b>0 行时必须删掉已落盘的 ZIP 并抛出，不得只留一行 warn。</b>
     * 原实现注释写「属于安全方向」——这句话对「任务不会被误标成成功」成立，
     * 但对「磁盘上多了一个没人认领的 ZIP」不成立：那份 ZIP 会被用户从
     * {@code runtime/packs/} 里找到并当作正式产出用，而审计表里没有它。
     * 故 0 行时先把 ZIP 删掉（尽力而为，删不掉也要留 error 日志），再抛出中止。
     *
     * <p><b>本类不写审计</b>：审计行由编排层在同一事务段内写，顺序必须是
     * 「markReady 成功之后」；本方法抛出的异常会被 {@code PackWorker.runQuietly}
     * 转成 {@code last_error}，从而保证「审计已记外发但界面说失败」不会发生。
     *
     * @param packId      内容身份（{@code pk}+指纹前 12 位），同一快照两次出包相同
     * @param fingerprint 计算指纹完整值，供「先比指纹再比哈希」的两步判据使用
     * @param zipPath     磁盘路径；路径失效不等于任务失效，未命中走重生成
     * @param fileCount   包内实际文件数（24）
     * @param fileSize    ZIP 字节数
     * @throws PackBuildException 该行已不在 building（已被判死）
     */
    public void markReady(long taskId, String packId, String fingerprint, String zipPath,
                          int fileCount, long fileSize) {
        Instant now = Instant.now();
        boolean ok = update(sqlMarkReady, taskId, ps -> {
            ps.setString(1, packId);
            ps.setString(2, fingerprint);
            ps.setString(3, zipPath);
            ps.setInt(4, fileCount);
            ps.setLong(5, fileSize);
            ps.setTimestamp(6, Timestamp.from(now));
            ps.setTimestamp(7, Timestamp.from(now));
            ps.setLong(8, taskId);
        }, "置出包任务为 ready");
        if (!ok) {
            discardZip(taskId, zipPath);
            throw aborted(taskId, "置为 ready（任务已被判死，已删除已落盘的 ZIP）");
        }
    }

    /**
     * 只刷心跳，不动进度。
     *
     * <p><b>为什么需要单独一条：</b>checking 阶段（全量取数）是全程最长的一段——
     * 12 次 COUNT + 5 万行 Table 1 + 10,672 项字典，中间一件「文件」都没产出，
     * 故没有 {@link #progress} 可调。若这一段没有任何心跳写入，单独超过 60 秒时
     * <b>真正在跑的第一个任务也会被界面判成「已失联」</b>，用户点「重新生成」
     * 就会再排一个任务，而原来那个还在跑。这正是心跳机制要防的现象。
     *
     * <p><b>【调用契约 —— 编排层（PackService）必须照此调用，否则本条语句等于没写】</b>
     * <ol>
     *   <li>{@code claim()} 之后立刻调一次；</li>
     *   <li>全量取数（12 次 COUNT + 5 万行 Table 1 + 10,672 项字典）开始前调一次，
     *       结束后、{@code markBuilding()} 之前再调一次；</li>
     *   <li><b>组装 24 件期间必须逐件（或每 N 件）调一次</b>——或者改用
     *       {@link #progress(long, int)}，它同时写 {@code done_count} 与心跳。
     *       这一段与取数段是<b>两个独立的静默期</b>，必须先承认这一点：24 件里有
     *       12 件是三图 × 四格式的渲染，加 10,672 行字典 CSV、Table 1 两件、
     *       STROBE 三件。按「单件最长约 1 秒」的量级，整段仍是十几到二十几秒，
     *       而 60 秒阈值会在这里再被判一次失联。若整段只在 {@code build()} 返回后写
     *       一次心跳，就重新造出了本轮正在修的缺陷，只是换到了 building 阶段。</li>
     * </ol>
     * <p><b>删掉的一条旧契约（此处留痕，防后来人凭记忆加上）：</b>本文曾写
     * 「取数若分成若干段，每段之间也调一次」。<b>那条不可实现</b>——
     * {@code PackService.Engine.fetch} 的契约是「一个任务只允许调用一次」的<b>原子</b>
     * 取数（该接口注释原文），编排层拿不到「段」这个粒度，故无从在段间插心跳。
     * 真正的问题不是「段间要插」，而是「这一段整体有多长」：它只能靠
     * {@code fetch()} 前后各一次心跳兜住，而兜不住的场景（单次取数本身就超过 60 秒）
     * <b>没有任何心跳能救</b>——那时该改的是取数本身或阈值，不是多插几个
     * {@code heartbeat()} 调用。把不可实现的契约留在 Javadoc 里，会让实现者
     * 以为「照做就对了」，而他做不到。
     *
     * <p>这条之所以写在这里而不是只写在任务书里：{@code heartbeat()} 是个「不被调用
     * 也不报错」的方法，漏调的症状是「任务在正常跑却被判失联」，与「代码写错」
     * 长得完全一样，且只在慢库/大数据集上出现。
     *
     * <p>守卫用 {@code IN (活动态)} 而非某单一状态：checking 阶段之前可能还没
     * 走完 claim（queued），之后可能已进 building；三态都算活着。
     *
     * @throws PackBuildException 该行已不在任何活动态（已被判死）
     */
    public void heartbeat(long taskId) {
        Instant now = Instant.now();
        boolean ok = update(sqlHeartbeat, taskId, ps -> {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setLong(3, taskId);
        }, "刷新出包任务心跳");
        requireAlive(taskId, ok, "刷新心跳");
    }

    /**
     * 落终态 failed 并写明原因。
     *
     * <p><b>原因必须具体到「哪一步、为什么」：</b>页面只显示这一列，
     * 不显示栈。写「出包失败」等于让用户在没有信息的情况下重试同一操作。
     */
    public void markFailed(long taskId, String reason) {
        Instant now = Instant.now();
        String why = truncate(reason == null || reason.isBlank() ? "出包失败（未给出原因）" : reason);
        update(sqlMarkFailed, taskId, ps -> {
            ps.setString(1, why);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setTimestamp(3, Timestamp.from(now));
            ps.setLong(4, taskId);
        }, "置出包任务为 failed");
    }

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    /** 按 id 读取。非本账号或不存在都返回 empty，由控制器统一转 404 */
    public Optional<PackTaskRow> find(long taskId) {
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sqlFind)) {
            ps.setLong(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取出包任务失败: " + e.getMessage(), e);
        }
    }

    /**
     * 按数据集编码反查所属课题。
     *
     * <p><b>为什么放在这里而不是 PackService：</b>{@code research_dataset} 是本 store
     * 已在读的库（{@link #registry} 指向科研库），再在 PackService 里注入一个数据源
     * 只会多一条连接路径。出包任务行的 {@link PackTaskRow} 里没有课题字段——
     * 任务表只记 datasetCode——所以只能回查。
     *
     * <p><b>为什么不抛异常：</b>调用方是发通知用的「锦上添花」属性，
     * 查不到就该降级（通知退到 {@code @admins}），不该让一次成功的出包变成失败。
     * 表不存在（未执行 015）、行已删、project_code 为 NULL 一律返回 empty。
     *
     * @param datasetCode 数据集编码；空值直接返回 empty
     * @return 所属课题编码；查不到为 empty
     */
    public Optional<String> projectCodeOf(String datasetCode) {
        if (datasetCode == null || datasetCode.isBlank()) {
            return Optional.empty();
        }
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT project_code FROM research_dataset"
                     + " WHERE dataset_code = ? AND del_flag = '0'")) {
            ps.setString(1, datasetCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                String code = rs.getString(1);
                return (code == null || code.isBlank()) ? Optional.empty() : Optional.of(code);
            }
        } catch (SQLException e) {
            log.warn("反查数据集所属课题失败（不影响出包）: datasetCode={}，{}", datasetCode, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 任务列表，按创建时间倒序取最近 {@value #LIST_LIMIT} 条。
     *
     * <p><b>账号过滤是权限边界，不是便利功能：</b>{@code RESEARCHER} 只能看到
     * 自己发起的任务（接收方与用途属于外发信息）；{@code ADMIN} 可看全部。
     * 传入 {@code scope=all} 而 {@code admin=false} 时明确抛错而不是静默降级——
     * 静默降级会让调用方以为「看的是全部」，从而在界面上给出错误的范围声明。
     *
     * @param scope mine | all
     * @param user  当前账号；scope=mine 时必填
     * @param admin 是否管理员
     */
    public List<PackTaskRow> list(String scope, String user, boolean admin) {
        boolean all = "all".equalsIgnoreCase(scope == null ? "" : scope.trim());
        if (all && !admin) {
            throw new IllegalArgumentException(
                    "scope=all 需要管理员权限；研究者只能看自己的出包任务");
        }
        if (!all && (user == null || user.isBlank())) {
            throw new IllegalArgumentException("scope=mine 需要当前账号，否则无法过滤");
        }

        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection()) {
            String sql = all ? sqlListAll : sqlListMine;
            // 两个方言的「限 N 行」不同（LIMIT / ROWNUM），必须按连接方言选，
            // 不能写死 LIMIT——B 院是 DM8，写死会直接语法错误
            sql = QueryDialect.limit(sql, LIST_LIMIT, QueryDialect.isMysql(c));

            try (PreparedStatement ps = c.prepareStatement(sql)) {
                if (!all) {
                    ps.setString(1, user);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<PackTaskRow> out = new ArrayList<>();
                    while (rs.next()) {
                        out.add(readRow(rs));
                    }
                    return out;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询出包任务列表失败: " + e.getMessage(), e);
        }
    }

    /**
     * 该任务是否已「失联」——活动态但心跳超过 {@value #HEARTBEAT_STALE_SECONDS} 秒未更新。
     *
     * <p><b>这是「界面不许显示生成中而实际没在跑」的第二道防线：</b>
     * 第一道是启动时的僵尸清理，第三道是 {@code workerAlive}。
     * 少这一道时，运行中进程里线程意外死掉（未被 catch 到的 Error、
     * 线程池被外部 shutdown）的任务会永远显示「生成中」。
     *
     * <p>心跳为 NULL 的活动态行判为 stale：它说明这行从未被真正推进过
     * （或心跳列被写坏）。按「不许声称在跑」的方向保守判定。
     */
    public boolean isStale(long taskId) {
        return find(taskId).map(row -> row.staleAt(Instant.now(), HEARTBEAT_STALE_SECONDS))
                .orElse(false);
    }

    // ------------------------------------------------------------------
    // 僵尸回收
    // ------------------------------------------------------------------

    /**
     * 启动时把所有残留的活动态任务判死。
     *
     * <p><b>为什么一律标 failed 而不「续跑」：</b>包构建不可幂等续——
     * 已产出的 18 件在内存 Map 里，随进程消失；续跑必须重取全量数，等于重出。
     * {@code job_etl_task} 那套租约续跑是为「夜间无人值守」，而出包是用户在场的
     * 在线动作，重出一次 40 秒是最便宜的处置。
     *
     * <p>因此判据里没有时间条件：重启后内存线程池一定是空的，
     * 任何 queued/checking/building 都是死行（见 {@link #SQL_ZOMBIE_IDS}）。
     *
     * @return 被判死的条数；0 表示上次是干净退出
     */
    public int recoverZombies() {
        Instant now = Instant.now();
        String why = "进程重启，任务中断，请重新生成";
        DataSource ds = registry.getResearch();

        List<Long> ids = new ArrayList<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sqlZombieIds);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ids.add(rs.getLong(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询残留出包任务失败: " + e.getMessage(), e);
        }

        if (ids.isEmpty()) {
            return 0;
        }

        int killed = 0;
        try (Connection c = ds.getConnection()) {
            for (long id : ids) {
                try (PreparedStatement ps = c.prepareStatement(sqlKillZombie)) {
                    ps.setString(1, why);
                    ps.setTimestamp(2, Timestamp.from(now));
                    ps.setTimestamp(3, Timestamp.from(now));
                    ps.setLong(4, id);
                    if (ps.executeUpdate() == 1) {
                        killed++;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("清理残留出包任务失败: " + e.getMessage(), e);
        }

        // 逐 id 记录：用户问「我昨天那个包怎么没了」时，答案要能从日志里直接读到，
        // 而不是「有 3 条任务被清理」这种无法定位的数字
        log.warn("回收 {} 个进程重启导致的残留出包任务（{}），原因已写入 last_error",
                killed, ids);
        return killed;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** 一次带参数绑定的 UPDATE，返回是否影响 1 行 */
    private boolean update(String sql, long taskId, Binder binder, String what) {
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            binder.bind(ps);
            boolean ok = ps.executeUpdate() == 1;
            if (!ok) {
                // 0 行不是异常：CAS 没抢到（并发/状态已前进）是正常路径。
                // 留 debug 而不是 warn，避免高频进度更新时日志被刷满。
                // 注意：调用方分两类——claim 把它当良性结果返回 false，
                // 其余推进方法必须经 requireAlive() 把它升级成中止（理由见 markBuilding）
                log.debug("{} 未影响任何行（任务 {} 状态已变或已不属于本进程）", what, taskId);
            }
            return ok;
        } catch (SQLException e) {
            throw new IllegalStateException(what + "失败: " + e.getMessage(), e);
        }
    }

    /**
     * 把「推进 0 行」升级成中止。
     *
     * <p><b>为什么必须在推进成功之后才允许继续出包：</b>0 行意味着这一行的状态
     * 已不归本进程推进（被启动清理判死、被人为软删、或状态被外力改走）。
     * 此时继续构建会产出「磁盘上有包、审计记了一次外发、界面显示失败」的组合，
     * 而审计一旦写下就撤不回来——这比「不出包」严重得多。
     */
    private static void requireAlive(long taskId, boolean ok, String what) {
        if (!ok) {
            throw aborted(taskId, what);
        }
    }

    /** 统一的「任务已被判死」异常。文案要说明「已中止」而不是「失败了」 */
    private static PackBuildException aborted(long taskId, String what) {
        return new PackBuildException("taskAlive",
                "任务 " + taskId + " 已被判死（" + what + " 影响 0 行），已中止出包。"
                        + "继续构建会产出「磁盘上有包、审计已记外发、界面显示失败」的组合，"
                        + "而审计撤不回来。请重新生成", null);
    }

    /**
     * 删除已落盘的 ZIP（尽力而为）。
     *
     * <p><b>为什么删而不仅仅是「不给下载按钮」：</b>{@code runtime/packs/} 下的
     * 文件运维会手工清理/拷贝。一个「库里没有对应 ready 行」的 ZIP 会被当成
     * 正式产出取走，而审计表里查不到它——这正好是「出了包但对外宣称没出」
     * 的另一半。删不掉时留 error 日志（路径必须打出来，否则运维无从清理）。
     */
    private static void discardZip(long taskId, String zipPath) {
        if (zipPath == null || zipPath.isBlank()) {
            return;
        }
        try {
            Path p = Path.of(zipPath);
            if (Files.deleteIfExists(p)) {
                log.warn("出包任务 {} 已被判死，已删除落盘 ZIP {}", taskId, p);
            } else {
                log.warn("出包任务 {} 已被判死，ZIP 本就不存在（无需删除）: {}", taskId, p);
            }
        } catch (IOException | RuntimeException e) {
            log.error("出包任务 {} 已被判死，但 ZIP 删除失败，必须人工清理: {}（{}）",
                    taskId, zipPath, e.toString());
        }
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private Long generatedKey(PreparedStatement ps) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (keys != null && keys.next()) {
                long v = keys.getLong(1);
                // 无自增值的驱动会返回 0；0 不是合法主键（自增从 1 起），必须当「没拿到」
                if (!keys.wasNull() && v > 0) {
                    return v;
                }
            }
        }
        return null;
    }

    private Long idByExportCode(Connection c, String exportCode) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sqlIdByExportCode)) {
            ps.setString(1, exportCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long v = rs.getLong(1);
                return rs.wasNull() ? null : v;
            }
        }
    }

    private static PackTaskRow readRow(ResultSet rs) throws SQLException {
        Timestamp heartbeat = rs.getTimestamp("heartbeat_time");
        Timestamp created = rs.getTimestamp("create_time");
        return new PackTaskRow(
                rs.getLong("id"),
                rs.getString("dataset_code"),
                rs.getString("filter_json"),
                rs.getString("group_key"),
                rs.getString("pack_id"),
                rs.getString("export_code"),
                rs.getString("fingerprint"),
                rs.getString("recipient"),
                rs.getString("purpose"),
                PackStatus.from(rs.getString("run_status")),
                rs.getInt("done_count"),
                rs.getInt("total_count"),
                rs.getInt("file_count"),
                rs.getLong("file_size"),
                rs.getString("zip_path"),
                heartbeat == null ? null : heartbeat.toInstant(),
                rs.getString("last_error"),
                rs.getString("export_by"),
                rs.getString("export_ip"),
                created == null ? null : created.toInstant(),
                // NULL / 空串不在这一层丢弃：原样带到 PackTaskRow，由
                // PackExtraFigures.fromJson 统一归一成 List.of()，格式坏时明确拒绝重放
                rs.getString("extra_figures_json"));
    }

    private static void requireText(String v, String field) {
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空：空值会让审计行无法回答「给谁、为什么」");
        }
    }

    /** 截断到列宽，避免异常消息过长导致 UPDATE 失败（那会让任务永远卡在 building） */
    static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= LAST_ERROR_MAX ? s : s.substring(0, LAST_ERROR_MAX);
    }

    /**
     * 任务读模型。
     *
     * <p><b>为什么只带这些字段：</b>这些正是列表与详情两个响应需要的全部内容
     * （架构 §7 端点 4/5）。多带的字段不会有人用，而它们会在将来表结构变动时
     * 变成额外的迁移面。
     *
     * @param taskId        主键
     * @param datasetCode   数据集编码（裸编码，不带 {@code pack:} 前缀）
     * @param filterJson    原始条件文本，供详情页回显与重生成
     * @param groupKey      分组键
     * @param packId        内容身份；未到 ready 时为 null
     * @param exportCode    审计批次号
     * @param fingerprint   计算指纹完整值
     * @param recipient     接收方（外发审计依据）
     * @param purpose       用途（外发审计依据）
     * @param status        运行状态
     * @param doneCount     已产出文件数
     * @param totalCount    预期文件总数
     * @param fileCount     包内实际文件数
     * @param fileSize      ZIP 字节数；0 视为未回填，界面不得显示「0 B」
     * @param zipPath       ZIP 路径；未到 ready 或磁盘已清理时为 null
     * @param heartbeatTime 最近心跳
     * @param lastError     失败原因摘要
     * @param exportBy      发起人
     * @param exportIp      来源 IP
     * @param createTime    创建时间
     * @param extraFiguresJson 附加图规格的入库 JSON 原文；NULL/空串表示老任务，
     *                         重放时归一成空列表，走的仍是 24 件路径
     */
    public record PackTaskRow(long taskId, String datasetCode, String filterJson,
                              String groupKey, String packId, String exportCode,
                              String fingerprint, String recipient, String purpose,
                              PackStatus status, int doneCount, int totalCount,
                              int fileCount, long fileSize, String zipPath,
                              Instant heartbeatTime, String lastError,
                              String exportBy, String exportIp, Instant createTime,
                              String extraFiguresJson) {

        /**
         * 升级前的 19 参构造形态：没有附加图列，等价于该列为 NULL。
         * 保留它是为了让所有老调用点零改动，且老任务仍走 24 件路径。
         */
        public PackTaskRow(long taskId, String datasetCode, String filterJson,
                           String groupKey, String packId, String exportCode,
                           String fingerprint, String recipient, String purpose,
                           PackStatus status, int doneCount, int totalCount,
                           int fileCount, long fileSize, String zipPath,
                           Instant heartbeatTime, String lastError,
                           String exportBy, String exportIp, Instant createTime) {
            this(taskId, datasetCode, filterJson, groupKey, packId, exportCode,
                    fingerprint, recipient, purpose, status, doneCount, totalCount,
                    fileCount, fileSize, zipPath, heartbeatTime, lastError,
                    exportBy, exportIp, createTime, null);
        }

        /** 是否活动态（界面应显示「生成中」） */
        public boolean active() {
            return status != null && status.active();
        }

        /** 是否可下载：只有 ready 且已知路径才算 */
        public boolean downloadable() {
            return status == PackStatus.READY && zipPath != null && !zipPath.isBlank();
        }

        /**
         * 在给定时刻是否已失联。
         *
         * <p><b>为什么做成纯函数放在行模型上：</b>「失联」是本包最关键的一条
         * 界面语义，必须能用固定时钟单测，而不依赖真实心跳与 sleep。
         * 判据：活动态 + 心跳超过阈值（含心跳为 NULL 的情况，保守判失联）。
         *
         * @param now          当前时刻
         * @param staleSeconds 阈值秒数
         */
        public boolean staleAt(Instant now, long staleSeconds) {
            if (!active()) {
                // 终态没有「失联」概念：failed 已明确失败，ready 已交付
                return false;
            }
            if (heartbeatTime == null) {
                return true;
            }
            return Duration.between(heartbeatTime, now).getSeconds() > staleSeconds;
        }
    }
}
