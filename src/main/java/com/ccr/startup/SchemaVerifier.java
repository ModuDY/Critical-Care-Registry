package com.ccr.startup;

import com.ccr.dialect.Dialect;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 按数据库方言校验配置中的 schema 是否真实可见。 */
public final class SchemaVerifier {

    private SchemaVerifier() {
    }

    public static List<String> missingSchemas(Connection conn, Dialect dialect, List<String> expected)
            throws SQLException {
        DatabaseMetaData metadata = conn.getMetaData();
        Set<String> available = new HashSet<>();
        try (ResultSet rs = dialect.isMysql() ? metadata.getCatalogs() : metadata.getSchemas()) {
            String column = dialect.isMysql() ? "TABLE_CAT" : "TABLE_SCHEM";
            while (rs.next()) {
                String name = rs.getString(column);
                if (name != null) {
                    available.add(name.toUpperCase(Locale.ROOT));
                }
            }
        }

        List<String> missing = new ArrayList<>();
        for (String schema : expected) {
            if (!available.contains(schema.toUpperCase(Locale.ROOT))) {
                missing.add(schema);
            }
        }
        return missing;
    }
}
