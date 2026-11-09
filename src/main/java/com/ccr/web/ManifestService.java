package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.cohort.DerivedSnapshot;
import com.ccr.web.cohort.MetricRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据集快照 manifest：把「这一次构建用的是哪批数据、哪版算法、哪版代码」
 * 落成一条不可变证据。
 *
 * <p><b>这张表存在的唯一理由：论文被质疑时能自证。</b>
 * 已有 {@code research_dataset} 只记「框住了哪批人」，没记口径与环境。
 * 三年后重跑同一份 {@code filter_json}，结果不会一样——派生表被重算过、
 * 字典补过项、单位映射改过。那时无法回答审稿人的「请复现表 1」。
 *
 * <p><b>本类的第一原则是「取不到就说取不到」。</b>
 * 每一项证据都单独取证、单独判空；取不到时：
 * <ol>
 *   <li>该列写 {@code NULL}，<b>绝不填默认值或占位串</b>；</li>
 *   <li>把列名记入 {@code missing_evidence}；</li>
 *   <li>整体 {@code evidence_status} 置 {@code partial}。</li>
 * </ol>
 * 理由：留空能被读者看见并追问；编造的值会被当成事实写进论文方法学章节。
 * 「{@code git_commit} 写 unknown」尤其危险——它看起来像版本号，实际什么都不是。
 *
 * <p><b>为什么证据取不到不算构建失败：</b>数据集本身是可用的，
 * 缺的是「事后自证的材料」。因为缺材料就不许建数据集，等于让研究无法进行；
 * 正确做法是照建、但把缺口显式挂在数据集上，让导出与论文都能看见。
 *
 * <p><b>本类不认识任何具体指标。</b>算法版本按 {@link MetricRegistry} 逐项读取，
 * 新增指标自动进入 manifest，无需改这里。
 */
@Service
public class ManifestService {

    private static final Logger log = LoggerFactory.getLogger(ManifestService.class);

    /** 内容哈希算法。换算法（如改 sha512）须同步改库内旧值，故单列记录 */
    static final String HASH_ALGORITHM = "sha256";

    /** 宽表内容哈希的取值串接分隔符：用 \u001F（单元分隔符），避免与列值撞 */
    private static final String FIELD_SEP = "\u001F";
    private static final String ROW_SEP = "\u001E";

    /**
     * 队列口径三列的截断上限（{@code cohort_where_sql} / {@code cohort_params} /
     * {@code cohort_filter}，三列在 021 里都是 {@code TEXT}）。
     *
     * <p><b>为什么这三列必须与其余列分开定上限：</b>它们是<b>比对依据</b>。
     * 研究包要回答「本次出包的条件与数据集物化时的条件是不是同一条」，
     * 比的就是这三列的文本（见 PRD §6.2.1）。原先三列与
     * {@code hash_columns} / {@code source_watermark} / {@code load_batches} /
     * {@code algorithm_versions} 共用同一个 {@code 900}，而 900 这个数的
     * 原始理由写的是「日志里不宜过长」——<b>这三列根本不进日志</b>，
     * 进的是库表与 {@code manifest.csv}。上限被误用在列上，理由却是针对日志的。
     *
     * <p>后果不是「少几个字」：条件一旦超过 900 字符（三个指标各填上下限就
     * 已经 708 字符，加关键词必然超），manifest 存的是缺尾版本，
     * 包侧拿完整版去比就永远不等——表现为「条件选多了就出不了包，选少了能出」，
     * 而用户完全无法理解，会怀疑自己的数据（PRD §6.2.1 实测与论证）。
     *
     * <p>8000 的依据：实测 6 个评分条件的 WHERE 是 708 字符，
     * 约 11 倍余量；{@code TEXT} 容量足够；三列不进日志，放大没有副作用。
     */
    private static final int CLIP_COHORT_TEXT = 8000;

    /**
     * 告知性证据列的截断上限（{@code hash_columns(1000)} /
     * {@code algorithm_versions(1000)}）——900 是这两列的保守上界。
     *
     * <p><b>判据是「截断是否影响包内自洽」：</b>这类列是<b>告知性</b>的，
     * 读者看到被截断的串仍能追问「还有哪些」；而 {@code cohort_*} 三列是
     * <b>比对依据</b>，截断直接让比对失效。两类语义不同，上限不能共用。
     *
     * <p><b>本值必须小于 {@code hash_columns}(1000) 与
     * {@code algorithm_versions}(1000) 的列宽，改大前先改 DDL。</b>
     * 这条依赖关系必须写在常量旁边，而不是靠读 DDL 才发现：
     * 将来有人调到 1200 就会在<b>某个列特别多的数据集上</b>写库失败，
     * 而那天没人会想到是这行常量。
     */
    private static final int CLIP_SHORT_COL = 900;

    /**
     * 窄证据列的截断上限（{@code source_watermark(512)} / {@code load_batches(512)}）。
     *
     * <p><b>【为什么这一档必须单独存在，500 不是「保守一点的 900」】</b>
     * 这两列在 021 里是 {@code VARCHAR(512)}，而先前它们与
     * {@code hash_columns(1000)} 共用同一个 900。那意味着<b>只要水位串超过 512、
     * 又不到 900，截断根本不会发生</b>——整行 INSERT 直接抛
     * {@code value too long}，而 manifest 是构建的<b>最后一步</b>，
     * 于是「宽表已经物化好、数据集却登记不上」，且报错位置在写库而非取证，
     * 排查方向会跑到连接池与权限上去。这不是理论风险：
     * {@code watermarks()} 每通道拼 {@code task/src/type:watermark}，
     * 60 个通道就过 512，而通道数随接入系统增长。
     *
     * <p>取 500 而非常见的 512：{@code clip()} 的截断形态是
     * {@code substring(0, max-3) + "..."}，即结果<b>恰为 max 字符</b>。
     * 取 512 会得到与列宽等长的串，在 MySQL 的 {@code STRICT} 与
     * 非 {@code STRICT} 模式下行为不同（后者按字节截断可能截在多字节字符中间）。
     * 留 12 字符余量后，这行常量改不了「刚好卡住列宽」这个问题。
     */
    private static final int CLIP_NARROW_COL = 500;

    /**
     * 截断标注的长度预算（{@code watermarks()} 循环里判长度后要追加
     * {@code ;…(共 N 条，已截断)}）。
     *
     * <p><b>为什么它必须是独立常量而不是内联的 40：</b>那句标注有二十余字符，
     * 若判据只写 {@code sb.length() > CLIP_NARROW_COL} 就追加，
     * <b>结果会超出列宽</b>——{@code source_watermark} 是 {@code VARCHAR(512)}，
     * 超一个字符整行 INSERT 失败，而 manifest 是构建的最后一步。
     * 把这个预算拿出来命名，是为了让「判长度时就要预留标注」这件事在改动时被看见。
     */
    private static final int TRUNCATION_NOTE_RESERVE = 40;

    /**
     * {@code evidence_note(1000)} 的上限。
     *
     * <p>它与 {@link #CLIP_SHORT_COL} 同值但不同列，故单列一个常量：
     * 将来若有人要给 note 放宽，改的是这一行而不是那几个证据列，
     * 反之亦然。两处共用一个名字会让「放宽 note」顺手放宽 {@code hash_columns}，
     * 而后者是 VARCHAR 列，放宽即写库失败。
     */
    private static final int CLIP_NOTE = 900;

    private final DataSourceRegistry registry;
    private final DataSourceProperties props;
    private final String db;

    public ManifestService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.props = props;
        this.db = props.getResearch().getSchemas().getResearch();
    }

    /**
     * 一次构建的取证结果。
     *
     * @param snapshotBatch 本次构建冻在哪个派生批次上（{@link DerivedSnapshot#resolve}）。
     *                      与 {@code load_batches} 不是一回事：后者列「表里有哪几批」，
     *                      本字段答「读取时钉的是哪一批」。两者都缺失时，
     *                      「这份包能不能复现」就无从回答。
     * @param missing 取不到的项，逗号分隔后写入 {@code missing_evidence}
     */
    record Evidence(String cohortFilter,
                    String cohortWhereSql,
                    String cohortParams,
                    Long baseRowCount,
                    String sourceWatermark,
                    String loadBatches,
                    String algorithmVersions,
                    String appVersion,
                    String gitCommit,
                    String dictionaryVersion,
                    String contentHash,
                    String hashColumns,
                    String hashAlgorithm,
                    String buildTimezone,
                    String buildBy,
                    String snapshotBatch,
                    List<String> missing,
                    String note) {

        boolean complete() {
            return missing.isEmpty();
        }

        String status() {
            return complete() ? "complete" : "partial";
        }
    }

    /**
     * 为刚构建完成的数据集取证并登记。
     *
     * <p>在 {@code markReady} 之后调用：此时宽表已存在、行数列数已确定，
     * 哈希才有对象可算。理据是「证据描述的是既成事实」，而不是预测。
     *
     * @param c         科研库连接（复用构建者的连接，避免再开一个事务）
     * @param code      数据集编码
     * @param tableName 物理宽表名
     * @param filterJson 原始筛选条件 JSON
     * @param where     编译后的条件（取其 WHERE 文本与参数）
     * @param wideColumns 宽表的全部列名（按 information_schema 顺序）
     * @param snapshotBatch 本次构建冻在哪个派生批次上。<b>由调用方解析后传入，不在本方法内解析</b>：
     *        建宽表与取证必须用同一个批号，若两处各解析一次，
     *        中间恰好落地一批新数据，就会出现「宽表的列取自 A 批、证据说 B 批」——
     *        而两边各自都自洽。
     */
    void record(Connection c, String code, String tableName, String filterJson,
                CohortFilterSql.Compiled where, List<String> wideColumns, String buildBy,
                String snapshotBatch) {
        Evidence ev = collect(c, tableName, filterJson, where, wideColumns, buildBy,
                snapshotBatch);
        persist(c, code, tableName, ev);
        if (!ev.complete()) {
            // 缺失必须留在服务日志里：数据集的证据缺口不是「构建细节」，
            // 而是「这份数据能不能写进论文」的判断依据，运维需要看见
            log.warn("数据集 {} 的快照证据不完整，缺 {} 项：{}",
                    code, ev.missing().size(), String.join(", ", ev.missing()));
        }
    }

    // ---------- 取证 ----------

    private Evidence collect(Connection c, String tableName, String filterJson,
                             CohortFilterSql.Compiled where, List<String> wideColumns,
                             String buildBy, String snapshotBatch) {
        List<String> missing = new ArrayList<>();

        String whereSql = where == null ? null : clip(where.whereClause(), CLIP_COHORT_TEXT);
        String params = where == null ? null : clip(paramsJson(where.params()), CLIP_COHORT_TEXT);
        if (whereSql == null || whereSql.isBlank()) {
            // 空条件不是「缺证据」：空 WHERE 本身就是一个确定事实，
            // 用 "(无附加条件)" 显式写出，避免与「编译失败」混淆
            whereSql = "(无附加条件)";
        }
        if (params == null) {
            params = "[]";
        }

        Long base = baseRowCount(c);
        if (base == null) {
            missing.add("base_row_count");
        }

        String watermark = watermarks(c);
        if (watermark == null) {
            missing.add("source_watermark");
        }

        String batches = loadBatches(c, tableName);
        if (batches == null) {
            missing.add("load_batches");
        }

        // 快照批次缺失是「无法声明读取口径」，与 load_batches 缺失同级：
        // 派生表里三批并存时，不知道钉的是哪一批，就无法重建论文里的数字。
        // 注意 resolve 返回 null 有两种成因 —— 四表批次无交集，或某表一行都没有 ——
        // 两种都必须留痕，不能填一个看起来合理的默认批号。
        if (snapshotBatch == null) {
            missing.add("snapshot_batch");
        }

        String algorithms = algorithmVersions(c, tableName);
        if (algorithms == null) {
            missing.add("algorithm_versions");
        }

        String appVersion = appVersion();
        if (appVersion == null) {
            missing.add("app_version");
        }

        String gitCommit = gitCommit();
        if (gitCommit == null) {
            missing.add("git_commit");
        }

        String dictVersion = dictionaryVersion(c);
        if (dictVersion == null) {
            missing.add("dictionary_version");
        }

        String hash = contentHash(c, tableName, wideColumns);
        if (hash == null) {
            missing.add("content_hash");
            // 哈希失败时列清单仍照记：它至少说明了「本该对哪些列做哈希」
        }

        // 时区恒可得（JVM 一定有），不列为可缺失项
        String tz = ZoneId.systemDefault().getId();

        return new Evidence(
                clip(filterJson, CLIP_COHORT_TEXT), whereSql, params, base,
                watermark, batches, algorithms,
                appVersion, gitCommit, dictVersion,
                hash, clip(String.join(",", wideColumns), CLIP_SHORT_COL), HASH_ALGORITHM,
                tz, buildBy, snapshotBatch,
                List.copyOf(missing),
                note(missing));
    }

    /**
     * 基线分母：构建时未加任何条件的停留数。
     *
     * <p>口径必须与 {@code CohortFilterSql} 的漏斗分母一致
     * （{@code del_flag='0' AND in_depart_time IS NOT NULL}），
     * 否则「排除率 = 1 - row_count / base」算出来的数没有意义。
     */
    private Long baseRowCount(Connection c) {
        String sql = "SELECT COUNT(*) FROM " + db + ".dim_stay"
                + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : null;
        } catch (SQLException e) {
            log.warn("读取基线停留数失败，manifest 记 this 项缺失", e);
            return null;
        }
    }

    /**
     * 源抽取水位：各通道「上次跑到哪」的快照。
     *
     * <p><b>现状已知缺口</b>：{@code job_etl_watermark} 在真实库中为 0 行
     * （增量抽取尚未启用），此时返回 null 并申报缺失。
     * 不拿 {@code job_etl_task.end_time} 顶替——那是「任务跑完的时刻」，
     * 与「源数据被读到哪个游标位置」是两件事，顶替会让证据看起来完整而实际错。
     *
     * <p><b>【截断标注本身也要算进预算】</b>本方法不是「拼完再 clip」，
     * 而是在循环里判长度后追加一句 {@code ;…(共 N 条，已截断)}。
     * 那句标注有二十余字符，若只判 {@code sb.length() > CLIP_NARROW_COL} 就追加，
     * <b>结果会超出上限</b>——列是 {@code VARCHAR(512)}，超一个字符整行 INSERT 失败。
     * 故判据里要先预留标注的长度。这里用 40 字符预算：
     * 标注最长形态是 {@code ;…(共 99999 条，已截断)}（中文按字符计，共 20 字符），
     * 40 留一倍余量，且 500 − 40 = 460 &lt; 512 仍成立。
     */
    private String watermarks(Connection c) {
        String sql = "SELECT task_code, src_table, watermark, watermark_type"
                + " FROM " + db + ".job_etl_watermark"
                + " WHERE del_flag = '0' ORDER BY task_code, src_table";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            StringBuilder sb = new StringBuilder();
            int n = 0;
            while (rs.next()) {
                if (n > 0) {
                    sb.append(';');
                }
                sb.append(rs.getString(1)).append('/').append(rs.getString(2))
                        .append('=').append(rs.getString(4)).append(':').append(rs.getString(3));
                n++;
                if (sb.length() > CLIP_NARROW_COL - TRUNCATION_NOTE_RESERVE) {
                    // 截断后必须显式标注：静默截断会让读者以为「只有这些通道」
                    sb.append(";…(共 ").append(n).append(" 条，已截断)");
                    break;
                }
            }
            return n == 0 ? null : sb.toString();
        } catch (SQLException e) {
            log.warn("读取抽取水位失败，manifest 记该证据缺失", e);
            return null;
        }
    }

    /**
     * 逐指标记录「这几列的数据来自哪一次装载」，含装载时刻。
     *
     * <p><b>为什么不能是全库批次清单（这是原实现的缺陷）：</b>原 SQL 是
     * {@code SELECT DISTINCT load_batch FROM job_etl_task WHERE run_status='success'}，
     * 不带任何表名条件 —— 它列的是「这台库上成功过的所有批次」，
     * 而不是「本次构建实际读到的表各自来自哪一批」。两者在单一快照的库上恰好相同，
     * 一旦各表分批装载就会分叉，而<b>分叉正是复现失败的原因</b>。
     *
     * <p><b>实测反例（B 院 DM8，2026-11-09 核实）：</b>派生层
     * {@code derived_sofa / derived_kdigo / derived_apache2} 来自 {@code full-20261101}，
     * 而 {@code derived_fluid} 来自 {@code fluid-dm-probe-20261108}；
     * 更关键的是 {@code full-20261101} 在 {@code job_etl_task} 里<b>没有 success 记录</b>。
     * 于是原实现列了六个批次，却把产出四张派生表里三张的那个批次整个漏掉 ——
     * 读者会以为数据只来自那六批，而六批里没有一批产出了那三张表。
     * 这不是"不够精确"，是把 vintage 说反了。
     *
     * <p><b>为什么按 {@code stay_id IN (数据集宽表)} 圈定：</b>与
     * {@link #algorithmVersions} 同一判据 —— 证据必须限定在「实际参与本次构建的行」上。
     * 少了这个限定，表里残留的历史批次会被当成「本次用到的批次」，
     * 而历史批次恰恰是最容易被误读成"当前口径"的东西。
     *
     * <p><b>格式</b>：{@code key=batch@yyyy-MM-dd HH:mm:ss}，同指标多批次用 {@code ,}
     * 连接（重装过一次的表会留下两批），指标之间用 {@code ;} 分隔。
     * 装载时刻取该批次的 {@code MIN(create_time)} —— 派生装载器是在开事务时取一次
     * {@code Instant.now()} 绑给全部行的，所以它记的是<b>装载起点</b>，不是耗时；
     * 看到同一表的两批时刻只差几秒时，要想到这是"起点"而非"跨度"。
     *
     * <p><b>本方法列的是"哪几批在表里"，不回答"该读哪一批"。</b>这两个问题必须分开：
     * 在多批共存的库上，一份数据集只能冻在其中一批上，而"该哪批"由
     * {@link DerivedSnapshot#resolve} 决定、由 {@code research_dataset.snapshot_batch}
     * 记录。把本方法的结果当成"读取口径"是本轮修复的那个 bug 的近亲 ——
     * 清单看起来齐全、数字照样跨批。
     *
     * <p>某张派生表读不到时整项记缺失（返回 {@code null}），不返回部分结果：
     * 只报部分指标会让读者以为「这份清单覆盖了全部派生层」。
     */
    private String loadBatches(Connection c, String tableName) {
        StringBuilder sb = new StringBuilder();
        // 表清单只从 DerivedSnapshot 取：那张映射同时被读取侧的批次解析使用。
        // 两处各维护一份表名列表的失败模式是「证据说四张表同批、读取只钉三张」，
        // 而两边都能跑通，只能靠人工对字符串才发现。
        for (Map.Entry<String, String> t : DerivedSnapshot.keyToTable().entrySet()) {
            String sql = "SELECT d.load_batch, MIN(d.create_time)"
                    + " FROM " + db + "." + t.getValue() + " d"
                    + " WHERE d.del_flag = '0' AND d.stay_id IN (SELECT stay_id_key FROM "
                    + db + "." + tableName + ")"
                    + " GROUP BY d.load_batch ORDER BY d.load_batch";
            try (PreparedStatement ps = c.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                StringBuilder per = new StringBuilder();
                while (rs.next()) {
                    if (per.length() > 0) {
                        per.append(',');
                    }
                    per.append(rs.getString(1)).append('@').append(formatTime(rs.getTimestamp(2)));
                }
                if (per.length() > 0) {
                    if (sb.length() > 0) {
                        sb.append(';');
                    }
                    sb.append(t.getKey()).append('=').append(per);
                }
            } catch (SQLException e) {
                log.warn("读取 {} 的装载批次失败，manifest 记该证据缺失", t.getValue(), e);
                return null;
            }
        }
        // load_batches 落 VARCHAR(512)，必须用 500 档（见 CLIP_NARROW_COL 的说明）
        return sb.length() == 0 ? null : clip(sb.toString(), CLIP_NARROW_COL);
    }

    /**
     * 算法三件套：逐指标取「本次宽表实际读到的那些行」的版本组合。
     *
     * <p><b>必须带上 window_rule 与 baseline_rule。</b>只记 {@code algorithm_version}
     * 无法回答「SOFA 用的是入科 24h 最差还是每日最差」——而窗口口径直接改变结论，
     * 是论文方法学必须写明的一项。
     *
     * <p>按 {@link MetricRegistry} 循环，不硬编码表名：新增指标自动进入证据。
     */
    private String algorithmVersions(Connection c, String tableName) {
        StringBuilder sb = new StringBuilder();
        for (MetricRegistry.Metric m : MetricRegistry.all()) {
            String sql = "SELECT DISTINCT d.algorithm_version, d.window_rule, d.baseline_rule"
                    + " FROM " + db + "." + m.table() + " d"
                    + " WHERE d.del_flag = '0' AND d.stay_id IN (SELECT stay_id_key FROM "
                    + db + "." + tableName + ")";
            try (PreparedStatement ps = c.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (sb.length() > 0) {
                        sb.append(';');
                    }
                    sb.append(m.key()).append('=').append(rs.getString(1))
                            .append(':').append(rs.getString(2))
                            .append(':').append(rs.getString(3));
                }
            } catch (SQLException e) {
                // 某张派生表读不到时，整项记为缺失：
                // 只报部分指标版本会让读者以为「这套版本覆盖了全部指标」
                log.warn("读取 {} 的算法版本失败，manifest 记该证据缺失", m.table(), e);
                return null;
            }
        }
        // algorithm_versions 落 VARCHAR(1000)，用 900 档（见 CLIP_SHORT_COL 的说明）
        return sb.length() == 0 ? null : clip(sb.toString(), CLIP_SHORT_COL);
    }

    /**
     * 应用版本号。
     *
     * <p>取 {@code Implementation-Version}（pom 的 {@code <version>}，
     * 打包时写入 MANIFEST）。<b>返回 null 而不是 "unknown"</b>：
     * "unknown" 出现在「应用版本」列会被读成「有一个叫 unknown 的版本」，
     * 而 null 明确表示「这一项没取到」。
     */
    private String appVersion() {
        try {
            String v = getClass().getPackage().getImplementationVersion();
            return v == null || v.isBlank() ? null : v;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 源码提交号。
     *
     * <p>从 jar 内 {@code build-info} 读取（需构建期注入）。
     * 当前 pom 尚未接入 {@code git-commit-id-maven-plugin}，故实际必然为 null——
     * 这是<b>已知缺口</b>，如实申报。不读环境变量、不执行 git 命令：
     * 生产容器里没有 .git，靠 git 命令取到的是空值或别人的仓库。
     */
    private String gitCommit() {
        try {
            String v = getClass().getPackage().getImplementationVersion();
            // Implementation-Version 只有版本号，没有 commit。
            // 保留这个调用是为了说明「本方法查过、确实没有」，
            // 待 pom 接入 git-commit-id 后改为读它写入的 manifest 属性。
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 字典指纹：{@code dim_item} 的行数 + 最大更新时间 + 内容哈希。
     *
     * <p>三样都要：行数能发现「补了项」，最大更新时间能发现「改了项」，
     * 内容哈希能发现「行数没变但编码/单位映射改了」。
     * 只取行数会漏掉最常见的字典修改方式——原位更新。
     */
    private String dictionaryVersion(Connection c) {
        String stat = "SELECT COUNT(*) n, MAX(update_time) mx FROM " + db + ".dim_item"
                + " WHERE del_flag = '0'";
        String digest = "SELECT item_code, item_name, item_unit, source_module"
                + " FROM " + db + ".dim_item WHERE del_flag = '0'"
                + " ORDER BY item_code, source_module";
        try {
            long n;
            Timestamp mx;
            try (PreparedStatement ps = c.prepareStatement(stat);
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                n = rs.getLong(1);
                mx = rs.getTimestamp(2);
            }
            StringBuilder sb = new StringBuilder();
            try (PreparedStatement ps = c.prepareStatement(digest);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getString(1)).append(FIELD_SEP)
                            .append(rs.getString(2)).append(FIELD_SEP)
                            .append(rs.getString(3)).append(FIELD_SEP)
                            .append(rs.getString(4)).append(ROW_SEP);
                }
            }
            String hash = sha256(sb.toString());
            return "n=" + n + ";max_update=" + (mx == null ? "null" : mx)
                    + ";hash=" + hash;
        } catch (SQLException e) {
            log.warn("读取字典指纹失败，manifest 记该证据缺失", e);
            return null;
        }
    }

    /**
     * 宽表内容哈希。
     *
     * <p><b>为什么必须按行排序再算：</b>不排序时同一份数据两次查询可能返回不同
     * 行序（尤其带并发的 CTAS），哈希随之不同，「同一批数据」的证明就失效了。
     * 排序键用 {@code stay_id_key}——它在宽表里唯一且非空。
     *
     * <p><b>为什么算全列而不只算几列：</b>证据要回答「这份数据没变」。
     * 只算关键列时，改一列非关键列（如 ward_name 的映射）不会被发现，
     * 而那同样改变论文表格。
     *
     * <p>逐行读出在 Java 里串接：宽表规模是千级行 × 十几列，
     * 一次读完的内存开销可接受（实测 2,989 行约几 MB）。
     * 换 {@code MD5(GROUP_CONCAT(...))} 会被 MySQL 的
     * {@code group_concat_max_len}（默认 1024 字节）静默截断，
     * 得到一个恒定但毫无意义的哈希——那比没有哈希更危险。
     *
     * <p><b>【public 的唯一理由：研究包侧必须复用同一实现】</b>
     * 研究包出包时要重算宽表哈希并与本处落库的值比对（PRD §6.9 硬约束）。
     * 另写一份的失败模式不是「算错」，而是<b>两份实现渐渐不同</b>：
     * 表现为每次出包都报「内容哈希不一致」，用户会以为数据被篡改，
     * 实际是哈希算法分叉。故本方法改为 {@code public}，包侧直接调用它，
     * <b>不得另写第二份</b>（{@code PackContentHashGuardTest} 守这条）。
     *
     * <p>它是「连接 + 表名 + 列清单」的纯函数形态，改可见性即可复用，
     * 无需额外保证同一列序——列序由调用方从 {@code manifest.hashColumns}
     * 按 {@code ORDINAL_POSITION} 顺序读回后传入。
     */
    public String contentHash(Connection c, String tableName, List<String> columns) {
        if (columns == null || columns.isEmpty()) {
            return null;
        }
        StringBuilder select = new StringBuilder();
        for (String col : columns) {
            if (select.length() > 0) {
                select.append(',');
            }
            // 列名来自 information_schema，但白名单校验仍是必要的一道闸：
            // 表名用户不可控，列名理论上也不可控，多校验一次成本为零
            if (!col.matches("[a-zA-Z0-9_]{1,64}")) {
                log.warn("宽表 {} 的列名不合法，跳过内容哈希：{}", tableName, col);
                return null;
            }
            select.append(col);
        }
        String sql = "SELECT " + select + " FROM " + db + "." + tableName
                + " ORDER BY stay_id_key";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            // 大数据集时流式读，避免一次性把整表塞进 ResultSet 缓存
            ps.setFetchSize(500);
            try (ResultSet rs = ps.executeQuery()) {
                StringBuilder sb = new StringBuilder();
                int cols = columns.size();
                while (rs.next()) {
                    for (int i = 1; i <= cols; i++) {
                        String v = rs.getString(i);
                        // NULL 与空串必须区分：'null' 字面量与 SQL NULL 是两件事，
                        // 混同会让「缺测」与「测到空值」算出同一个哈希
                        sb.append(v == null ? "\u0000NULL" : v);
                        if (i < cols) {
                            sb.append(FIELD_SEP);
                        }
                    }
                    sb.append(ROW_SEP);
                }
                return sha256(sb.toString());
            }
        } catch (SQLException e) {
            log.warn("计算宽表 {} 内容哈希失败，manifest 记该证据缺失", tableName, e);
            return null;
        }
    }

    // ---------- 落库 ----------

    private void persist(Connection c, String code, String tableName, Evidence ev) {
        // snapshot_batch 追加在列清单末尾而不是插在中间：本方法靠<b>位置</b>绑定 24 个参数，
        // 插在中间会让后面每个 setString 的下标整体错一位，而错位不报错——
        // 表现是「证据串写到了隔壁列」，只能靠逐列比对才能发现。
        // del_flag 在 VALUES 里是字面量 '0'，所以参数序号比列序号少一位：
        // 第 22 列 del_flag 不占问号，第 25 列 snapshot_batch 对应第 24 个问号。
        // 这两个数字的对应关系由 ManifestGuardTest.PersistColumnAlignment 钉住。
        String sql = "INSERT INTO " + db + ".research_dataset_manifest"
                + " (dataset_code, table_name, cohort_filter, cohort_where_sql, cohort_params,"
                + "  base_row_count, source_watermark, load_batches, algorithm_versions,"
                + "  app_version, git_commit, dictionary_version, content_hash, hash_columns,"
                + "  hash_algorithm, build_timezone, build_time, build_by, evidence_status,"
                + "  missing_evidence, evidence_note, del_flag, create_by, create_time,"
                + "  snapshot_batch)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, '0',?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            Timestamp now = Timestamp.from(Instant.now());
            ps.setString(1, code);
            ps.setString(2, tableName);
            ps.setString(3, ev.cohortFilter());
            ps.setString(4, ev.cohortWhereSql());
            ps.setString(5, ev.cohortParams());
            setLong(ps, 6, ev.baseRowCount());
            ps.setString(7, ev.sourceWatermark());
            ps.setString(8, ev.loadBatches());
            ps.setString(9, ev.algorithmVersions());
            ps.setString(10, ev.appVersion());
            ps.setString(11, ev.gitCommit());
            ps.setString(12, ev.dictionaryVersion());
            ps.setString(13, ev.contentHash());
            ps.setString(14, ev.hashColumns());
            ps.setString(15, ev.hashAlgorithm());
            ps.setString(16, ev.buildTimezone());
            ps.setTimestamp(17, now);
            ps.setString(18, ev.buildBy());
            ps.setString(19, ev.status());
            ps.setString(20, ev.missing().isEmpty() ? null : String.join(",", ev.missing()));
            ps.setString(21, clip(ev.note(), CLIP_NOTE));
            ps.setString(22, ev.buildBy());
            ps.setTimestamp(23, now);
            ps.setString(24, ev.snapshotBatch());
            ps.executeUpdate();
        } catch (SQLException e) {
            // manifest 写不进去时不能让数据集变不可用：数据本身已建成。
            // 但必须报错到日志——「数据集存在而证据缺失」正是本表要防的事。
            log.error("写入 dataset manifest 失败: code={}, table={}", code, tableName, e);
        }
    }

    private static void setLong(PreparedStatement ps, int i, Long v) throws SQLException {
        if (v == null) {
            ps.setNull(i, java.sql.Types.BIGINT);
        } else {
            ps.setLong(i, v);
        }
    }

    // ---------- 小工具 ----------

    /**
     * 参数 JSON。
     *
     * <p>只按类型序列化，不引 JSON 库：这里的值集合是有限几种
     * （数值、字符串、日期），手写足以，且避免为一个 3 行方法引入依赖。
     * 字符串做最小转义（反斜杠与引号），确保回读时不会歧义。
     *
     * <p><b>【public 的唯一理由：研究包侧必须复用同一实现】</b>
     * 出包时要判断「本次编译出的参数」与「manifest 里冻结的参数」是否同一组
     * （PRD §6.2.1）。另写一份序列化器的失败模式是<b>每次出包都报「参数不一致」</b>——
     * 用户被要求重建数据集，而条件明明一样。故提为 {@code public}，
     * 包侧只能调它，不得自拼。
     *
     * <p><b>但不能把「按逗号切分」当作解析手段：</b>本方法对字符串
     * 只转义 {@code \\} 与 {@code "}，<b>逗号不转义</b>：
     * {@code keyword="a,b"} 序列化成 {@code "a,b"}，按 {@code ,} 切分会得到两项。
     * 比对侧必须走 JSON 解析器（见包侧 {@code WhereCheck}）。
     *
     * <p><b>也不得在本方法内做数值归一（把 {@code 3.0} 输出成 {@code 3}）：</b>
     * {@code cohort_params} 是已落库的历史值，改写入侧输出格式会让
     * 新包侧输出 {@code 3} 而老 manifest 还是 {@code 3.0}，<b>反而制造全员不一致</b>。
     * 归一只能发生在比对侧。
     */
    public static String paramsJson(List<Object> params) {
        if (params == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Object v = params.get(i);
            if (v == null) {
                sb.append("null");
            } else if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else {
                String s = String.valueOf(v)
                        .replace("\\", "\\\\")
                        .replace("\"", "\\\"");
                sb.append('"').append(s).append('"');
            }
        }
        return sb.append(']').toString();
    }

    /**
     * 缺失项的说明文案。
     *
     * <p>文案必须区分两类缺口，否则读者会把「暂时取不到」当成「永远没有」：
     * <ul>
     *   <li><b>结构性缺口</b>（{@code git_commit}）：pom 未接入版本注入，
     *       需改构建才能有；</li>
     *   <li><b>数据缺口</b>（{@code source_watermark}）：水位表为空，
     *       增量抽取启用后自然会有。</li>
     * </ul>
     */
    private static String note(List<String> missing) {
        if (missing.isEmpty()) {
            return "证据完整：队列口径、数据水位、算法版本、代码与字典版本、内容哈希齐备。";
        }
        List<String> parts = new ArrayList<>();
        for (String m : missing) {
            switch (m) {
                case "git_commit" -> parts.add("git_commit 属结构性缺口——构建未注入版本信息，须改 pom");
                case "source_watermark" -> parts.add("source_watermark 属数据缺口——水位表为空，增量抽取启用后才有");
                // 语义已改：不再是「job_etl_task 里有没有成功批次」（那是全库口径），
                // 而是「四张派生表在本次队列里各自来自哪一批读不到」。
                // 旧文案会把排查引向「ETL 没跑成功」，而真因往往是某张派生表
                // 根本没建、或宽表为空导致 IN 子查询没有行。
                case "load_batches" -> parts.add(
                        "load_batches 读取失败——派生表不可用或宽表为空，无法确认各指标来自哪一批");
                case "algorithm_versions" -> parts.add("algorithm_versions 读取失败——派生表不可用或宽表为空");
                case "dictionary_version" -> parts.add("dictionary_version 读取失败——dim_item 不可用");
                case "content_hash" -> parts.add("content_hash 计算失败——宽表为空或读取异常");
                case "base_row_count" -> parts.add("base_row_count 读取失败——dim_stay 不可用");
                default -> parts.add(m + " 未取到");
            }
        }
        return "证据不完整（" + missing.size() + " 项）：" + String.join("；", parts)
                + "。数据集本身可用，但导出与论文中须声明上述缺口，不得当作已具备。";
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }

    /**
     * SHA-256 十六进制小写。用于内容哈希与字典指纹，两处必须同一实现。
     *
     * <p><b>【public 的唯一理由：包侧的三级指纹要复用同一实现】</b>
     * 包里的 {@code compute_fingerprint} / {@code pack_fingerprint} 与宽表内容哈希
     * 都要走这里。若包侧自己 {@code MessageDigest} 一遍，大小写或填充差异
     * 会让「同一份内容算出两个指纹」——而「同名即同一快照」正是本特性的立身之本。
     */
    public static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 是 JDK 必备算法，取不到说明 JVM 环境已损坏，
            // 这时返回 null 让上层记「缺失」，比抛异常中断构建合理
            log.error("SHA-256 不可用，内容哈希无法计算", e);
            return null;
        }
    }

    /**
     * 读出宽表的全部列名（按 {@code information_schema} 的顺序）。
     *
     * <p>顺序必须是列的物理顺序而非字母序：哈希是对「列序 + 值」串接后取的，
     * 顺序不同等价于哈希算法不同。用 {@code ORDINAL_POSITION} 保证可重现。
     */
    List<String> wideColumns(Connection c, String tableName) throws SQLException {
        String sql = "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"
                + " ORDER BY ORDINAL_POSITION";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, db);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
                return out;
            }
        }
    }

    /**
     * 读取某个数据集的 manifest，供导出与界面展示。
     *
     * <p>返回 {@code Map} 而非强类型，是为了「表未建」时能返回空 Map
     * 而不抛异常——021 脚本尚未执行的环境里，导出功能不该整个坏掉。
     */
    public Map<String, Object> load(String datasetCode) {
        Map<String, Object> m = new LinkedHashMap<>();
        String sql = "SELECT * FROM " + db + ".research_dataset_manifest"
                + " WHERE dataset_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, datasetCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    m.put("available", false);
                    m.put("note", "该数据集没有快照 manifest（可能建于 021 脚本之前，或为旧数据）");
                    return m;
                }
                m.put("available", true);
                m.put("datasetCode", datasetCode);
                m.put("tableName", rs.getString("table_name"));
                m.put("evidenceStatus", rs.getString("evidence_status"));
                m.put("missingEvidence", rs.getString("missing_evidence"));
                m.put("evidenceNote", rs.getString("evidence_note"));
                m.put("cohortFilter", rs.getString("cohort_filter"));
                m.put("cohortWhereSql", rs.getString("cohort_where_sql"));
                m.put("cohortParams", rs.getString("cohort_params"));
                m.put("baseRowCount", rs.getObject("base_row_count"));
                m.put("sourceWatermark", rs.getString("source_watermark"));
                m.put("loadBatches", rs.getString("load_batches"));
                m.put("snapshotBatch", optionalString(rs, "snapshot_batch"));
                m.put("algorithmVersions", rs.getString("algorithm_versions"));
                m.put("appVersion", rs.getString("app_version"));
                m.put("gitCommit", rs.getString("git_commit"));
                m.put("dictionaryVersion", rs.getString("dictionary_version"));
                m.put("contentHash", rs.getString("content_hash"));
                m.put("hashColumns", rs.getString("hash_columns"));
                m.put("hashAlgorithm", rs.getString("hash_algorithm"));
                m.put("buildTimezone", rs.getString("build_timezone"));
                Timestamp bt = rs.getTimestamp("build_time");
                m.put("buildTime", bt == null ? null : bt.toInstant().toString());
                m.put("buildBy", rs.getString("build_by"));
                return m;
            }
        } catch (SQLException e) {
            if (ProjectService.isMissingTable(e)) {
                m.put("available", false);
                m.put("note", "快照 manifest 表尚未创建，请执行 021_dataset_manifest.sql");
                return m;
            }
            log.error("读取 dataset manifest 失败: code={}", datasetCode, e);
            m.put("available", false);
            m.put("note", "读取 manifest 失败：" + e.getMessage());
            return m;
        }
    }

    /** 供导出时格式化的时间戳，与 {@code research_export} 的风格一致 */
    static String formatTime(Timestamp t) {
        return t == null ? null
                : DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault()).format(t.toInstant());
    }

    /**
     * 读一个「可能尚未加」的列：列不存在时返回 {@code null} 而不是抛出。
     *
     * <p><b>为什么必须这样读：</b>{@link #load} 用 {@code SELECT *}，本方法外层的
     * catch 会把任何 {@code SQLException} 折成 {@code available=false}。023 脚本
     * 未执行时 {@code snapshot_batch} 这一列并不存在，{@code rs.getString("snapshot_batch")}
     * 会抛「无效的列名」，于是<b>少一列表现为「这份数据集没有证据链」</b>——
     * 用户会被引导去重建数据集，而真正的修法是跑一个 ALTER。
     *
     * <p>代价是「列存在但值为 NULL」与「列不存在」在这里不可区分。这个代价可以接受：
     * 两种情况对调用方的含义都是「该数据集没有记录快照批次」，
     * 处置也相同（按当前批次重建，并在包的证据里声明）。
     */
    private static String optionalString(ResultSet rs, String column) {
        try {
            return rs.getString(column);
        } catch (SQLException e) {
            return null;
        }
    }

    /**
     * 数据集是否存在（未软删）。
     *
     * <p><b>不能拿 manifest 表判断：</b>该表可能整张尚未创建（021 未执行），
     * 用它判「数据集在不在」会把「表没建」误报成「数据集不存在」，
     * 于是用户去检查数据集编码，而真正的修法是跑建表脚本。
     *
     * @return {@code true}/{@code false}；读库失败返回 {@code null}，
     *         让调用方按「未知」处理而不是猜一个
     */
    public Boolean datasetExists(String datasetCode) {
        String sql = "SELECT COUNT(*) FROM " + db + ".research_dataset"
                + " WHERE dataset_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, datasetCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        } catch (SQLException e) {
            log.warn("查询数据集 {} 是否存在失败", datasetCode, e);
            return null;
        }
    }
}
