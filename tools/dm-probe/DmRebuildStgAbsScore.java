import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 在 DM 上重建 {@code stg_abs_record_item} 并创建 {@code stg_doc_record_score}。
 *
 * <p><b>为什么需要：</b>仓库里的 008/010 脚本已含 {@code src_patient_id} 与
 * {@code abs_patient_count}，但 DM 库里的表是旧结构（23 列，缺这两列），
 * 且 {@code stg_doc_record_score} 根本没建。A 院 MariaDB 侧已重建过。
 *
 * <p>结果是：{@code StgMappingTest} 读脚本全绿，真机抽取却报
 * {@code Unknown column 'src_patient_id'}——测试与库分叉了。
 *
 * <p>安全阀：只重建确认为 0 行的表；非空立即中止（DROP 不可逆）。
 * 默认 DRY-RUN，加 {@code --execute} 才执行。
 */
public class DmRebuildStgAbsScore {

    private static final String DB = "ZING_CCR_DB_PROD";

    public static void main(String[] args) throws Exception {
        boolean execute = false;
        for (String a : args) {
            if ("--execute".equals(a)) {
                execute = true;
            }
        }
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-rebuild-abs-score.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("mode = " + (execute ? "EXECUTE" : "DRY-RUN"));

            // 1) 重建 stg_abs_record_item
            out.println();
            out.println("=== stg_abs_record_item ===");
            long rows = count(c, "stg_abs_record_item");
            out.println("  当前行数 = " + rows);
            if (rows < 0) {
                out.println("  表不存在，直接创建");
            } else if (rows > 0) {
                out.println("  【中止】表非空，DROP 会丢数据，需人工确认");
                return;
            } else {
                out.println("  表为空，可安全重建");
            }

            List<String> absStmts = extractTable(
                    Path.of("..", "..", "deploy", "sql", "dm", "008_stg_pipeline_lab.sql"),
                    "stg_abs_record_item");
            out.println("  从脚本抽到 " + absStmts.size() + " 条语句");

            if (execute) {
                if (rows >= 0) {
                    try (Statement st = c.createStatement()) {
                        st.execute("DROP TABLE " + DB + ".stg_abs_record_item");
                        out.println("  已 DROP");
                    }
                }
                run(out, c, absStmts);
            }

            // 2) 创建 stg_doc_record_score
            out.println();
            out.println("=== stg_doc_record_score ===");
            long scoreRows = count(c, "stg_doc_record_score");
            if (scoreRows >= 0) {
                out.println("  已存在，行数 = " + scoreRows + "（跳过创建）");
            } else {
                List<String> scoreStmts = extractTable(
                        Path.of("..", "..", "deploy", "sql", "dm", "010_stg_score.sql"),
                        "stg_doc_record_score");
                out.println("  从脚本抽到 " + scoreStmts.size() + " 条语句");
                if (execute) {
                    run(out, c, scoreStmts);
                }
            }

            // 3) 复核
            out.println();
            out.println("=== 复核 ===");
            out.println("  stg_abs_record_item 列数 = "
                    + columns(c, "stg_abs_record_item").size());
            out.println("    含 src_patient_id = "
                    + columns(c, "stg_abs_record_item").contains("src_patient_id"));
            out.println("    含 abs_patient_count = "
                    + columns(c, "stg_abs_record_item").contains("abs_patient_count"));
            out.println("  stg_doc_record_score 列数 = " + columns(c, "stg_doc_record_score").size());
            out.println("  两表行数：abs=" + count(c, "stg_abs_record_item")
                    + "，score=" + count(c, "stg_doc_record_score"));
        }
        System.out.println("已写入 dm-rebuild-abs-score.txt");
    }

    private static void run(PrintWriter out, Connection c, List<String> stmts) {
        int ok = 0;
        int failed = 0;
        for (String s : stmts) {
            try (Statement st = c.createStatement()) {
                st.execute(s);
                ok++;
            } catch (Exception e) {
                failed++;
                out.println("  FAIL " + one(e.getMessage()));
                out.println("       语句: " + one(s));
            }
        }
        out.println("  执行结果 ok=" + ok + " failed=" + failed);
    }

    /** 从脚本抽出某表的 CREATE TABLE 与其后的索引/注释语句 */
    private static List<String> extractTable(Path script, String table) throws Exception {
        String sql = Files.readString(script, StandardCharsets.UTF_8);
        StringBuilder clean = new StringBuilder();
        for (String line : sql.split("\\R")) {
            int i = line.indexOf("--");
            if (i >= 0) {
                line = line.substring(0, i);
            }
            clean.append(line).append('\n');
        }
        List<String> all = new ArrayList<>();
        for (String part : clean.toString().split(";")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                all.add(t);
            }
        }

        List<String> out = new ArrayList<>();
        boolean inTable = false;
        for (String s : all) {
            String lower = s.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("create table") && lower.contains("." + table + " ")) {
                out.add(s);
                inTable = true;
            } else if (inTable && (lower.contains("." + table + " ")
                    || lower.contains("." + table + "("))) {
                out.add(s);
            } else if (lower.startsWith("create table")) {
                inTable = false;
            }
        }
        return out;
    }

    private static List<String> columns(Connection c, String table) {
        List<String> cols = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS"
                     + " WHERE OWNER='" + DB + "' AND TABLE_NAME='" + table.toUpperCase()
                     + "' ORDER BY COLUMN_ID")) {
            while (rs.next()) {
                cols.add(rs.getString(1).toLowerCase());
            }
        } catch (Exception e) {
            // 表不存在
        }
        return cols;
    }

    private static long count(Connection c, String table) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
