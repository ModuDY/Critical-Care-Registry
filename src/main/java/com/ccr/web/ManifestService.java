package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilterSql;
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

    /** 哈希与证据串的截断长度：DDL 上 VARCHAR(65k 折算) 足够，但日志里不宜过长 */
    private static final int TEXT_CLIP = 900;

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
     */
    void record(Connection c, String code, String tableName, String filterJson,
                CohortFilterSql.Compiled where, List<String> wideColumns, String buildBy) {
        Evidence ev = collect(c, tableName, filterJson, where, wideColumns, buildBy);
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
                             CohortFilterSql.Compiled where, List<String> wideColumns, String buildBy) {
        List<String> missing = new ArrayList<>();

        String whereSql = where == null ? null : clip(where.whereClause(), TEXT_CLIP);
        String params = where == null ? null : clip(paramsJson(where.params()), TEXT_CLIP);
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

        String batches = loadBatches(c);
        if (batches == null) {
            missing.add("load_batches");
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
                clip(filterJson, TEXT_CLIP), whereSql, params, base,
                watermark, batches, algorithms,
                appVersion, gitCommit, dictVersion,
                hash, clip(String.join(",", wideColumns), TEXT_CLIP), HASH_ALGORITHM,
                tz, buildBy,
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
                if (sb.length() > TEXT_CLIP) {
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
     * 参与本次构建的 ETL 批次号集合。
     *
     * <p>取「当前库内在用的批次」而非「全部历史批次」：后者包含已废弃批次，
     * 写进论文会让人以为数据来自更早的抽取。判据是 {@code job_etl_task}
     * 里 {@code run_status='success'} 的批次——失败的批次没有产出数据。
     */
    private String loadBatches(Connection c) {
        String sql = "SELECT DISTINCT load_batch FROM " + db + ".job_etl_task"
                + " WHERE run_status = 'success' AND del_flag = '0'"
                + " ORDER BY load_batch";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            StringBuilder sb = new StringBuilder();
            while (rs.next()) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(rs.getString(1));
            }
            return sb.length() == 0 ? null : clip(sb.toString(), TEXT_CLIP);
        } catch (SQLException e) {
            log.warn("读取 ETL 批次集合失败，manifest 记该证据缺失", e);
            return null;
        }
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
        return sb.length() == 0 ? null : clip(sb.toString(), TEXT_CLIP);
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
     */
    private String contentHash(Connection c, String tableName, List<String> columns) {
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
        String sql = "INSERT INTO " + db + ".research_dataset_manifest"
                + " (dataset_code, table_name, cohort_filter, cohort_where_sql, cohort_params,"
                + "  base_row_count, source_watermark, load_batches, algorithm_versions,"
                + "  app_version, git_commit, dictionary_version, content_hash, hash_columns,"
                + "  hash_algorithm, build_timezone, build_time, build_by, evidence_status,"
                + "  missing_evidence, evidence_note, del_flag, create_by, create_time)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, '0',?,?)";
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
            ps.setString(21, ev.note());
            ps.setString(22, ev.buildBy());
            ps.setTimestamp(23, now);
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
     */
    static String paramsJson(List<Object> params) {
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
                case "load_batches" -> parts.add("load_batches 属数据缺口——无成功批次记录");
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

    /** SHA-256 十六进制小写。用于内容哈希与字典指纹，两处必须同一实现 */
    static String sha256(String text) {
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
