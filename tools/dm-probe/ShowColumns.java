import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：列出指定表的全部列，以及少量样例行。
 *
 * <p>用途：写关联查询前先看真实列名。本项目的维表列名与源库不同
 * （{@code src_*} 前缀、跨院语义差异），凭印象写 join 必然报「未知列」，
 * 而这类错误会把排查引向「表没建」这种完全错误的方向。
 */
public class ShowColumns {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        String[] tables = args.length > 0 ? args
                : new String[]{"dim_encounter", "fact_lab"};
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            for (String t : tables) {
                System.out.println("=== " + t + " ===");
                try (ResultSet rs = st.executeQuery(
                        "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
                                + " WHERE TABLE_SCHEMA='" + DB + "' AND TABLE_NAME='" + t + "'"
                                + " ORDER BY ORDINAL_POSITION")) {
                    StringBuilder sb = new StringBuilder();
                    while (rs.next()) {
                        sb.append("  ").append(rs.getString(1))
                                .append("  ").append(rs.getString(2)).append('\n');
                    }
                    System.out.print(sb);
                }
                System.out.println("  -- 样例 --");
                try (ResultSet rs = st.executeQuery("SELECT * FROM " + DB + "." + t + " LIMIT 1")) {
                    var md = rs.getMetaData();
                    if (rs.next()) {
                        for (int i = 1; i <= md.getColumnCount(); i++) {
                            String v = rs.getString(i);
                            System.out.println("     " + md.getColumnLabel(i) + " = "
                                    + (v == null ? "NULL" : (v.length() > 60
                                            ? v.substring(0, 60) + "..." : v)));
                        }
                    } else {
                        System.out.println("     （空表）");
                    }
                }
                System.out.println();
            }
        }
    }
}
