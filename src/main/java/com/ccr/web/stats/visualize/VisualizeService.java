package com.ccr.web.stats.visualize;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.QueryDialect;
import com.ccr.web.VariableCatalog;
import com.ccr.web.VariableService;
import com.ccr.web.cohort.CohortFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;

/**
 * 自助可视化的通用取数服务。
 *
 * <p><b>取数口径只有一处来源：</b>事实表映射走 {@link VariableCatalog#grain}，
 * 队列谓词走 {@link VariableService.Scope}，数值列走
 * {@link VariableCatalog.Grain#valueExpr()}。本类不复制那份映射表，也不另写
 * 一遍队列编译——两者一旦分叉，就会出现「队列页 6623 人、图里 6621 人」
 * 却查不出原因的情况。
 *
 * <p><b>字段类型必须用 is_number 原值的三态，不能用 valueType：</b>
 * 实测只有 observe 模块在字典里写了 is_number；lab/drug/io/abs 全为 NULL，
 * 用 valueType 会把血小板、肌酐、药品剂量全判成文本。这里 NULL 一律按
 * 「未声明」处理，允许画全部图型，并在响应里回显 typeHint 如实提示。
 */
@Service
public class VisualizeService {

    /** 散点默认取点数。图上的点太多前端会卡死 */
    static final int DEFAULT_LIMIT = 5000;

    /** 散点硬上限。超过即抽样，并在 note 中声明 */
    static final int MAX_LIMIT = 20000;

    /** 等宽分箱默认档数 */
    static final int DEFAULT_BUCKETS = 10;

    /** 分组柱状/折线时在 Java 侧最多读取的每行数，避免把事实表整表拉进内存 */
    static final int SERIES_ROW_LIMIT = 20000;

    private static final int STATS_TIMEOUT_SECONDS = 20;

    /** 未声明 is_number 时的如实提示。不猜类型，也不静默当数值 */
    static final String UNKNOWN_TYPE_HINT = "字典未声明 is_number,按事实表数值列处理";

    private final DataSourceRegistry registry;
    private final String db;

    public VisualizeService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    // ================================================================
    // 对外端点
    // ================================================================

    /**
     * 通用聚合：数值变量等宽分箱，分类变量按 DISTINCT 取值分组。
     *
     * @param module      dim_item.source_module
     * @param code        主变量 item_code
     * @param filter      队列条件，null/空条件 = 全库
     * @param batch       课题绑定的派生批次，null = 不钉批次
     * @param seriesCode  可选分组变量 item_code；要求与主变量同一事实表粒度
     */
    public Map<String, Object> aggregate(String module, String code, CohortFilter filter,
                                         String batch, String seriesCode) {
        Map<String, Object> result = new LinkedHashMap<>();
        try (Connection c = registry.getResearch().getConnection()) {
            ItemMeta item = item(c, module, code);
            if (item == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "字典中未找到该变量：" + code);
            }
            VariableCatalog.Grain g = grainOf(module, item.ioType());
            if (g == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "该变量暂无对应事实表，无法作图：" + code);
            }

            ItemMeta seriesItem = null;
            VariableCatalog.Grain seriesGrain = null;
            if (seriesCode != null && !seriesCode.isBlank()) {
                seriesItem = item(c, module, seriesCode.trim());
                if (seriesItem == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "字典中未找到分组变量：" + seriesCode);
                }
                seriesGrain = grainOf(module, seriesItem.ioType());
                requireSameGrain(g, seriesGrain);
            }

            VariableService.Scope scope = scopeOf(c, filter, batch);
            String scopeLabel = scope.label();
            boolean global = scope.global();
            String predicate = scope.coveragePredicate(g);
            long total = baseCount(c, scope, g);

            String type = typeOf(item.isNumber());
            // 【为什么不拿 dim_item.val_min / val_max 当过滤边界】
            // 参考区间定义的是「正常」，不是「可信」。实测血小板计数
            // （参考区间 [125, 350]）会把 54071 行里的 20036 行、即 37% 判为越界，
            // 而被剔掉的正是 ICU 的低血小板；肌酐同理，AKI 的高值会被整段删掉。
            // 对科研来说异常值恰恰是研究对象，拿「正常范围」当过滤线等于把分布削平，
            // 且各字段被削掉的比例不同（3%–40%），跨变量、跨图都不可比。
            // 故这里只剔 NULL，有效值全部进图，超出参考区间的部分如实落在长尾上；
            // 真伪值（0、99999 这类录入错误）由数据质量模块判定，不在画图这一步静默丢弃。
            // 口径说明里会写明「不按参考区间过滤」，读者不必猜。
            BigDecimal low = null;
            BigDecimal high = null;

            Meta meta = meta(c, scope, g, item.id(), predicate, low, high);
            List<Map<String, Object>> buckets;
            boolean seriesSampled = false;
            long seriesMissing = 0L;

            if (seriesGrain == null) {
                buckets = plainBuckets(c, scope, g, item.id(), predicate, low, high, meta, type);
            } else {
                // 分组图不做事实表自连接（fact_observation 千万行级）。
                // 两侧各取有界行数，在 Java 里按粒度列 join，超限如实标记。
                int cap = SERIES_ROW_LIMIT + 1;
                List<ValueRow> primaryRows = valueRows(c, scope, g, item.id(), predicate, cap);
                List<ValueRow> seriesRows = valueRows(c, scope, seriesGrain, seriesItem.id(),
                        predicate, cap);
                seriesSampled = primaryRows.size() > SERIES_ROW_LIMIT
                        || seriesRows.size() > SERIES_ROW_LIMIT;
                buckets = groupedBuckets(primaryRows, seriesRows, meta, type);
                seriesMissing = countMissingSeries(primaryRows, seriesRows, type);
            }

            long counted = 0L;
            for (Map<String, Object> b : buckets) {
                counted += ((Number) b.get("count")).longValue();
            }
            long excluded = meta.nullRows() + meta.lowRows() + meta.highRows();

            result.put("module", module);
            result.put("code", code);
            result.put("label", item.name());
            result.put("unit", item.unit());
            result.put("type", type);
            result.put("typeHint", "unknown".equals(type) ? UNKNOWN_TYPE_HINT : null);
            result.put("seriesCode", seriesItem == null ? null : seriesItem.code());
            result.put("seriesSampled", seriesSampled);
            result.put("buckets", buckets);
            result.put("total", total);
            result.put("counted", counted);
            result.put("excluded", excluded);
            result.put("excludedNull", meta.nullRows());
            result.put("excludedOutOfRange", meta.lowRows() + meta.highRows());
            result.put("scope", scopeLabel);
            result.put("filtered", !global);
            result.put("note", aggregateNote(scopeLabel, global, g, total, counted,
                    meta.nullRows(), meta.lowRows() + meta.highRows(), buckets.isEmpty(),
                    seriesItem != null, seriesSampled, seriesMissing, type));
        } catch (SQLException e) {
            throw new IllegalStateException("可视化聚合查询失败：" + e.getMessage(), e);
        }
        return result;
    }

    /**
     * 散点成对取值：同一粒度上按 item_id 分别取两列，在 Java 侧 join。
     *
     * <p><b>刻意不写自连接 SQL：</b>事实表千万行级，
     * {@code fact f JOIN fact g ON f.stay_id = g.stay_id} 会让优化器在两个大范围
     * 索引扫描之间做嵌套循环，一次请求就能拖垮库。
     *
     * @param requestedLimit 页面请求点数；小于 1 按默认，超过 {@link #MAX_LIMIT} 截断
     */
    public Map<String, Object> pairs(String module, String xCode, String yCode,
                                     CohortFilter filter, String batch, int requestedLimit) {
        int limit = clampLimit(requestedLimit);
        boolean limitClamped = requestedLimit > MAX_LIMIT || requestedLimit < 1;
        Map<String, Object> result = new LinkedHashMap<>();
        try (Connection c = registry.getResearch().getConnection()) {
            ItemMeta x = item(c, module, xCode);
            ItemMeta y = item(c, module, yCode);
            if (x == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "字典中未找到 X 变量：" + xCode);
            }
            if (y == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "字典中未找到 Y 变量：" + yCode);
            }
            VariableCatalog.Grain gx = grainOf(module, x.ioType());
            VariableCatalog.Grain gy = grainOf(module, y.ioType());
            requireSameGrain(gx, gy);

            VariableService.Scope scope = scopeOf(c, filter, batch);
            String scopeLabel = scope.label();
            boolean global = scope.global();
            String predicate = scope.coveragePredicate(gx);
            long total = baseCount(c, scope, gx);
            boolean mysql = QueryDialect.isMysql(c);

            // 多取一行才能判断是否被截断；两侧都带 limit，不让任一筐把内存撑爆
            List<ValueRow> xRows = valueRows(c, scope, gx, x.id(), predicate, limit + 1);
            List<ValueRow> yRows = valueRows(c, scope, gy, y.id(), predicate, limit + 1);
            PairSample sample = pairSample(xRows, yRows, limit);

            result.put("module", module);
            result.put("xCode", x.code());
            result.put("yCode", y.code());
            result.put("xLabel", x.name());
            result.put("yLabel", y.name());
            result.put("points", sample.points());
            result.put("sampled", sample.sampled());
            result.put("total", total);
            result.put("counted", sample.points().size());
            result.put("candidatePairs", sample.candidatePairs());
            result.put("limit", limit);
            result.put("scope", scopeLabel);
            result.put("filtered", !global);
            result.put("note", pairsNote(scopeLabel, global, gx, total, sample, limit,
                    limitClamped, xRows.size() > limit || yRows.size() > limit));
        } catch (SQLException e) {
            throw new IllegalStateException("散点取数失败：" + e.getMessage(), e);
        }
        return result;
    }

    /** 队列口径只编译一次，与 VariableService.detail 走同一个 Scope */
    private VariableService.Scope scopeOf(Connection c, CohortFilter filter, String batch) {
        return VariableService.Scope.of(c, filter == null ? CohortFilter.empty() : filter,
                db, batch);
    }

    /** 直接复用字典映射表，不复制模块 → 事实表关系 */
    static VariableCatalog.Grain grainOf(String module, String ioType) {
        return VariableCatalog.grain(module, ioType);
    }

    /** 供无连接场景（空 filter）单测口径文案 */
    static VariableService.Scope scopeRef(Connection c, CohortFilter filter,
                                          String database, String batch) {
        return VariableService.Scope.of(c, filter == null ? CohortFilter.empty() : filter,
                database, batch);
    }

    // ================================================================
    // 字段类型与边界（纯逻辑，供单测直接断言）
    // ================================================================

    /** is_number 原值的三态判定。只有字典明确写了 "1"/"0" 才下结论 */
    static String typeOf(String isNumber) {
        if (isNumber == null || isNumber.isBlank()) {
            return "unknown";
        }
        String v = isNumber.trim();
        if ("1".equals(v)) {
            return "number";
        }
        if ("0".equals(v)) {
            return "category";
        }
        return "unknown";
    }

    /** 参考区间字符串转数值；非数值脏值按「未声明」处理，不拿去拼 SQL */
    static BigDecimal bound(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static int clampLimit(int requested) {
        if (requested < 1) {
            return DEFAULT_LIMIT;
        }
        return Math.min(requested, MAX_LIMIT);
    }

    /** 等宽分箱的 key 列表，长度 = bins；末端点闭区间，key 自带档边界 */
    static List<String> bucketKeys(BigDecimal min, BigDecimal max, int bins) {
        List<String> keys = new ArrayList<>();
        if (min == null || max == null || bins < 1) {
            return keys;
        }
        if (min.compareTo(max) == 0) {
            keys.add("[" + fmt(min) + ", " + fmt(max) + "]");
            return keys;
        }
        BigDecimal width = widthOf(min, max, bins);
        for (int i = 0; i < bins; i++) {
            BigDecimal lo = min.add(width.multiply(BigDecimal.valueOf(i)));
            BigDecimal hi = i == bins - 1 ? max
                    : min.add(width.multiply(BigDecimal.valueOf(i + 1L)));
            keys.add("[" + fmt(lo) + ", " + fmt(hi) + (i == bins - 1 ? "]" : ")"));
        }
        return keys;
    }

    /** 与 bucketKeys 同一套边界，算某个值落在第几档 */
    static int bucketIndex(BigDecimal value, BigDecimal min, BigDecimal max, int bins) {
        if (value == null || min == null || max == null || bins < 1) {
            return -1;
        }
        if (max.compareTo(min) == 0) {
            return 0;
        }
        int idx = value.subtract(min)
                .divide(max.subtract(min), 12, RoundingMode.DOWN)
                .multiply(BigDecimal.valueOf(bins)).intValue();
        if (idx < 0) {
            return 0;
        }
        return Math.min(idx, bins - 1);
    }

    private static BigDecimal widthOf(BigDecimal min, BigDecimal max, int bins) {
        return max.subtract(min).divide(BigDecimal.valueOf(bins), 12, RoundingMode.HALF_UP);
    }

    private static String fmt(BigDecimal v) {
        return v == null ? "null" : v.stripTrailingZeros().toPlainString();
    }

    // ================================================================
    // SQL 构造（双方言共用；纯字符串，供单测断言）
    // ================================================================

    /** 分母：维表按实体计数，谓词落在维表主键 id 上 */
    static String baseCountSql(String db, VariableCatalog.Grain g, String basePredicate) {
        return "SELECT COUNT(*) FROM " + db + "." + g.baseTable()
                + " WHERE del_flag = '0'" + (basePredicate == null ? "" : basePredicate);
    }

    /** 元信息：行数、NULL 数、越界数、有效值域，一条聚合搞定 */
    static String metaSql(String db, VariableCatalog.Grain g, long itemId, String predicate,
                          BigDecimal low, BigDecimal high) {
        String v = g.valueExpr();
        String lowCase = low == null ? "1 = 0" : v + " < " + low.toPlainString();
        String highCase = high == null ? "1 = 0" : v + " > " + high.toPlainString();
        String valid = validExpr(v, low, high);
        return "SELECT COUNT(*) AS totalRows,"
                + " SUM(CASE WHEN " + v + " IS NULL THEN 1 ELSE 0 END) AS nullRows,"
                + " SUM(CASE WHEN " + lowCase + " THEN 1 ELSE 0 END) AS lowRows,"
                + " SUM(CASE WHEN " + highCase + " THEN 1 ELSE 0 END) AS highRows,"
                + " MIN(CASE WHEN " + valid + " THEN " + v + " END) AS vmin,"
                + " MAX(CASE WHEN " + valid + " THEN " + v + " END) AS vmax"
                + " FROM " + db + "." + g.factTable()
                + " WHERE del_flag = '0' AND item_id = " + itemId
                + (predicate == null ? "" : predicate);
    }

    /** 分类变量的 DISTINCT 取值频数 */
    static String categoryBucketSql(String db, VariableCatalog.Grain g, long itemId,
                                    String predicate, BigDecimal low, BigDecimal high) {
        String v = g.valueExpr();
        return "SELECT " + v + " AS k, COUNT(*) AS n"
                + " FROM " + db + "." + g.factTable()
                + " WHERE del_flag = '0' AND item_id = " + itemId
                + (predicate == null ? "" : predicate)
                + " AND " + validExpr(v, low, high)
                + " GROUP BY " + v + " ORDER BY n DESC, k";
    }

    /**
     * 数值变量的等宽分箱 SQL。分档在库里完成，避免把千万行的 item_value 拉回 Java。
     * FLOOR / CASE / 算术都是 MySQL 与 DM8 的共同子集。
     */
    static String numericBucketSql(String db, VariableCatalog.Grain g, long itemId,
                                   String predicate, BigDecimal low, BigDecimal high,
                                   BigDecimal min, BigDecimal max, int bins) {
        String v = g.valueExpr();
        String fromWhere = " FROM " + db + "." + g.factTable()
                + " WHERE del_flag = '0' AND item_id = " + itemId
                + (predicate == null ? "" : predicate)
                + " AND " + validExpr(v, low, high);
        if (min.compareTo(max) == 0) {
            // 观测值域只有一个点时不需要 GROUP BY（DM8 对常量分组的支持不一致），
            // 直接返回单行计数，Java 侧按 bucketKeys 生成唯一的闭区间 key
            return "SELECT 0 AS b, COUNT(*) AS n" + fromWhere;
        }
        BigDecimal width = widthOf(min, max, bins);
        String bucketExpr = "CASE WHEN " + v + " >= " + max.toPlainString()
                + " THEN " + (bins - 1)
                + " ELSE FLOOR((" + v + " - " + min.toPlainString() + ") / "
                + width.toPlainString() + ") END";
        return "SELECT " + bucketExpr + " AS b, COUNT(*) AS n" + fromWhere
                + " GROUP BY " + bucketExpr + " ORDER BY b";
    }

    /**
     * 逐行取值：只取粒度列与 item_value，限定 item_id 走索引，并加行数上限。
     * 方言差异交给 {@link QueryDialect#limit} 统一处理。
     */
    static String valueRowsSql(String db, VariableCatalog.Grain g, long itemId,
                               String predicate, boolean mysql, int limit) {
        String base = "SELECT " + g.grainColumn() + " AS gid, " + g.valueExpr() + " AS v"
                + " FROM " + db + "." + g.factTable()
                + " WHERE del_flag = '0' AND item_id = " + itemId
                + (predicate == null ? "" : predicate)
                + " AND " + g.valueExpr() + " IS NOT NULL"
                + " ORDER BY " + g.grainColumn();
        return QueryDialect.limit(base, limit, mysql);
    }

    private static String validExpr(String valueExpr, BigDecimal low, BigDecimal high) {
        return valueExpr + " IS NOT NULL"
                + (low == null ? "" : " AND " + valueExpr + " >= " + low.toPlainString())
                + (high == null ? "" : " AND " + valueExpr + " <= " + high.toPlainString());
    }

    // ================================================================
    // 粒度一致性（纯逻辑）
    // ================================================================

    /**
     * 散点与分组图的硬前提：两个变量必须同事实表、同粒度列、同 io 方向。
     * io 的入量在 fact_input、出量在 fact_output，按 stay_id join 会拼出假的点。
     */
    static void requireSameGrain(VariableCatalog.Grain x, VariableCatalog.Grain y) {
        if (x == null || y == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "散点要求两个变量来自同一事实表：其中一个变量没有可用事实表");
        }
        if (!x.factTable().equals(y.factTable())
                || !x.grainColumn().equals(y.grainColumn())
                || !Objects.equals(x.ioType(), y.ioType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "散点要求两个变量来自同一事实表：" + x.factTable() + " 与 " + y.factTable()
                            + " 的粒度不同，无法按同一实体配对");
        }
    }

    // ================================================================
    // 取数与聚合内部实现
    // ================================================================

    private ItemMeta item(Connection c, String module, String code) throws SQLException {
        String sql = "SELECT id, item_code, item_name, item_unit, is_number, io_type,"
                + " val_min, val_max FROM " + db + ".dim_item"
                + " WHERE del_flag = '0' AND source_module = ? AND item_code = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, module);
            ps.setString(2, code);
            ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ItemMeta(rs.getLong("id"), rs.getString("item_code"),
                        rs.getString("item_name"), rs.getString("item_unit"),
                        rs.getString("is_number"), rs.getString("io_type"),
                        rs.getString("val_min"), rs.getString("val_max"));
            }
        }
    }

    private long baseCount(Connection c, VariableService.Scope scope,
                           VariableCatalog.Grain g) throws SQLException {
        String sql = baseCountSql(db, g, scope.basePredicate(g));
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            scope.bind(ps);
            ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private Meta meta(Connection c, VariableService.Scope scope, VariableCatalog.Grain g,
                      long itemId, String predicate, BigDecimal low, BigDecimal high)
            throws SQLException {
        String sql = metaSql(db, g, itemId, predicate, low, high);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            scope.bind(ps);
            ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                // 必须先 next() 才有「当前行」。COUNT(*) 一定返回一行，但
                // 少了这一步不是「读到 0」而是直接抛：
                //   SQLException: wrong row position
                // （MariaDB 驱动在 currentRow 为空时读列就报这个）。
                if (!rs.next()) {
                    return new Meta(0L, 0L, 0L, 0L, null, null);
                }
                return new Meta(rs.getLong("totalRows"), rs.getLong("nullRows"),
                        rs.getLong("lowRows"), rs.getLong("highRows"),
                        decimal(rs, "vmin"), decimal(rs, "vmax"));
            }
        }
    }

    /**
     * 是否有一行有效值。分类变量的 item_value 可能是文本，decimal() 解析不出
     * MIN/MAX；空结果必须按「有效行数」判断，不能拿 min/max 是否为 null 代替。
     */
    static boolean hasValidRows(Meta meta) {
        return meta.rows() > meta.nullRows() + meta.lowRows() + meta.highRows();
    }

    private static BigDecimal decimal(ResultSet rs, String column) throws SQLException {
        Object raw = rs.getObject(column);
        if (raw == null) {
            return null;
        }
        if (raw instanceof BigDecimal bd) {
            return bd;
        }
        if (raw instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        return bound(String.valueOf(raw));
    }

    private List<Map<String, Object>> plainBuckets(Connection c, VariableService.Scope scope,
                                                   VariableCatalog.Grain g, long itemId,
                                                   String predicate, BigDecimal low,
                                                   BigDecimal high, Meta meta, String type)
            throws SQLException {
        if (!hasValidRows(meta)) {
            return List.of();
        }
        // 数值型字典项里混着解析不出数值的文本（如「阴性」「未查」）时，
        // MIN/MAX 取不到数，meta.min()/max() 为 null。此时按分类退化处理，
        // 否则 numericBucketSql 里的 min.compareTo(max) 会直接 NPE ——
        // 而「字段被标成数值、库里却有文本」正是 is_number 三态里最常见的一种。
        if ("category".equals(type) || meta.min() == null || meta.max() == null) {
            String sql = categoryBucketSql(db, g, itemId, predicate, low, high);
            List<Map<String, Object>> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                scope.bind(ps);
                ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(bucket(rs.getString("k"), rs.getLong("n"), null));
                    }
                }
            }
            out.sort(Comparator.comparingLong((Map<String, Object> b) ->
                    ((Number) b.get("count")).longValue()).reversed()
                    .thenComparing(b -> String.valueOf(b.get("key"))));
            return out;
        }
        String sql = numericBucketSql(db, g, itemId, predicate, low, high,
                meta.min(), meta.max(), DEFAULT_BUCKETS);
        List<String> keys = bucketKeys(meta.min(), meta.max(), DEFAULT_BUCKETS);
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            scope.bind(ps);
            ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int idx = rs.getInt("b");
                    String key = idx >= 0 && idx < keys.size() ? keys.get(idx)
                            : "[" + fmt(meta.min()) + ", " + fmt(meta.max()) + "]";
                    out.add(bucket(key, rs.getLong("n"), null));
                }
            }
        }
        out.sort(Comparator.comparing(b -> String.valueOf(b.get("key"))));
        return out;
    }

    /**
     * 分组图：两路行集按粒度列 join 后聚合。
     * 分组字段可能有多次记录，同一 gid 取第一条（SQL 已按粒度列排序，稳定）。
     */
    private List<Map<String, Object>> groupedBuckets(List<ValueRow> primary,
                                                     List<ValueRow> series,
                                                     Meta meta, String type) {
        Map<String, String> seriesByGid = new LinkedHashMap<>();
        for (ValueRow r : series) {
            seriesByGid.putIfAbsent(r.gid(), r.raw());
        }
        Map<GroupKey, Long> counts = new LinkedHashMap<>();
        for (ValueRow r : primary) {
            if ("category".equals(type) ? r.raw() == null : r.numeric() == null) {
                continue;
            }
            String seriesValue = seriesByGid.get(r.gid());
            if (seriesValue == null) {
                continue;
            }
            String key = "category".equals(type) ? r.raw() : bucketKeyAt(r.numeric(), meta);
            counts.merge(new GroupKey(key, seriesValue), 1L, Long::sum);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<GroupKey, Long> e : counts.entrySet()) {
            out.add(bucket(e.getKey().key(), e.getValue(), e.getKey().series()));
        }
        out.sort(Comparator.comparing((Map<String, Object> b) -> String.valueOf(b.get("key")))
                .thenComparing(b -> String.valueOf(b.get("series"))));
        return out;
    }

    private String bucketKeyAt(BigDecimal v, Meta meta) {
        List<String> keys = bucketKeys(meta.min(), meta.max(), DEFAULT_BUCKETS);
        int idx = bucketIndex(v, meta.min(), meta.max(), DEFAULT_BUCKETS);
        return idx >= 0 && idx < keys.size() ? keys.get(idx) : "";
    }

    private long countMissingSeries(List<ValueRow> primary, List<ValueRow> series,
                                    String type) {
        Map<String, String> seriesByGid = new LinkedHashMap<>();
        for (ValueRow r : series) {
            seriesByGid.putIfAbsent(r.gid(), r.raw());
        }
        long missing = 0L;
        for (ValueRow r : primary) {
            if ("category".equals(type) ? r.raw() == null : r.numeric() == null) {
                continue;
            }
            if (!seriesByGid.containsKey(r.gid())) {
                missing++;
            }
        }
        return missing;
    }

    private List<ValueRow> valueRows(Connection c, VariableService.Scope scope,
                                     VariableCatalog.Grain g, long itemId, String predicate,
                                     int cap) throws SQLException {
        String sql = valueRowsSql(db, g, itemId, predicate, QueryDialect.isMysql(c), cap);
        List<ValueRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            scope.bind(ps);
            ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ValueRow(rs.getString("gid"), rs.getString("v"),
                            decimal(rs, "v")));
                }
            }
        }
        return rows;
    }

    private static Map<String, Object> bucket(String key, long count, String series) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("key", key);
        if (series != null) {
            b.put("series", series);
        }
        b.put("count", count);
        return b;
    }

    /** 在 Java 侧按 gid 配对；不写事实表自连接 */
    static PairSample pairSample(List<ValueRow> xRows, List<ValueRow> yRows, int limit) {
        Map<String, Queue<BigDecimal>> yByGid = new LinkedHashMap<>();
        for (ValueRow r : yRows) {
            if (r.numeric() != null) {
                yByGid.computeIfAbsent(r.gid(), k -> new ArrayDeque<>()).add(r.numeric());
            }
        }
        List<List<Number>> points = new ArrayList<>();
        int candidates = 0;
        boolean scanCapped = false;
        int scanCap = Math.max(limit * 4, limit);
        outer:
        for (ValueRow r : xRows) {
            if (r.numeric() == null) {
                continue;
            }
            Queue<BigDecimal> ys = yByGid.get(r.gid());
            if (ys == null) {
                continue;
            }
            for (BigDecimal y : ys) {
                candidates++;
                if (points.size() < limit) {
                    points.add(List.<Number>of(r.numeric(), y));
                }
                if (candidates >= scanCap) {
                    scanCapped = true;
                    break outer;
                }
            }
        }
        boolean sampled = candidates > limit || scanCapped;
        return new PairSample(points, sampled, candidates, scanCapped);
    }

    static String aggregateNote(String scopeLabel, boolean global, VariableCatalog.Grain g,
                                 long total, long counted, long nullRows, long outOfRange,
                                 boolean empty, boolean grouped, boolean seriesSampled,
                                 long seriesMissing, String type) {
        StringBuilder sb = new StringBuilder();
        if (empty) {
            sb.append(global ? "该变量在全库无记录" : "该变量在当前队列无记录").append("；");
        }
        sb.append("分母：队列「").append(scopeLabel).append("」下 ")
                .append(g.baseTable()).append(" 共 ").append(total)
                .append(" 个实体（停留或住院，不是事实表行数）；")
                .append("进图：").append(counted).append(" 行有效 item_value；")
                .append("排除：").append(nullRows + outOfRange).append(" 行（NULL ")
                .append(nullRows);
        if (outOfRange > 0) {
            sb.append(" / 越界 ").append(outOfRange);
        }
        sb.append("）；");
        if ("number".equals(type) || "unknown".equals(type)) {
            sb.append("按观测值域等宽分 ").append(DEFAULT_BUCKETS).append(" 档，")
                    .append("不按 dim_item 参考区间过滤（超出参考区间的值照常进图，落在两端的长尾上）；");
            if ("unknown".equals(type)) {
                sb.append(UNKNOWN_TYPE_HINT).append("；");
            }
        } else {
            sb.append("按 item_value 的 DISTINCT 取值分组；");
        }
        if (grouped) {
            sb.append("分组变量按同一粒度列 join，最多读取 ").append(SERIES_ROW_LIMIT)
                    .append(" 行/侧");
            if (seriesSampled) {
                sb.append("，本次已触及上限，分组计数为窗口内结果");
            }
            if (seriesMissing > 0) {
                sb.append("，另有 ").append(seriesMissing).append(" 行因缺分组值未入图");
            }
            sb.append("；");
        }
        sb.append("counted/excluded 是事实表行数，分母是实体数，两者口径不同，不能相减。");
        return sb.toString();
    }

    private String pairsNote(String scopeLabel, boolean global, VariableCatalog.Grain g,
                             long total, PairSample sample, int limit, boolean limitClamped,
                             boolean rowsTruncated) {
        StringBuilder sb = new StringBuilder();
        sb.append("分母：队列「").append(scopeLabel).append("」下 ")
                .append(g.baseTable()).append(" 共 ").append(total)
                .append(" 个实体（不是散点行数）；")
                .append("成对非空 ").append(sample.points().size()).append(" 行；");
        if (sample.sampled()) {
            sb.append("抽样 ").append(sample.points().size()).append(" / 总数 ")
                    .append(sample.candidatePairs())
                    .append("（总数为本次取数窗口内的候选配对；两侧各最多读 ")
                    .append(limit).append(" 行）");
            if (rowsTruncated || sample.scanCapped()) {
                sb.append("，且已触及取数上限，图上点少不代表队列里没有数据");
            }
        } else {
            sb.append("未抽样，候选配对 ").append(sample.candidatePairs()).append(" 行全部入图");
        }
        sb.append("；两个变量同属 ").append(g.factTable()).append("，按 ")
                .append(g.grainColumn()).append(" 配对，未做事实表自连接。");
        if (limitClamped) {
            sb.append("；请求的 limit 已收敛到 [1, ").append(MAX_LIMIT).append("]。");
        }
        if (global) {
            sb.append("当前为全库口径（未带 filter）。");
        }
        return sb.toString();
    }

    // ================================================================
    // 内部数据类型
    // ================================================================

    /** 元信息：rows 是事实表行数，min/max 仅统计有效值 */
    record Meta(long rows, long nullRows, long lowRows, long highRows,
                BigDecimal min, BigDecimal max) {
    }

    /** dim_item 的一行原始值。isNumber 保留原值，不提前归一化 */
    record ItemMeta(long id, String code, String name, String unit, String isNumber,
                    String ioType, String valMin, String valMax) {
    }

    /** 逐行取值。category 用 raw，number/unknown 用 numeric */
    record ValueRow(String gid, String raw, BigDecimal numeric) {
    }

    /** 分组桶的复合键 */
    private record GroupKey(String key, String series) {
    }

    /** 散点抽样结果。candidatePairs 是窗口内配对数，不是全库配对总数 */
    record PairSample(List<List<Number>> points, boolean sampled,
                      int candidatePairs, boolean scanCapped) {
    }
}
