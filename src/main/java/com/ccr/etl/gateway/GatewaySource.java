package com.ccr.etl.gateway;

import com.ccr.config.GatewayProperties;
import com.ccr.config.DataSourceProperties;
import com.ccr.config.DeploymentProperties;
import com.ccr.db.SourceReadOnlyGuard;
import com.ccr.etl.stg.StgMappings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Set;

@Component
class GatewaySource {
    static final String BUILTIN = "builtin-icu-observation";
    record Column(String name, String type, String role) { }
    record QueryPlan(String initialSql, String continuationSql, String initialParameter) { }
    record Cursor(LocalDateTime time, String key) { }
    record Row(String key, String patient, String code, String value, String unit,
               LocalDateTime observed, String automatic, Cursor cursor) { }
    record Page(List<Row> rows, boolean more) { }

    private final GatewayProperties properties;
    private final GatewayProperties.Source builtin;

    @Autowired
    GatewaySource(GatewayProperties properties, DataSourceProperties dataSources, DeploymentProperties deployment) {
        this.properties = properties;
        var icu = dataSources.getIcu();
        builtin = deployment.isSkipDbChecks() || icu == null || !icu.isReadonly() ? null
                : new GatewayProperties.Source(icu.getUrl(), icu.getUsername(), icu.getPassword(), icu.getSchema(),
                        Set.of(StgMappings.observe().srcTable()));
    }

    GatewaySource(GatewayProperties properties) {
        this.properties = properties;
        this.builtin = null;
    }

    private GatewayProperties.Source source(String code) {
        return BUILTIN.equals(code) ? builtin : properties.sources().get(code);
    }

    String builtinType() {
        if (builtin == null || builtin.url() == null) return null;
        if (builtin.url().startsWith("jdbc:dm://")) return "DM8";
        if (builtin.url().startsWith("jdbc:mariadb://")) return "MARIADB";
        return null;
    }

    boolean configured(String sourceCode, String dbType) {
        var source = source(sourceCode);
        if (source == null || source.url() == null || source.username() == null || source.username().isBlank()
                || source.password() == null || source.password().isEmpty() || source.schema() == null
                || source.tables().isEmpty()) return false;
        return switch (dbType) {
            case "DM8" -> source.url().startsWith("jdbc:dm://");
            case "MYSQL", "MARIADB" -> source.url().startsWith("jdbc:mariadb://");
            default -> false;
        };
    }

    List<String> tables(String code) {
        var source = source(code);
        return source == null ? List.of() : source.tables().stream().sorted().toList();
    }

    String endpointIdentity(String sourceCode) {
        var source = source(sourceCode);
        return digest(source.url() + '\0' + source.schema());
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    Page read(ObservationMapping m, Cursor after, int limit) throws SQLException {
        String table = qualifiedTable(m.sourceCode(), m.sourceTable());
        var source = source(m.sourceCode());
        boolean dm = source.url().startsWith("jdbc:dm://");
        try (Connection c = openReadOnly(source)) {
            int idType = validateProjection(c, table, m);
            String query = select(table, m, after.key() != null, dm, limit + 1);
            try (PreparedStatement ps = c.prepareStatement(query)) {
                ps.setQueryTimeout(20);
                ps.setMaxRows(limit + 1);
                ps.setFetchSize(Math.min(limit, 250));
                ps.setTimestamp(1, Timestamp.valueOf(after.time()));
                if (after.key() != null) {
                    ps.setTimestamp(2, Timestamp.valueOf(after.time()));
                    if (idType == Types.BIGINT) ps.setLong(3, Long.parseLong(after.key()));
                    else ps.setString(3, after.key());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return readRows(rs, limit);
                }
            }
        }
    }

    List<Column> columns(String code, String object) throws SQLException {
        String table = qualifiedTable(code, object);
        try (Connection connection = openReadOnly(source(code));
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + table + " WHERE 1 = 0")) {
            statement.setQueryTimeout(5);
            try (ResultSet result = statement.executeQuery()) {
                var metadata = result.getMetaData();
                List<Column> columns = new ArrayList<>();
                for (int i = 1; i <= metadata.getColumnCount(); i++) {
                    String name = metadata.getColumnLabel(i);
                    if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) continue;
                    int type = metadata.getColumnType(i);
                    String role = type == Types.TIMESTAMP ? "time" : (isRecordKey(type) ? "key" : "value");
                    columns.add(new Column(name, metadata.getColumnTypeName(i), role));
                }
                return columns;
            }
        }
    }

    QueryPlan queryPlan(ObservationMapping mapping, int limit) {
        var code = mapping.sourceCode();
        String table = qualifiedTable(code, mapping.sourceTable());
        boolean dm = source(code).url().startsWith("jdbc:dm://");
        return new QueryPlan(select(table, mapping, false, dm, limit + 1),
                select(table, mapping, true, dm, limit + 1), mapping.startTime().toString());
    }

    private String qualifiedTable(String code, String object) {
        var source = source(code);
        if (source == null || !source.tables().contains(object)) {
            throw new IllegalArgumentException("所选表或视图未获部署配置授权");
        }
        return ObservationMapping.identifier(source.schema()) + "." + ObservationMapping.identifier(object);
    }

    private Connection openReadOnly(GatewayProperties.Source source) throws SQLException {
        Properties credentials = new Properties();
        credentials.setProperty("user", source.username());
        credentials.setProperty("password", source.password());
        credentials.setProperty("connectTimeout", "5000");
        credentials.setProperty("socketTimeout", "25000");
        Connection c = connect(source.url(), credentials);
        try {
            setAndVerifyReadOnly(c, source.url(), source.url().startsWith("jdbc:dm://"));
            return c;
        } catch (SQLException | RuntimeException e) {
            try { c.close(); } catch (SQLException closeFailure) { e.addSuppressed(closeFailure); }
            throw e;
        }
    }

    Connection connect(String url, Properties credentials) throws SQLException {
        return DriverManager.getConnection(url, credentials);
    }

    void setAndVerifyReadOnly(Connection c, String url, boolean dm) throws SQLException {
        c.setReadOnly(true);
        String initSql = SourceReadOnlyGuard.initSqlFor(url);
        if (initSql != null) {
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(5);
                st.execute(initSql);
            }
        }
        if (!SourceReadOnlyGuard.verify(c, !dm)) throw new IllegalArgumentException("源库未确认只读会话");
    }

    private static String projection(ObservationMapping m) {
        return String.join(", ", m.recordId(), m.patientId(), m.itemCode(), m.itemValue(),
                m.itemUnit(), m.itemTime(), m.isAuto(), m.cursorTime());
    }

    private static int validateProjection(Connection c, String table, ObservationMapping m) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + projection(m) + " FROM " + table + " WHERE 1 = 0")) {
            ps.setQueryTimeout(5);
            try (ResultSet rs = ps.executeQuery()) {
                var meta = rs.getMetaData();
                requireTemporal(meta.getColumnType(6));
                requireTemporal(meta.getColumnType(8));
                return switch (meta.getColumnType(1)) {
                    case Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT -> Types.BIGINT;
                    case Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR -> Types.VARCHAR;
                    default -> throw new IllegalArgumentException("记录键需为整数或字符字段；其他类型请在源视图转换");
                };
            }
        }
    }

    private static void requireTemporal(int columnType) {
        if (columnType != Types.TIMESTAMP) throw new IllegalArgumentException("观测时间和增量时间必须为 TIMESTAMP / DATETIME");
    }

    private static boolean isRecordKey(int type) {
        return switch (type) {
            case Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT,
                    Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR -> true;
            default -> false;
        };
    }

    static String select(String table, ObservationMapping m, boolean hasKey, boolean dm, int limit) {
        String time = m.cursorTime();
        String id = m.recordId();
        String filter = hasKey ? "(" + time + " > ? OR (" + time + " = ? AND " + id + " > ?))" : time + " >= ?";
        if (BUILTIN.equals(m.sourceCode())) filter += " AND del_flag = 0";
        String ordered = "SELECT " + projection(m) + " FROM " + table + " WHERE " + filter
                + " ORDER BY " + time + ", " + id;
        return dm ? ordered + " FETCH FIRST " + limit + " ROWS ONLY" : ordered + " LIMIT " + limit;
    }

    private static Page readRows(ResultSet rs, int limit) throws SQLException {
        List<Row> rows = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        while (rs.next()) {
            String key = required(rs.getString(1), 96, "记录唯一键");
            if (!keys.add(key)) throw new IllegalArgumentException("同一批读到重复记录键，请确认源表粒度或修正视图");
            if (rows.size() == limit) return new Page(rows, true);
            String patient = required(rs.getString(2), 96, "ICU 患者键");
            String code = required(rs.getString(3), 96, "项目编码");
            String value = bounded(rs.getString(4), 1500, "观测值");
            String unit = bounded(rs.getString(5), 96, "单位");
            Timestamp observed = rs.getTimestamp(6);
            Timestamp changed = rs.getTimestamp(8);
            if (observed == null || changed == null) throw new IllegalArgumentException("观测时间或增量时间为空");
            if (changed.getNanos() % 1_000 != 0) throw new IllegalArgumentException("增量时间精度最多六位小数");
            String automatic = rs.getString(7);
            if (!"0".equals(automatic) && !"1".equals(automatic)) throw new IllegalArgumentException("记录来源必须转换为 0 或 1");
            rows.add(new Row(key, patient, code, value, unit, observed.toLocalDateTime(), automatic,
                    new Cursor(changed.toLocalDateTime(), key)));
        }
        return new Page(rows, false);
    }

    private static String required(String value, int size, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "为空");
        return bounded(value, size, label);
    }

    private static String bounded(String value, int size, String label) {
        if (value != null && value.length() > size) throw new IllegalArgumentException(label + "超过落地表长度");
        return value;
    }
}
