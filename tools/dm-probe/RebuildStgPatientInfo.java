import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * 重建 MariaDB 侧的 stg_patient_info（birth_time 由 TIMESTAMP 改为 DATETIME）。
 *
 * <p><b>为什么只重建这一张：</b>其余 STG 表已验证可正常插入；
 * 只有这张因为 TIMESTAMP 下界问题必须改列类型。整套 007~009 重跑会
 * 因为表已存在而失败，所以这里精确 DROP 一张再按脚本重建。
 *
 * <p>前提：该表刚建、无数据（验证过 0 行）。若不是 0 行，立即中止——
 * DROP 会丢数据，必须人工确认。
 */
public class RebuildStgPatientInfo {

    private static final String DB = "zing_ccr_db_prod";
    private static final String TABLE = "stg_patient_info";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("rebuild-stg-patient-info.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            long rows;
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + TABLE)) {
                rows = rs.next() ? rs.getLong(1) : -1;
            }
            out.println("现有行数 = " + rows);
            if (rows > 0) {
                out.println("【中止】表非空，DROP 会丢数据，请人工确认后再处理");
                return;
            }

            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE " + DB + "." + TABLE);
                out.println("已 DROP " + TABLE);
            }

            // 从 009 脚本里抽 stg_patient_info 的建表语句（含索引）
            Path p = Path.of("..", "..", "deploy", "sql", "mysql", "009_stg_advice_tube_patient.sql");
            String sql = Files.readString(p, StandardCharsets.UTF_8);
            List<String> stmts = extractTable(sql, TABLE);
            out.println("从脚本抽到 " + stmts.size() + " 条语句");

            for (String s : stmts) {
                String head = s.length() > 70 ? s.substring(0, 70) : s;
                try (Statement st = c.createStatement()) {
                    st.execute(s);
                    out.println("  OK   " + head.replaceAll("\\s+", " "));
                } catch (SQLException e) {
                    out.println("  FAIL " + e.getErrorCode() + " " + one(e.getMessage()));
                    out.println("       语句: " + one(s));
                }
            }

            out.println();
            out.println("=== 复核 birth_time 类型 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS "
                       + "WHERE TABLE_SCHEMA='" + DB + "' AND TABLE_NAME='" + TABLE
                       + "' AND COLUMN_NAME='birth_time'")) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1) + " = " + rs.getString(2));
                }
            }
        }
        System.out.println("已写入 rebuild-stg-patient-info.txt");
    }

    /** 从脚本里抽出指定表的 CREATE TABLE 与其后的索引/注释语句 */
    private static List<String> extractTable(String sql, String table) {
        // 去注释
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

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
