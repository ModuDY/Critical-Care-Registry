import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 只读勘查：A 院源库里到底有没有可用的诊断数据。
 *
 * <p>不猜表名，直接扫 information_schema——诊断在不同 HIS 里叫
 * diagnosis / diag / icd / 病案首页 / bingan，靠猜会漏。
 *
 * <p><b>只读</b>：全部是 SELECT information_schema 与 COUNT。
 */
public class SourceDiagScan {

    /** 诊断可能出现的表名特征（小写匹配） */
    private static final String[] HINTS = {
            "diagnos", "diag", "icd", "bingan", "medical_record", "mr_", "首页"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(180);

            say("=== 1. 实例下所有 schema");
            List<String> schemas = new ArrayList<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT schema_name FROM information_schema.schemata ORDER BY schema_name")) {
                while (rs.next()) {
                    String s = rs.getString(1);
                    schemas.add(s);
                    say("    " + s);
                }
            }

            say("\n=== 2. 表名命中诊断特征的候选");
            String like = buildLike();
            List<String> hits = new ArrayList<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT table_schema, table_name, table_rows"
                            + " FROM information_schema.tables"
                            + " WHERE table_type='BASE TABLE'"
                            + "   AND (" + like + ")"
                            + " ORDER BY table_schema, table_name")) {
                while (rs.next()) {
                    String sc = rs.getString(1);
                    String tb = rs.getString(2);
                    long rows = rs.getLong(3);
                    // 跳过我们自己的 stg/map/dim/fact 层，只看源库
                    if (tb.startsWith("stg_") || tb.startsWith("map_")
                            || tb.startsWith("dim_") || tb.startsWith("fact_")
                            || tb.startsWith("derived_") || tb.startsWith("research_")
                            || tb.startsWith("job_") || tb.startsWith("etl_")) {
                        continue;
                    }
                    hits.add(sc + "." + tb);
                    say(String.format("    %-46s 约 %,d 行", sc + "." + tb, rows));
                }
            }
            if (hits.isEmpty()) {
                say("    （无）");
            }

            say("\n=== 3. 候选表的列结构（前 8 张）");
            int shown = 0;
            for (String fq : hits) {
                if (shown++ >= 8) {
                    break;
                }
                int dot = fq.indexOf('.');
                String sc = fq.substring(0, dot);
                String tb = fq.substring(dot + 1);
                say("  -- " + fq);
                try (ResultSet rs = st.executeQuery(
                        "SELECT column_name, data_type, character_maximum_length"
                                + " FROM information_schema.columns"
                                + " WHERE table_schema='" + sc + "' AND table_name='" + tb + "'"
                                + " ORDER BY ordinal_position")) {
                    while (rs.next()) {
                        say("       " + rs.getString(1) + "  " + rs.getString(2)
                                + (rs.getString(3) == null ? "" : "(" + rs.getString(3) + ")"));
                    }
                }
            }
        }
    }

    private static String buildLike() {
        StringBuilder sb = new StringBuilder();
        for (String h : HINTS) {
            if (sb.length() > 0) {
                sb.append(" OR ");
            }
            sb.append("LOWER(table_name) LIKE '%").append(h).append("%'");
        }
        return sb.toString();
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}
