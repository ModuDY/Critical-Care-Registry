import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;

/**
 * 验证 STG 抽取的核心机制：{@code INSERT ... SELECT} 同实例跨库搬迁。
 *
 * <p><b>为什么先验证再写代码：</b>STG 表刚建好，抽取还没写过一行。
 * 若 {@code INSERT ... SELECT} 在某个方言上有隐藏限制（列宽、隐式类型转换、
 * IDENTITY 冲突），现在发现只需改一条语句；等抽取器写完再发现，
 * 要回头改设计。
 *
 * <p>本类只搬一小批（LIMIT 100），并在结束时删除这些行，
 * 目的是验证机制而不是灌数据。删除按 load_batch 精确匹配，不影响其他数据。
 */
public class StgInsertSelectProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "probe_" + Instant.now().getEpochSecond();

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("stg-insert-select-probe.txt"), StandardCharsets.UTF_8)) {
            out.println("load_batch = " + BATCH);
            out.println();

            out.println("########## MariaDB ##########");
            Class.forName("org.mariadb.jdbc.Driver");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                run(out, c, true, "LIMIT 100");
            }
            out.println();

            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                // DM 无 LIMIT，用 ROWNUM
                run(out, c, false, "WHERE ROWNUM <= 100");
            }
        }
        System.out.println("已写入 stg-insert-select-probe.txt");
    }

    private static void run(PrintWriter out, Connection c, boolean isMysql, String limitClause) {
        // 先确认连接池的只读约束不会误伤写目标库
        out.println("  目标库可写检查：");
        long before = count(c, isMysql);

        String srcSql = isMysql
                ? "SELECT id, patient_id, item_code, item_value, item_time, del_flag"
                  + " FROM " + SRC + ".patient_observe_module_item_record LIMIT 100"
                : "SELECT id, patient_id, item_code, item_value, item_time, del_flag"
                  + " FROM " + SRC + ".patient_observe_module_item_record WHERE ROWNUM <= 100";

        // 关键验证点：同实例跨库 INSERT ... SELECT
        String insert = "INSERT INTO " + DB + ".stg_observe_module_item_record"
                + " (src_record_id, src_patient_id, item_code, item_value, item_time,"
                + "  src_del_flag, load_batch)"
                + " SELECT CAST(id AS VARCHAR(96)), CAST(patient_id AS VARCHAR(96)),"
                + "        CAST(item_code AS VARCHAR(96)), CAST(item_value AS VARCHAR(1500)),"
                + "        item_time, CAST(del_flag AS CHAR(1)), '" + BATCH + "'"
                + " FROM " + SRC + ".patient_observe_module_item_record"
                + (isMysql ? " LIMIT 100" : " WHERE ROWNUM <= 100");

        out.println("  INSERT ... SELECT（跨库，100 行）");
        int inserted = 0;
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(60);
            inserted = st.executeUpdate(insert);
            out.println("    -> 成功，写入 " + inserted + " 行");
        } catch (SQLException e) {
            out.println("    -> 失败 " + e.getErrorCode() + " " + one(e.getMessage()));
            out.println("    语句: " + one(insert));
            return;
        }

        long after = count(c, isMysql);
        out.println("    表内行数: " + before + " -> " + after
                + "（差 " + (after - before) + "，应等于写入数）");

        // 抽查写入内容，确认 CAST 没有悄悄改写值
        out.println("  抽查 3 行（确认值未被 CAS T 改写）:");
        String sample = "SELECT src_record_id, item_code, item_value, item_time"
                + " FROM " + DB + ".stg_observe_module_item_record"
                + " WHERE load_batch = '" + BATCH + "'"
                + (isMysql ? " LIMIT 3" : " AND ROWNUM <= 3");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sample)) {
            while (rs.next()) {
                out.println("    id=" + rs.getString(1) + " code=" + rs.getString(2)
                        + " value=[" + rs.getString(3) + "] time=" + rs.getString(4));
            }
        } catch (SQLException e) {
            out.println("    抽查失败 -> " + one(e.getMessage()));
        }

        // 与源侧逐列比对：同一 id 的 item_value 是否逐字相同
        out.println("  逐值比对（源 vs STG，前 100 行）:");
        String cmpMysql =
                "SELECT COUNT(*) FROM " + SRC + ".patient_observe_module_item_record s"
              + " JOIN " + DB + ".stg_observe_module_item_record t"
              + "   ON t.src_record_id = CAST(s.id AS CHAR(96)) AND t.load_batch = '" + BATCH + "'"
              + " WHERE NOT (CAST(s.item_value AS CHAR(1500)) <=> t.item_value)";
        String cmpDm =
                "SELECT COUNT(*) FROM " + SRC + ".patient_observe_module_item_record s"
              + " JOIN " + DB + ".stg_observe_module_item_record t"
              + "   ON t.src_record_id = CAST(s.id AS VARCHAR(96)) AND t.load_batch = '" + BATCH + "'"
              + " WHERE NOT (CAST(s.item_value AS VARCHAR(1500)) = t.item_value"
              + "            OR (s.item_value IS NULL AND t.item_value IS NULL))";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(isMysql ? cmpMysql : cmpDm)) {
            if (rs.next()) {
                int diff = rs.getInt(1);
                out.println("    " + (diff == 0 ? "全部一致" : "有 " + diff + " 行不一致  << 需排查")
                        .replace("CAS T", "CAST"));
            }
        } catch (SQLException e) {
            out.println("    比对失败 -> " + one(e.getMessage()));
        }

        // 清理：只删本批
        try (Statement st = c.createStatement()) {
            int n = st.executeUpdate("DELETE FROM " + DB
                    + ".stg_observe_module_item_record WHERE load_batch = '" + BATCH + "'");
            out.println("  清理本批: 删除 " + n + " 行，表内余 " + count(c, isMysql));
        } catch (SQLException e) {
            out.println("  清理失败（需手工删 load_batch='" + BATCH + "'）-> " + one(e.getMessage()));
        }
    }

    private static long count(Connection c, boolean isMysql) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM " + DB + ".stg_observe_module_item_record")) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (SQLException e) {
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
