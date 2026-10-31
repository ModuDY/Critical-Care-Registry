import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：导出指定源表的完整列定义（任务 T2.5 / STG 落地前置）。
 *
 * <p>为什么不复用 {@link MyProbeOne}：它按 80 行、每值 50 字符截断，
 * 用来"看一眼"够了，用来生成 DDL 会静默丢列——丢掉的列不会报错，
 * 只会在建表时凭空消失，等到 T3 抽取才发现对不上。这里不设行数上限，
 * 且把列类型原样输出（不做截断），因为 DDL 需要的正是类型原文。
 *
 * <p>用法：{@code java ... MyColumns <输出文件> <表名...>}
 *
 * <p>只发 SELECT，不改源库（§4.7 源库只读）。每条表一次查询，
 * 某张表出错只影响它自己，不会连带后面全部失效。
 */
public class MyColumns {

    /** 连接串不含库名（db=null 已确认），故 schema 需显式指定 */
    static final String SCHEMA = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String outFile = args.length > 0 ? args[0] : "columns.txt";

        try (PrintWriter out = new PrintWriter(new File(outFile), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            if (args.length <= 1) {
                // 无表名时导出全部：便于核对 9 张 stg 到底该映射哪些源表
                dumpAllTables(out, c);
                return;
            }

            for (int k = 1; k < args.length; k++) {
                dumpOne(out, c, args[k]);
            }
        }
        System.out.println("done");
    }

    /** 导出全部表名 + 行数，供映射关系落地时对照 */
    private static void dumpAllTables(PrintWriter out, Connection c) throws Exception {
        String sql = "SELECT TABLE_NAME, TABLE_ROWS, ENGINE, TABLE_COLLATION "
                + "FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = '" + SCHEMA + "' ORDER BY TABLE_NAME";
        out.println("[tables]");
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(30);
            try (ResultSet rs = st.executeQuery(sql)) {
                int n = 0;
                while (rs.next()) {
                    out.println("  " + rs.getString(1) + " | rows=" + rs.getString(2)
                            + " | " + rs.getString(3) + " | " + rs.getString(4));
                    n++;
                }
                out.println("  total=" + n);
            }
        }
    }

    /** 单表列定义：顺序按 ORDINAL_POSITION，保证 DDL 列序与源表一致 */
    private static void dumpOne(PrintWriter out, Connection c, String table) throws Exception {
        String sql = "SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, "
                + "COLUMN_KEY, EXTRA, COLUMN_COMMENT, ORDINAL_POSITION "
                + "FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = '" + SCHEMA + "' AND TABLE_NAME = '" + table + "' "
                + "ORDER BY ORDINAL_POSITION";
        out.println("[" + table + "]");
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(30);
            try (ResultSet rs = st.executeQuery(sql)) {
                int n = 0;
                while (rs.next()) {
                    out.println("  " + rs.getInt(8) + ". " + rs.getString(1)
                            + " | " + rs.getString(2)
                            + " | null=" + rs.getString(3)
                            + " | def=" + rs.getString(4)
                            + " | key=" + rs.getString(5)
                            + " | extra=" + rs.getString(6)
                            + " | cmt=" + rs.getString(7));
                    n++;
                }
                if (n == 0) {
                    out.println("  (表不存在或无列)");
                } else {
                    out.println("  columns=" + n);
                }
            }
        }
    }
}
