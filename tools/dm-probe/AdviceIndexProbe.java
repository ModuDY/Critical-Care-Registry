import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查 {@code patient_advice} 的索引，判断 group_id 能否走索引 JOIN。
 *
 * <p><b>为什么决定设计：</b>实测全表 {@code GROUP BY group_id} 在 800 秒被
 * {@code max_statement_time} 打断，说明这条路径不可用。
 * 那就只剩两条路：① 用索引的 JOIN；② 干脆不铺平药品字段。
 * 本探针回答①是否可行。
 *
 * <p>用法：{@code java AdviceIndexProbe <A|B>}
 */
public class AdviceIndexProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(120);

            for (String t : new String[]{"patient_advice", "patient_advice_execute"}) {
                System.out.println("--- " + t + " 索引 ---");
                String sql = mysql
                        ? "SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)"
                        + " AS cols, NON_UNIQUE FROM information_schema.STATISTICS"
                        + " WHERE TABLE_SCHEMA='" + src + "' AND TABLE_NAME='" + t + "'"
                        + " GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME"
                        : "SELECT INDEX_NAME, LISTAGG(COLUMN_NAME, ',')"
                        + " WITHIN GROUP (ORDER BY COLUMN_POSITION) AS cols,"
                        + " CASE WHEN UNIQUENESS='UNIQUE' THEN 0 ELSE 1 END AS non_unique"
                        + " FROM ALL_IND_COLUMNS WHERE TABLE_OWNER='" + src + "'"
                        + " AND TABLE_NAME='" + t.toUpperCase() + "'"
                        + " GROUP BY INDEX_NAME, UNIQUENESS ORDER BY INDEX_NAME";
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next()) {
                        System.out.println("    " + rs.getString(1) + " ("
                                + rs.getString(2) + ") unique=" + rs.getString(3));
                    }
                }
            }
        }
    }
}
