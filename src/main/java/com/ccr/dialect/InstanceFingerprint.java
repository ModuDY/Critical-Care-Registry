package com.ccr.dialect;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 实例指纹（方案 §3.4.3 判据 ②）。
 * <p>
 * 用于交叉校验 {@code deployment.mode} 是否与实际部署一致：
 * 指纹相同 ⇒ 同一实例（同机部署）；不同 ⇒ 分机部署。
 * <p>
 * 注意：指纹 SQL 本身是方言相关的，因此放在 dialect 层，业务代码不感知。
 */
public final class InstanceFingerprint {

    private static final Logger log = LoggerFactory.getLogger(InstanceFingerprint.class);

    private final Dialect dialect;
    private final Map<String, String> values;

    private InstanceFingerprint(Dialect dialect, Map<String, String> values) {
        this.dialect = dialect;
        this.values = values;
    }

    public Dialect dialect() { return dialect; }

    public Map<String, String> values() { return values; }

    /** 指纹的可比较标识（不含易变的运行期指标，如当前连接数） */
    public String identity() {
        return dialect.name() + "|" + String.join("|", values.values());
    }

    public boolean sameInstanceAs(InstanceFingerprint other) {
        return this.identity().equals(other.identity());
    }

    @Override
    public String toString() {
        return dialect.name() + " @ " + String.join(", ", values.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .toList());
    }

    public static InstanceFingerprint read(Connection conn) throws SQLException {
        String product = conn.getMetaData().getDatabaseProductName();
        Dialect dialect = Dialect.fromProductName(product);

        Map<String, String> v = new LinkedHashMap<>();
        if (dialect.isDm()) {
            // DM8：库名 + 建库时间，同一实例内恒定
            exec(conn, "SELECT NAME, CREATE_TIME FROM V$DATABASE", rs -> {
                v.put("db", rs.getString(1));
                v.put("create", rs.getString(2));
            });
            // 实例名（V$DM_INI 中 INSTANCE_NAME），取不到则忽略
            try {
                exec(conn, "SELECT PARA_VALUE FROM V$DM_INI WHERE PARA_NAME='INSTANCE_NAME'",
                        rs -> v.put("instance", rs.getString(1)));
            } catch (SQLException e) {
                log.debug("读取 DM8 INSTANCE_NAME 失败，忽略：{}", e.getMessage());
            }
        } else {
            // MariaDB：主机名 + 端口 + server_id
            exec(conn, "SELECT @@hostname, @@port, @@server_id", rs -> {
                v.put("host", rs.getString(1));
                v.put("port", rs.getString(2));
                v.put("server_id", rs.getString(3));
            });
        }
        return new InstanceFingerprint(dialect, v);
    }

    private static void exec(Connection conn, String sql, RowConsumer consumer) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                consumer.accept(rs);
            }
        }
    }

    @FunctionalInterface
    private interface RowConsumer {
        void accept(ResultSet rs) throws SQLException;
    }
}
