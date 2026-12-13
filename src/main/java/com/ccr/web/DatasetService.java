package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 分层数据资产的真实统计。
 *
 * <p><b>本类替换掉的是 {@code datasets.html} 里手写死的那 4 行：</b>
 * <pre>
 * ['stg_*',          '落地层', ..., '1,642 行']
 * ['map_/dim_/fact_*','核心层', ..., '6,609 停留']
 * ['derived_*',      '派生层', ..., '12 项指标']
 * ['research_*',     '研究层', ..., '38 个数据集']
 * </pre>
 * 这几个数字全是编的，且与实测不符：{@code dim_stay} 实际 6,623 行、
 * {@code fact_score} 实际 1,130,878 行。页面还写着
 * 「表结构待 002~006 脚本执行」—— 而那时 14 份脚本早已执行完。
 *
 * <p><b>为什么行数取 {@code information_schema} 而不 {@code SELECT COUNT(*)}：</b>
 * {@code fact_observation} 有 8 GB，{@code COUNT(*)} 是全表扫描，
 * 一次页面加载要几十秒且压满 buffer pool，会拖慢同时在跑的查询。
 * {@code information_schema.TABLES.TABLE_ROWS} 对 InnoDB 是统计估算值，
 * 但页面上标注「约」即可 —— 它不是精确报告，不需要精确。
 * <b>但要标注清楚它是估算</b>：把估算值当精确值展示，和不展示是同一类错误。
 *
 * <p><b>DM8 的处理：</b>DM8 无 {@code information_schema}，用 {@code DBA_TABLES.NUM_ROWS}
 * 或 {@code ALL_TABLES}；两者都需要定期 {@code ANALYZE}。取不到时降级为
 * 「行数未知」，绝不填 0 —— 0 会被读成「表是空的」。
 */
@Service
public class DatasetService {

    private static final Logger log = LoggerFactory.getLogger(DatasetService.class);

    /** 合法层前缀。顺序即页面展示顺序（自下而上）。 */
    static final Map<String, String> LAYERS = new LinkedHashMap<>() {{
        put("stg_", "落地层");
        put("map_", "映射层");
        put("dim_", "维表层");
        put("fact_", "事实层");
        put("derived_", "派生层");
        put("research_", "研究层");
        put("job_", "运维层");
    }};

    private final DataSourceRegistry registry;
    private final String db;

    public DatasetService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /**
     * 分层资产总览 + 已登记数据集清单。
     *
     * <p>两部分合并成一个响应：前端一次请求即可渲染整页，
     * 分成两个接口会让页面先显示半张表、再跳一下。
     */
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);

        try (Connection c = registry.getResearch().getConnection()) {
            m.put("layers", layerStats(c));
            m.put("datasets", registeredDatasets(c));
            m.put("rowCountEstimated", true);
            String note = "行数取自 information_schema 统计估算（InnoDB 为近似值），"
                    + "用于判断「表有没有数据」，不作为精确审计依据。"
                    + "需要精确值时请直接 COUNT(*) 或看数据质量页的对账结果。";
            m.put("note", note);
        } catch (SQLException e) {
            log.error("数据集总览查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
        }
        return m;
    }

    /**
     * 按层聚合：表数、估算行数、最近更新时间。
     *
     * <p>聚合在 JDBC 侧做而不是 SQL 侧：{@code information_schema} 的
     * 表名前缀分组在 MySQL 与 DM8 上写法不同，而数据量只有几十行，
     * 在 Java 里分组反而更简单、不用写两套 SQL。
     */
    private List<Map<String, Object>> layerStats(Connection c) throws SQLException {
        // 前缀 -> [表数, 行数, 最大更新时间]
        Map<String, long[]> agg = new LinkedHashMap<>();
        Map<String, java.sql.Timestamp> latest = new LinkedHashMap<>();
        for (String p : LAYERS.keySet()) {
            agg.put(p, new long[]{0, 0});
        }

        boolean mysql = QueryDialect.isMysql(c);
        String sql;
        if (mysql) {
            sql = "SELECT TABLE_NAME AS tn, TABLE_ROWS AS tr, UPDATE_TIME AS ut "
                    + "FROM information_schema.TABLES WHERE TABLE_SCHEMA = ?";
        } else {
            // DM8：ALL_TABLES。NUM_ROWS 需 ANALYZE 后才有值，LAST_ANALYZED 可能为空
            sql = "SELECT TABLE_NAME AS tn, NUM_ROWS AS tr, LAST_ANALYZED AS ut "
                    + "FROM ALL_TABLES WHERE OWNER = UPPER(?)";
        }

        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString("tn");
                    if (name == null) {
                        continue;
                    }
                    String lower = name.toLowerCase();
                    String hit = null;
                    for (String p : LAYERS.keySet()) {
                        if (lower.startsWith(p)) {
                            hit = p;
                            break;
                        }
                    }
                    if (hit == null) {
                        continue; // 无合法前缀的表不计入（可能是不规范的临时表）
                    }
                    long[] cell = agg.get(hit);
                    cell[0]++; // 表数
                    long rows = rs.getLong("tr");
                    if (!rs.wasNull() && rows > 0) {
                        cell[1] += rows;
                    }
                    java.sql.Timestamp ut = rs.getTimestamp("ut");
                    if (ut != null) {
                        java.sql.Timestamp prev = latest.get(hit);
                        if (prev == null || ut.after(prev)) {
                            latest.put(hit, ut);
                        }
                    }
                }
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, String> e : LAYERS.entrySet()) {
            long[] cell = agg.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("prefix", e.getKey());
            row.put("layerName", e.getValue());
            row.put("tableCount", cell[0]);
            // 表数为 0 时行数给 null，不给 0：0 会被读成「有表但空」
            row.put("estimatedRows", cell[0] == 0 ? null : cell[1]);
            java.sql.Timestamp ut = latest.get(e.getKey());
            row.put("lastUpdate", ut == null ? null : ut.toLocalDateTime().toString());
            out.add(row);
        }
        return out;
    }

    /**
     * 已登记的数据集（{@code research_dataset} 表）。
     *
     * <p>表不存在时返回 {@code available:false}，而不是空数组：
     * 「还没有构建过数据集」与「数据集功能没装好」是两种状态，
     * 前端要能区分并给出不同提示。
     */
    private Map<String, Object> registeredDatasets(Connection c) {
        Map<String, Object> slot = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT dataset_code, dataset_name, project_code, table_name, row_count, "
                     + "column_count, build_status, data_layer, last_build_time, description, "
                     + "snapshot_batch "
                     + "FROM " + db + ".research_dataset WHERE del_flag = '0' "
                     + "ORDER BY create_time DESC")) {
            while (rs.next()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("datasetCode", rs.getString("dataset_code"));
                r.put("datasetName", rs.getString("dataset_name"));
                r.put("projectCode", rs.getString("project_code"));
                r.put("tableName", rs.getString("table_name"));
                r.put("rowCount", rs.getLong("row_count"));
                r.put("columnCount", rs.getInt("column_count"));
                r.put("buildStatus", rs.getString("build_status"));
                String table = rs.getString("table_name");
                r.put("frozenBaseline", table != null && table.startsWith("research_ds_t1_")
                        && "ready".equals(rs.getString("build_status")));
                r.put("dataLayer", rs.getString("data_layer"));
                java.sql.Timestamp t = rs.getTimestamp("last_build_time");
                r.put("lastBuildTime", t == null ? null : t.toLocalDateTime().toString());
                r.put("description", rs.getString("description"));
                // 批次随列表返回：出包页要按「本课题 + 同一批」挑数据集，
                // 只给编码与行数的话，用户只能凭记忆认出哪一份是当前口径的
                r.put("snapshotBatch", rs.getString("snapshot_batch"));
                rows.add(r);
            }
            slot.put("available", true);
            slot.put("rows", rows);
        } catch (SQLException e) {
            if (ProjectService.isMissingTable(e)) {
                slot.put("available", false);
                slot.put("note", "数据集登记表尚未创建：请执行 015_research_project.sql。"
                        + "在此之前可以看到分层资产的真实表数，但无法登记/构建数据集。");
            } else {
                log.error("数据集清单查询失败", e);
                slot.put("available", false);
                slot.put("note", "查询失败：" + e.getMessage());
            }
        }
        return slot;
    }

    /**
     * 单表精确行数。供「点开某张表想看确切有多少行」的场景。
     *
     * <p><b>刻意不做成页面默认路径 —— 大表上它是全表扫描。</b>
     * 但这个接口本身并不安全：{@code tableName} 由调用方给出，
     * 只要有人请求 {@code /api/datasets/fact_observation/count}，
     * 就是一次 1,812 万行 / 8 GB 的读盘。院方实例
     * {@code innodb_buffer_pool_size} 仅 128 MB，这一次扫描会把
     * 正在跑的装载吞吐一起拖垮 —— 影响的不只是这次请求。
     *
     * <p>故加两道保护：
     * <ol>
     *   <li><b>先查预计算快照</b>（{@code job_table_stat}）。装载器每批写过真实行数，
     *       读这张几十行的表是常数代价。快照与 {@code COUNT(*)} 同一来源
     *       （装载时的对账行数），不是估算。</li>
     *   <li><b>无快照时设超时</b>。宁可返回「超时，请先跑装载或改用快照」，
     *       也不让一次请求把 buffer pool 刷穿。</li>
     * </ol>
     *
     * <p><b>为什么不去掉回退、只认快照：</b>已有部署可能还没执行 012 脚本，
     * 或该表由人工创建、从未经过装载器。此时直接失败会让「想看确切行数」
     * 彻底不可用；有超时兜底的 COUNT 慢但正确，比不可用强。
     */
    public Map<String, Object> exactRowCount(String tableName) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (tableName == null || !tableName.matches("[A-Za-z0-9_]+")) {
            m.put("error", "表名不合法");
            return m;
        }
        m.put("table", tableName);
        try (Connection c = registry.getResearch().getConnection()) {
            // 第 1 道：优先读快照。这是常规路径，代价常数
            Long snapshot = new com.ccr.etl.TableStat(db, QueryDialect.isMysql(c))
                    .readLatest(c, tableName);
            if (snapshot != null) {
                m.put("exactRows", snapshot);
                m.put("source", "snapshot");
                m.put("note", "来自装载时写入的行数快照（job_table_stat），与对账行数同源");
                return m;
            }

            // 第 2 道：无快照才 COUNT，且必须限时。大表上 15 秒都扫不完时，
            // 与其继续占着 buffer pool，不如如实报错并告诉用户怎么消除这次等待
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*) FROM " + db + "." + tableName)) {
                ps.setQueryTimeout(EXACT_COUNT_TIMEOUT_SECONDS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        m.put("exactRows", rs.getLong(1));
                        m.put("source", "count");
                        m.put("note", "无预计算快照，本次为实时 COUNT。"
                                + "大表（如 fact_observation）会较慢；"
                                + "执行 012_table_stat.sql 并重跑装载后改走快照");
                    }
                }
            } catch (SQLException e) {
                m.put("error", "统计超时或失败：" + e.getMessage()
                        + "。该表可能数据量过大，建议执行 012_table_stat.sql 后重跑装载，"
                        + "改用快照方式读取行数。");
            }
        } catch (SQLException e) {
            m.put("error", "统计失败：" + e.getMessage());
        }
        return m;
    }

    /** 精确计数的超时（秒）。见 {@link #exactRowCount} 的说明 */
    static final int EXACT_COUNT_TIMEOUT_SECONDS = 15;
}
