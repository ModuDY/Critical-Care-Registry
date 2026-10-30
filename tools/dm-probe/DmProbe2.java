import java.sql.*;
import java.util.*;

/** 第二轮探针：只读，不建任何对象。聚焦建库参数、源库真实规模、关键表存在性 */
public class DmProbe2 {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            c.setAutoCommit(true);
            iniParams(c);
            charsetFacts(c);
            compatMode(c);
            sourceScale(c);
            keyTables(c);
            columnCheck(c);
        }
    }

    static void iniParams(Connection c) {
        System.out.println("--- V$DM_INI 实际列 ---");
        cols(c, "SELECT * FROM V$DM_INI WHERE ROWNUM<=1");
        System.out.println();
        System.out.println("--- 建库参数（§17.6 不可改项）---");
        q(c, "ini", "SELECT PARA_NAME, PARA_VALUE, PARA_TYPE FROM V$DM_INI WHERE PARA_NAME IN " +
                "('LENGTH_IN_CHAR','CASE_SENSITIVE','PAGE_SIZE','BLANK_PAD_MODE','COMPATIBLE_MODE','UNICODE_FLAG','INSTANCE_NAME')");
        System.out.println();
    }

    static void charsetFacts(Connection c) {
        System.out.println("--- 字符集/长度语义实测 ---");
        q(c, "charset-name", "SELECT VALUE$ AS V FROM V$PARAMETER WHERE NAME='CHARSET'");
        q(c, "len-vs-lenb", "SELECT LENGTH('重症医学') AS CHARS, LENGTHB('重症医学') AS BYTES, " +
                "LENGTH('abc') AS C2, LENGTHB('abc') AS B2 FROM DUAL");
        // 用 CAST 到定长，检验 VARCHAR(n) 的 n 是按字符还是字节
        q(c, "cast-varchar3", "SELECT CAST('重症医学' AS VARCHAR(3)) AS V, LENGTH(CAST('重症医学' AS VARCHAR(3))) AS L FROM DUAL");
        q(c, "cast-char3", "SELECT CAST('重症医学' AS CHAR(3)) AS V, LENGTH(CAST('重症医学' AS CHAR(3))) AS L FROM DUAL");
        System.out.println("  ↑ 若 L=3 且内容为前3个汉字，则 LENGTH_IN_CHAR=1（按字符）；若 L=3 但内容为1字+截断，则按字节");
        System.out.println();
    }

    static void compatMode(Connection c) {
        System.out.println("--- COMPATIBLE_MODE 实际生效能力（决定能否用 MySQL 语法）---");
        q(c, "mode-val", "SELECT SF_GET_PARA_VALUE(2,'COMPATIBLE_MODE') AS V FROM DUAL");
        q(c, "is-mysql-now", "SELECT CAST(1 AS BOOLEAN) AS V FROM DUAL");
        q(c, "mysql-ifnull", "SELECT IFNULL(NULL,'x') AS V FROM DUAL");
        q(c, "mysql-date_format", "SELECT DATE_FORMAT(SYSDATE,'%Y-%m-%d') AS V FROM DUAL");
        q(c, "mysql-limit", "SELECT * FROM (SELECT 1 AS A FROM DUAL UNION ALL SELECT 2 FROM DUAL) T LIMIT 1");
        q(c, "mysql-backtick", "SELECT 1 AS `a` FROM DUAL");
        q(c, "dm-limit", "SELECT * FROM (SELECT 1 AS A FROM DUAL UNION ALL SELECT 2 FROM DUAL) T LIMIT 1 OFFSET 1");
        q(c, "dm-top", "SELECT TOP 1 1 AS A FROM DUAL");
        q(c, "kgconcat", "SELECT CAST('a'||'b' AS VARCHAR(10)) AS V FROM DUAL");
        System.out.println();
    }

    static void sourceScale(Connection c) {
        System.out.println("--- 源库规模（NUM_ROWS 是统计值，可能为 0）---");
        q(c, "tables-by-owner", "SELECT OWNER, COUNT(*) AS TAB_CNT FROM ALL_TABLES " +
                "WHERE OWNER LIKE 'zing_%' GROUP BY OWNER ORDER BY TAB_CNT DESC");
        q(c, "views-by-owner", "SELECT OWNER, COUNT(*) AS VW_CNT FROM ALL_VIEWS " +
                "WHERE OWNER LIKE 'zing_%' GROUP BY OWNER ORDER BY VW_CNT DESC");
        q(c, "stats-collected", "SELECT OWNER, COUNT(*) AS CNT_WITH_STATS FROM ALL_TABLES " +
                "WHERE OWNER LIKE 'zing_%' AND NUM_ROWS > 0 GROUP BY OWNER ORDER BY CNT_WITH_STATS DESC");
        q(c, "big-tables-by-stats", "SELECT OWNER, TABLE_NAME, NUM_ROWS FROM ALL_TABLES " +
                "WHERE OWNER LIKE 'zing_%' AND NUM_ROWS > 1000000 ORDER BY NUM_ROWS DESC");
        System.out.println();
    }

    static void keyTables(Connection c) {
        System.out.println("--- 方案 §3 提到的主表是否存在 ---");
        String[] names = {
            "patient_base_info", "patient_in_hospital", "patient_out_hospital",
            "patient_observe_record", "patient_observe_record_history",
            "patient_order_record", "patient_order_record_history",
            "patient_in_out_amount_record", "patient_in_out_amount_record_history",
            "patient_doctor_operation_record", "patient_doctor_operation_record_history",
            "patient_observe_item", "patient_observe_module_item",
            "patient_observe_module", "patient_observe_module_item_record",
            "patient_doc_sofa_record", "patient_doc_apache_record"
        };
        StringBuilder in = new StringBuilder();
        for (String n : names) in.append("'").append(n).append("',");
        String list = in.substring(0, in.length() - 1);
        q(c, "exist-check", "SELECT OWNER, TABLE_NAME FROM ALL_TABLES WHERE UPPER(TABLE_NAME) IN (" + list + ") ORDER BY TABLE_NAME");
        System.out.println("  （未列出的即不存在）");
        System.out.println();
    }

    static void columnCheck(Connection c) {
        System.out.println("--- 关键字段核对（§6 结局口径 / §5 取数规则）---");
        q(c, "out-vest", "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='zing_icu_db_prod' AND COLUMN_NAME LIKE '%VEST%'");
        q(c, "die-time", "SELECT TABLE_NAME, COLUMN_NAME FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='zing_icu_db_prod' AND COLUMN_NAME IN ('DIE_TIME','DIE_FLAG','IS_DEAD')");
        q(c, "his-no", "SELECT TABLE_NAME, COLUMN_NAME FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='zing_icu_db_prod' AND COLUMN_NAME LIKE '%HIS_NO%'");
        q(c, "is-number", "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='zing_icu_db_prod' AND COLUMN_NAME IN ('IS_NUMBER','MIN_VALUE','MAX_VALUE','UNIT','ITEM_CODE','ITEM_NAME') " +
                "AND TABLE_NAME LIKE '%module_item'");
        System.out.println();
    }

    // ---- helpers ----
    static void cols(Connection c, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            List<String> l = new ArrayList<>();
            for (int i = 1; i <= m.getColumnCount(); i++) l.add(m.getColumnLabel(i) + ":" + m.getColumnTypeName(i));
            System.out.println("  " + l);
        } catch (SQLException e) { System.out.println("  ERR " + e.getMessage()); }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 100) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++)
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(rs.getString(i)).append(" |");
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("  (0 rows)");
        } catch (SQLException e) {
            System.out.println("  ERR " + e.getErrorCode() + " :: " + trim(e.getMessage()));
        }
    }

    static String trim(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}
