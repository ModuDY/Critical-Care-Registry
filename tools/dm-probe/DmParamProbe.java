import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：探明 DM8 实例的建库级参数（T1.2 的核心）。
 *
 * <p>为什么必须探：{@code CASE_SENSITIVE} 决定裸写小写的标识符最后存成什么名字。
 * 若为 1（敏感），{@code CREATE SCHEMA icu_stg} 会建出 {@code ICU_STG}，
 * 而配置里写的是 {@code icu_stg}，运行期访问报「模式不存在」；
 * 若为 0（不敏感），两者指向同一对象，怎么写都通。
 * 这件事直接决定 {@code 001_schemas.sql} 能不能裸写，不能靠猜。
 *
 * <p>另一个线索：本实例现有业务 schema 全是小写名（{@code zing_icu_db_prod}），
 * 且 {@code ALL_USERS} 里没有同名用户——说明它们是带引号创建的独立 schema。
 * 若本项目裸写建出大写名，两种命名就会在同一实例里并存，日后极难排查。
 *
 * <p>全部语句为 SELECT 或系统函数调用，不写任何数据。
 */
public class DmParamProbe {

    private static final String[][] QUERIES = {
            {"V$DATABASE 列清单",
                    "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS "
                  + "WHERE OWNER='SYS' AND TABLE_NAME='V$DATABASE' ORDER BY COLUMN_ID"},
            {"V$DATABASE 全行",
                    "SELECT * FROM V$DATABASE"},
            {"页大小", "SELECT SF_GET_PAGE_SIZE() AS v FROM DUAL"},
            {"字符集编码 UNICODE_FLAG", "SELECT SF_GET_UNICODE_FLAG() AS v FROM DUAL"},
            {"大小写敏感 CASE_SENSITIVE", "SELECT SF_GET_CASE_SENSITIVE_FLAG() AS v FROM DUAL"},
            {"参数值 PAGE_SIZE", "SELECT SF_GET_PARA_VALUE(2,'PAGE_SIZE') AS v FROM DUAL"},
            {"参数值 CHARSET", "SELECT SF_GET_PARA_VALUE(2,'CHARSET') AS v FROM DUAL"},
            {"参数值 CASE_SENSITIVE", "SELECT SF_GET_PARA_VALUE(2,'CASE_SENSITIVE') AS v FROM DUAL"},
            {"参数值 LENGTH_IN_CHAR", "SELECT SF_GET_PARA_VALUE(2,'LENGTH_IN_CHAR') AS v FROM DUAL"},
            {"现有业务 schema 的对象数",
                    "SELECT OWNER, COUNT(*) AS CNT FROM ALL_TABLES "
                  + "WHERE OWNER LIKE 'zing%' GROUP BY OWNER ORDER BY OWNER"},
            {"业务表名大小写原样",
                    "SELECT OWNER, TABLE_NAME FROM ALL_TABLES "
                  + "WHERE OWNER='zing_icu_db_prod' ORDER BY TABLE_NAME"},
    };

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-param-probe.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("product = " + c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion());
            out.println();

            for (String[] q : QUERIES) {
                out.println("=== " + q[0] + " ===");
                out.println("SQL  " + q[1]);
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(20);
                    try (ResultSet rs = st.executeQuery(q[1])) {
                        ResultSetMetaData m = rs.getMetaData();
                        int n = m.getColumnCount();
                        int rows = 0;
                        while (rs.next() && rows < 60) {
                            StringBuilder sb = new StringBuilder("  ");
                            for (int i = 1; i <= n; i++) {
                                String v = rs.getString(i);
                                if (v != null && v.length() > 70) {
                                    v = v.substring(0, 70) + "..";
                                }
                                sb.append(m.getColumnLabel(i)).append('=').append(v);
                                if (i < n) {
                                    sb.append(" | ");
                                }
                            }
                            out.println(sb);
                            rows++;
                        }
                        if (rows == 0) {
                            out.println("  (0 rows)");
                        }
                    }
                } catch (SQLException e) {
                    out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
                }
                out.println();
            }
        }
        System.out.println("已写入 dm-param-probe.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
