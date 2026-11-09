import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 执行一个 .sql 文件（按分号切分，跳过注释）。
 * 仅用于 deploy/sql 下幂等增量脚本（CREATE TABLE IF NOT EXISTS）。
 */
public class SqlApply {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: SqlApply <sqlFile> [--dry]");
            return;
        }
        Path p = Path.of(args[0]);
        boolean dry = args.length > 1 && "--dry".equals(args[1]);
        String raw = Files.readString(p, StandardCharsets.UTF_8);

        // 去掉整行注释后按 ; 切分
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\n")) {
            String t = line.trim();
            if (t.startsWith("--") || t.isEmpty()) continue;
            sb.append(line).append('\n');
        }
        List<String> stmts = new ArrayList<>();
        for (String s : sb.toString().split(";")) {
            if (!s.trim().isEmpty()) stmts.add(s.trim());
        }
        System.out.println("语句数: " + stmts.size());
        for (String s : stmts) {
            System.out.println("--- " + s.split("\n")[0]);
        }
        if (dry) return;

        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter log = new PrintWriter("sql-apply.log", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            for (String s : stmts) {
                try {
                    st.execute(s);
                    log.println("OK   " + s.split("\n")[0]);
                } catch (Exception e) {
                    log.println("FAIL " + s.split("\n")[0] + " -> " + e.getMessage());
                }
            }
        }
        System.out.println("done -> sql-apply.log");
    }
}
