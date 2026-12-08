package com.ccr.etl.gateway;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.GatewayProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.Reconciliation;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class ObservationGateway {
    static final int RUN_LIMIT = 2_000;
    private static final int PREVIEW_LIMIT = 20;
    private static final String VERSION_COLUMNS = "channel_code, revision_no, ds_code, source_table, record_col,"
            + " patient_col, code_col, value_col, unit_col, time_col, auto_col, cursor_col, start_time,"
            + " config_status, endpoint_hash";

    public record Version(int revision, String status, ObservationMapping mapping, String endpointHash) { }
    public record Run(String batch, String channel, int revision, String status, LocalDateTime started,
                      Integer count, boolean more, String error) { }
    public record Channel(String sourceName, ObservationMapping mapping, int revision, boolean scheduled, Run latestRun) { }
    public record Details(ObservationMapping mapping, int revision, String status) { }

    private static final RowMapper<Version> VERSION = (rs, i) -> new Version(rs.getInt("revision_no"),
            rs.getString("config_status"), new ObservationMapping(rs.getString("channel_code"),
            rs.getString("ds_code"), rs.getString("source_table"), rs.getString("record_col"),
            rs.getString("patient_col"), rs.getString("code_col"), rs.getString("value_col"), rs.getString("unit_col"),
            rs.getString("time_col"), rs.getString("auto_col"), rs.getString("cursor_col"),
            rs.getTimestamp("start_time").toLocalDateTime()), rs.getString("endpoint_hash"));
    private static final RowMapper<Run> RUN = (rs, i) -> {
        int count = rs.getInt("row_count");
        Integer loaded = rs.wasNull() ? null : count;
        return new Run(rs.getString("load_batch"), rs.getString("channel_code"), rs.getInt("revision_no"),
                rs.getString("run_status"), rs.getTimestamp("start_time").toLocalDateTime(), loaded,
                "1".equals(rs.getString("has_more")), rs.getString("last_error"));
    };

    private final DataSourceRegistry registry;
    private final GatewayProperties properties;
    private final GatewaySource source;
    private final String core;
    private final String stg;

    public ObservationGateway(DataSourceRegistry registry, DataSourceProperties dataSources,
                              GatewayProperties properties, GatewaySource source) {
        this.registry = registry;
        this.properties = properties;
        this.source = source;
        this.core = dataSources.getResearch().getSchemas().getCore();
        this.stg = dataSources.getResearch().getSchemas().getStg();
    }

    public boolean enabled() {
        return properties.observationChannel() != null && !properties.observationChannel().isBlank();
    }

    private JdbcTemplate jdbc() {
        JdbcTemplate j = new JdbcTemplate(registry.getResearch());
        j.setQueryTimeout(30);
        return j;
    }

    private TransactionTemplate transaction() {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(registry.getResearch()));
        tx.setTimeout(60);
        return tx;
    }

    private String versions() { return core + ".job_etl_gateway_mapping"; }
    private String runs() { return core + ".job_etl_gateway_run"; }

    public List<Map<String, Object>> sources() {
        return jdbc().query("SELECT ds_code, ds_name, db_type FROM " + core
                        + ".job_datasource WHERE db_role = 'SOURCE' AND enabled = '1' AND del_flag = '0' ORDER BY ds_code",
                (rs, i) -> Map.of("code", rs.getString(1), "name", rs.getString(2), "type", rs.getString(3),
                        "available", source.configured(rs.getString(1), rs.getString(3)), "tables", source.tables(rs.getString(1))));
    }

    public List<Details> mappings() {
        return jdbc().query("SELECT " + VERSION_COLUMNS + " FROM " + versions() + " v WHERE revision_no = ("
                        + "SELECT MAX(r.revision_no) FROM " + versions() + " r WHERE r.channel_code = v.channel_code)"
                        + " ORDER BY channel_code", VERSION).stream().map(ObservationGateway::details).toList();
    }

    public Details version(String channel, int revision) {
        return details(get(jdbc(), channel, revision));
    }

    public Map<String, Object> preview(ObservationMapping mapping) {
        requireSource(mapping.sourceCode());
        try {
            var page = source.read(mapping, new GatewaySource.Cursor(mapping.startTime(), null), PREVIEW_LIMIT);
            validateMappedKeys(mapping, page.rows());
            return Map.of("sampleRows", page.rows().size(), "more", page.more(), "fields", mapping.fields());
        } catch (SQLException e) {
            throw new IllegalArgumentException(sqlFailure("源库试抽失败，请检查网络、授权、视图及字段类型", e));
        }
    }

    public Details save(ObservationMapping mapping, String actor) {
        requireSource(mapping.sourceCode());
        return transaction().execute(status -> {
            JdbcTemplate j = jdbc();
            lockChannel(j, mapping.channelCode());
            Version newest = latest(j, mapping.channelCode(), false);
            Version published = latest(j, mapping.channelCode(), true);
            if (published != null && !mapping.sameCursor(published.mapping())) {
                throw new IllegalArgumentException("已发布通道的源库、表、记录键或游标口径变更时，请新建通道");
            }
            int revision = newest == null ? 1 : newest.revision() + 1;
            j.update("INSERT INTO " + versions() + " (" + VERSION_COLUMNS + ", create_by, create_time)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'DRAFT',NULL,?,?)",
                    mapping.channelCode(), revision, mapping.sourceCode(), mapping.sourceTable(), mapping.recordId(),
                    mapping.patientId(), mapping.itemCode(), mapping.itemValue(), mapping.itemUnit(), mapping.itemTime(),
                    mapping.isAuto(), mapping.cursorTime(), Timestamp.valueOf(mapping.startTime()), actor, Timestamp.valueOf(LocalDateTime.now()));
            return new Details(mapping, revision, "DRAFT");
        });
    }

    public Details publish(String channel, int revision, String actor) {
        JdbcTemplate j = jdbc();
        Version draft = get(j, channel, revision);
        String endpoint = requireSource(draft.mapping().sourceCode());
        preview(draft.mapping());
        return transaction().execute(status -> {
            lockChannel(j, channel);
            Version newest = latest(j, channel, false);
            if (newest == null || newest.revision() != revision || !"DRAFT".equals(newest.status())) {
                throw new IllegalArgumentException("只能发布当前草稿，请刷新通道列表");
            }
            Version prior = latest(j, channel, true);
            if (prior != null && !Objects.equals(prior.endpointHash(), endpoint)) {
                throw new IllegalArgumentException("源连接地址或 Schema 已变更，请新建通道以建立独立水位");
            }
            j.update("UPDATE " + versions() + " SET config_status = 'PUBLISHED', endpoint_hash = ?,"
                            + " update_by = ?, update_time = ? WHERE channel_code = ? AND revision_no = ?",
                    endpoint, actor, Timestamp.valueOf(LocalDateTime.now()), channel, revision);
            return new Details(draft.mapping(), revision, "PUBLISHED");
        });
    }

    private static Details details(Version version) {
        return new Details(version.mapping(), version.revision(), version.status());
    }

    public List<Channel> lineage() {
        JdbcTemplate j = jdbc();
        return j.query("SELECT " + VERSION_COLUMNS + " FROM " + versions() + " v WHERE config_status = 'PUBLISHED'"
                        + " AND revision_no = (SELECT MAX(r.revision_no) FROM " + versions() + " r"
                        + " WHERE r.channel_code = v.channel_code AND r.config_status = 'PUBLISHED') ORDER BY channel_code",
                VERSION).stream().map(v -> {
                    var m = v.mapping();
                    String name = j.query("SELECT ds_name FROM " + core + ".job_datasource WHERE ds_code = ? AND del_flag='0'",
                            (rs, i) -> rs.getString(1), m.sourceCode()).stream().findFirst().orElse(m.sourceCode());
                    return new Channel(name, m, v.revision(), m.channelCode().equals(properties.observationChannel()),
                            history(m.channelCode(), 1).stream().findFirst().orElse(null));
                }).toList();
    }

    public List<Run> history(String channel, int limit) {
        JdbcTemplate j = jdbc();
        j.setMaxRows(limit);
        return j.query("SELECT load_batch, channel_code, revision_no, run_status, start_time, row_count, has_more, last_error"
                        + " FROM " + runs() + " WHERE channel_code = ? ORDER BY start_time DESC, id DESC", RUN, channel);
    }

    public Reconciliation execute(EtlTask task) {
        String channel = properties.observationChannel();
        JdbcTemplate j = jdbc();
        LocalDateTime started = LocalDateTime.now();
        Version[] attempted = new Version[1];
        try {
            return transaction().execute(status -> {
                lockChannel(j, channel);
                Version v = latest(j, channel, true);
                if (v == null) throw new IllegalStateException("部署选定的观测抽取通道尚未发布：" + channel);
                attempted[0] = v;
                var sealed = j.query("SELECT load_batch, channel_code, revision_no, run_status, start_time, row_count, has_more, last_error"
                                + " FROM " + runs() + " WHERE run_key = ?", RUN, "S:" + task.loadBatch());
                String target = stg + "." + ObservationMapping.TARGET;
                Integer existing = j.queryForObject("SELECT COUNT(*) FROM " + target + " WHERE load_batch = ?",
                        Integer.class, task.loadBatch());
                if (!sealed.isEmpty()) {
                    Run run = sealed.getFirst();
                    if (!channel.equals(run.channel())) throw new IllegalStateException("该批次已由其他观测通道发布");
                    if (!Objects.equals(existing, run.count())) throw new IllegalStateException("已发布批次与落地行数不符");
                    return result(task, run.count(), run.more());
                }
                if (!Objects.equals(v.endpointHash(), requireSource(v.mapping().sourceCode()))) {
                    throw new IllegalStateException("抽取端点已变更，需新建通道，当前水位保持原状");
                }
                if (existing != null && existing > 0) {
                    throw new IllegalStateException("目标批次已经存在观测落地数据，需使用新批次切换抽取来源");
                }
                var cursor = checkpoint(v.mapping());
                GatewaySource.Page page;
                try {
                    page = source.read(v.mapping(), cursor, RUN_LIMIT);
                } catch (SQLException e) {
                    throw new IllegalStateException(sqlFailure("源库抽取失败", e));
                }
                validateMappedKeys(v.mapping(), page.rows());
                if (!page.rows().isEmpty()) {
                    int[][] counts = j.batchUpdate("INSERT INTO " + target
                            + " (src_record_id, src_patient_id, item_code, item_value, item_unit, item_time, is_auto,"
                            + " src_del_flag, del_flag, load_batch, create_time) VALUES (?,?,?,?,?,?,?,'0','0',?,?)",
                            page.rows(), 250, (ps, row) -> {
                                ps.setString(1, recordKey(channel, row.key()));
                                ps.setString(2, row.patient());
                                ps.setString(3, row.code());
                                ps.setString(4, row.value());
                                ps.setString(5, row.unit());
                                ps.setTimestamp(6, Timestamp.valueOf(row.observed()));
                                ps.setString(7, row.automatic());
                                ps.setString(8, task.loadBatch());
                                ps.setTimestamp(9, Timestamp.valueOf(started));
                            });
                    for (int[] chunk : counts) for (int count : chunk) {
                        if (count != 1 && count != java.sql.Statement.SUCCESS_NO_INFO) {
                            throw new IllegalStateException("目标库批量写入返回异常行数");
                        }
                    }
                    cursor = page.rows().getLast().cursor();
                }
                int read = page.rows().size();
                Integer stored = j.queryForObject("SELECT COUNT(*) FROM " + target + " WHERE load_batch = ?",
                        Integer.class, task.loadBatch());
                if (!Objects.equals(stored, read)) throw new IllegalStateException("抽取与落地行数不一致，水位未推进");
                insertRun(j, task, v, started, "SUCCESS", read, page.more(), cursor, null);
                return result(task, read, page.more());
            });
        } catch (RuntimeException e) {
            String reason = e instanceof DataAccessException ? "科研库写入或事务失败，水位未推进" : e.getMessage();
            if (attempted[0] != null) {
                try { insertRun(j, task, attempted[0], started, "FAILED", null, false, null, reason); }
                catch (RuntimeException loggingFailure) { e.addSuppressed(loggingFailure); }
            }
            throw new IllegalStateException(reason);
        }
    }

    private void insertRun(JdbcTemplate j, EtlTask task, Version v, LocalDateTime started, String status,
                           Integer rows, boolean more, GatewaySource.Cursor cursor, String reason) {
        j.update("INSERT INTO " + runs() + " (run_key, channel_code, revision_no, load_batch, run_status, start_time, end_time,"
                        + " row_count, has_more, cursor_time, cursor_key, last_error) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                "SUCCESS".equals(status) ? "S:" + task.loadBatch() : "F:" + UUID.randomUUID(),
                v.mapping().channelCode(), v.revision(), task.loadBatch(), status, Timestamp.valueOf(started),
                Timestamp.valueOf(LocalDateTime.now()), rows, more ? "1" : "0",
                cursor == null ? null : Timestamp.valueOf(cursor.time()), cursor == null ? null : cursor.key(), reason);
    }

    private GatewaySource.Cursor checkpoint(ObservationMapping m) {
        JdbcTemplate bounded = jdbc();
        bounded.setMaxRows(1);
        return bounded.query("SELECT cursor_time, cursor_key FROM " + runs()
                        + " WHERE channel_code = ? AND run_status = 'SUCCESS' ORDER BY id DESC",
                (rs, i) -> new GatewaySource.Cursor(rs.getTimestamp(1).toLocalDateTime(), rs.getString(2)),
                m.channelCode()).stream().findFirst().orElse(new GatewaySource.Cursor(m.startTime(), null));
    }

    private static Reconciliation result(EtlTask task, int read, boolean more) {
        return new Reconciliation(task.taskCode(), task.loadBatch(), read, read, 0, 0,
                more ? List.of("已达到本轮行数上限，剩余数据从当前水位在下一轮继续") : List.of());
    }

    private static String recordKey(String channel, String original) {
        return "gw:" + channel + ":" + original;
    }

    private static void validateMappedKeys(ObservationMapping m, List<GatewaySource.Row> rows) {
        for (var row : rows) {
            if (recordKey(m.channelCode(), row.key()).length() > 96) {
                throw new IllegalArgumentException("带通道前缀的记录键超过 96 字符，请在源视图提供更短的稳定键");
            }
            if (!row.patient().matches("[0-9]{1,18}")) {
                throw new IllegalArgumentException("患者字段必须是已完成院内映射的 ICU 数值键");
            }
        }
    }

    private String requireSource(String code) {
        var types = jdbc().query("SELECT db_type FROM " + core + ".job_datasource"
                        + " WHERE ds_code = ? AND db_role = 'SOURCE' AND enabled = '1' AND del_flag = '0'",
                (rs, i) -> rs.getString(1), code);
        if (types.isEmpty() || !source.configured(code, types.getFirst())) {
            throw new IllegalArgumentException("该数据源未启用，或服务端尚未配置匹配的只读连接");
        }
        return source.endpointIdentity(code);
    }

    private void lockChannel(JdbcTemplate j, String code) {
        j.queryForList("SELECT revision_no FROM " + versions() + " WHERE channel_code = ? AND revision_no = 1 FOR UPDATE", code);
    }

    private Version latest(JdbcTemplate j, String code, boolean published) {
        String filter = published ? " AND config_status = 'PUBLISHED'" : "";
        return j.query("SELECT " + VERSION_COLUMNS + " FROM " + versions() + " WHERE channel_code = ? AND revision_no = ("
                        + "SELECT MAX(revision_no) FROM " + versions() + " WHERE channel_code = ?" + filter + ")",
                VERSION, code, code).stream().findFirst().orElse(null);
    }

    private Version get(JdbcTemplate j, String code, int revision) {
        return j.query("SELECT " + VERSION_COLUMNS + " FROM " + versions() + " WHERE channel_code = ? AND revision_no = ?",
                VERSION, code, revision).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("找不到该配置版本"));
    }

    private static String sqlFailure(String message, SQLException e) {
        String state = e.getSQLState();
        return message + "（JDBC " + (state == null || !state.matches("[A-Z0-9]{5}") ? "未知状态" : state)
                + " / " + e.getErrorCode() + "）";
    }
}
