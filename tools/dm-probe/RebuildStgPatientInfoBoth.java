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
 * 重建两侧的 {@code stg_patient_info}，补上 in_hospital_his_no 与 gender 两列。
 *
 * <p><b>为什么补这两列：</b>它是 CORE 三个维表唯一的输入，而第一版只映射了
 * in_hospital_no + in_hospital_serial_no。{@code CrosswalkResolver} 判患者级用的是
 * in_hospital_his_no（A 院实测 6,623 次停留只有 6,279 个注册号，两者粒度不同），
 * {@code dim_patient.gender} 也只能来自源 gender。缺了它们，
 * dim_patient 要么建不出来，要么退回用住院号当患者键——把同一患者的
 * 多次入院算成多个人。
 *
 * <p><b>为什么用 DROP + CREATE 而不是 ALTER ADD COLUMN：</b>
 * 补列用 ALTER 更快，但那样只验证了「补列语句能跑」，没验证
 * 「脚本里的 DDL 在两种方言上都能建出来」。这张表刚建、0 行，
 * 重建的代价为零，换来的是脚本与真库逐列一致。
 *
 * <p>安全阀：先确认表为 0 行，非空立即中止——DROP 不可逆。
 */
public class RebuildStgPatientInfoBoth {

    private static final String DB = "zing_ccr_db_prod";
    private static final String TABLE = "stg_patient_info";

    private static final String[] NEW_COLUMNS = {"in_hospital_his_no", "gender"};

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("rebuild-stg-patient-info-both.txt"), StandardCharsets.UTF_8)) {

            out.println("########## MariaDB ##########");
            out.println("script = deploy/sql/mysql/009_stg_advice_tube_patient.sql");
            rebuild(out,
                    () -> DriverManager.getConnection(
                            DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                    Path.of("..", "..", "deploy", "sql", "mysql", "009_stg_advice_tube_patient.sql"));
            out.println();

            out.println("########## 达梦 ##########");
            out.println("script = deploy/sql/dm/009_stg_advice_tube_patient.sql");
            rebuild(out,
                    () -> DriverManager.getConnection(
                            DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd()),
                    Path.of("..", "..", "deploy", "sql", "dm", "009_stg_advice_tube_patient.sql"));
        }
        System.out.println("已写入 rebuild-stg-patient-info-both.txt");
    }

    interface Conn {
        Connection open() throws Exception;
    }

    private static void rebuild(PrintWriter out, Conn conn, Path script) {
        try (Connection c = conn.open()) {
            long rows = count(c);
            out.println("重建前行数 = " + rows);
            if (rows != 0) {
                out.println("【中止】表非空，DROP 会丢数据");
                return;
            }
            if (rows < 0) {
                out.println("表不存在，直接按脚本创建");
            } else {
                try (Statement st = c.createStatement()) {
                    st.execute("DROP TABLE " + DB + "." + TABLE);
                    out.println("已 DROP " + TABLE);
                }
            }

            String sql = Files.readString(script, StandardCharsets.UTF_8);
            List<String> stmts = extractTable(sql, TABLE);
            out.println("从脚本抽到 " + stmts.size() + " 条语句");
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
            out.println("建表结果: ok=" + ok + " failed=" + failed);

            out.println("--- 复核新列是否存在 ---");
            for (String col : NEW_COLUMNS) {
                out.println("  " + col + " -> " + (hasColumn(c, col) ? "存在" : "缺失"));
            }
            out.println("重建后行数 = " + count(c));
        } catch (Exception e) {
            out.println("【异常】" + one(e.getMessage()));
        }
    }

    /** 从脚本里抽出指定表的 CREATE TABLE 与其后的索引/注释语句 */
    private static List<String> extractTable(String sql, String table) {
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

    private static long count(Connection c) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + TABLE)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static boolean hasColumn(Connection c, String col) {
        try (ResultSet rs = c.getMetaData().getColumns(null, null, TABLE, null)) {
            while (rs.next()) {
                if (col.equalsIgnoreCase(rs.getString("COLUMN_NAME"))) {
                    return true;
                }
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
