import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 在目标库执行一个 DDL 脚本（按分号切分），只用于真机验证。
 *
 * <p><b>为什么单独写一个而不是让 ETL 自动建表：</b>建表是 DBA 步骤，
 * 混进 ETL 会让「重跑装载」和「改表结构」两件事纠缠在一起——
 * 后者需要人工复核，不该被调度器自动执行。这里只做一次性验证。
 *
 * <p>用法：RunDdl &lt;脚本路径&gt;
 */
public class RunDdl {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: RunDdl <sql文件>");
            return;
        }
        Class.forName("org.mariadb.jdbc.Driver");
        String script = Files.readString(Path.of(args[0]), StandardCharsets.UTF_8);

        try (PrintWriter out = new PrintWriter(new File("run-ddl.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            // 去注释行后再按分号切分：注释里含分号会让切分错位
            StringBuilder sb = new StringBuilder();
            for (String line : script.split("\n")) {
                if (line.trim().startsWith("--")) {
                    continue;
                }
                sb.append(line).append('\n');
            }

            int ok = 0;
            for (String stmt : sb.toString().split(";")) {
                String sql = stmt.trim();
                if (sql.isEmpty()) {
                    continue;
                }
                try (Statement st = c.createStatement()) {
                    st.execute(sql);
                    ok++;
                    out.println("OK: " + firstLine(sql));
                } catch (Exception e) {
                    out.println("FAIL: " + firstLine(sql) + " -> " + e.getMessage());
                    throw e;
                }
            }
            out.println("共执行 " + ok + " 条语句");
            // 回读确认
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT TABLE_NAME FROM information_schema.TABLES"
                         + " WHERE TABLE_SCHEMA='zing_ccr_db_prod'"
                         + " AND TABLE_NAME='stg_doc_record_score'")) {
                out.println("stg_doc_record_score 存在 = " + rs.next());
            }
        }
        System.out.println("done");
    }

    private static String firstLine(String sql) {
        String s = sql.replaceAll("\\s+", " ").trim();
        return s.length() > 70 ? s.substring(0, 70) + "..." : s;
    }
}
