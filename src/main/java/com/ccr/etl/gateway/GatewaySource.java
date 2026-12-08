package com.ccr.etl.gateway;

import com.ccr.config.GatewayProperties;
import com.ccr.db.SourceReadOnlyGuard;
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
    record Cursor(LocalDateTime time, String key) { }
    record Row(String key, String patient, String code, String value, String unit,
               LocalDateTime observed, String automatic, Cursor cursor) { }
    record Page(List<Row> rows, boolean more) { }

    private final GatewayProperties properties;

    GatewaySource(GatewayProperties properties) { this.properties = properties; }

    boolean configured(String sourceCode, String dbType) {
        var source = properties.sources().get(sourceCode);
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
        var source = properties.sources().get(code);
        return source == null ? List.of() : source.tables().stream().sorted().toList();
    }

    String endpointIdentity(String sourceCode) {
        var source = properties.sources().get(sourceCode);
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
        var source = properties.sources().get(m.sourceCode());
        if (!source.tables().contains(m.sourceTable())) throw new IllegalArgumentException("所选表或视图未获部署配置授权");
        boolean dm = source.url().startsWith("jdbc:dm://");
        String table = ObservationMapping.identifier(source.schema()) + "." + m.sourceTable();
        Properties credentials = new Properties();
        credentials.setProperty("user", source.username());
        credentials.setProperty("password", source.password());
        credentials.setProperty("connectTimeout", "5000");
        credentials.setProperty("socketTimeout", "25000");
        try (Connection c = connect(source.url(), credentials)) {
            setAndVerifyReadOnly(c, source.url(), dm);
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

    static String select(String table, ObservationMapping m, boolean hasKey, boolean dm, int limit) {
        String time = m.cursorTime();
        String id = m.recordId();
        String filter = hasKey ? "(" + time + " > ? OR (" + time + " = ? AND " + id + " > ?))" : time + " >= ?";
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
