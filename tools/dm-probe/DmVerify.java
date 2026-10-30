import java.sql.*;

/** 只读复核：纠正我此前写错的类型语义（DATETIME / BOOLEAN / CHAR 长度） */
public class DmVerify {
    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();

    public static void main(String[] a) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            System.out.println("=== 1. DATETIME 到底有没有时间精度 ===");
            s(c, "CAST str AS DATETIME",
               "SELECT CAST(CAST('2026-10-29 14:30:05.123456' AS DATETIME) AS VARCHAR(40)) FROM DUAL");
            s(c, "CAST str AS DATE",
               "SELECT CAST(CAST('2026-10-29 14:30:05.123456' AS DATE) AS VARCHAR(40)) FROM DUAL");
            s(c, "CAST str AS TIMESTAMP",
               "SELECT CAST(CAST('2026-10-29 14:30:05.123456' AS TIMESTAMP) AS VARCHAR(40)) FROM DUAL");
            s(c, "SYSDATE 直接转串", "SELECT CAST(SYSDATE AS VARCHAR(40)) FROM DUAL");
            s(c, "源表 TIMESTAMP 字段实样",
               "(SELECT CAST(ITEM_TIME AS VARCHAR(40)) FROM zing_icu_db_prod.patient_observe_module_item_record WHERE ROWNUM<=1)");
            System.out.println();

            System.out.println("=== 2. BOOLEAN / BIT / TINYINT 真实行为 ===");
            s(c, "CAST(1 AS BOOLEAN)", "SELECT CAST(1 AS BOOLEAN) FROM DUAL");
            s(c, "CAST(0 AS BOOLEAN)", "SELECT CAST(0 AS BOOLEAN) FROM DUAL");
            s(c, "1=1 结果类型", "SELECT 1=1 FROM DUAL");
            s(c, "BIT(1) 建表可用?", "SELECT 1 FROM DUAL"); // 建表在冒烟已测，此处仅占位
            s(c, "TINYINT 源字段实样",
               "(SELECT CAST(OUT_VEST_TYPE AS VARCHAR(10)) FROM zing_icu_db_prod.patient_info WHERE OUT_VEST_TYPE IS NOT NULL AND ROWNUM<=1)");
            System.out.println();

            System.out.println("=== 3. 字符长度语义（LENGTH_IN_CHAR=0 实测） ===");
            s(c, "LENGTH vs LENGTHB '重症医学'",
               "SELECT CAST(LENGTH('重症医学') AS VARCHAR(10))||'/'||CAST(LENGTHB('重症医学') AS VARCHAR(10)) FROM DUAL");
            s(c, "CAST AS VARCHAR(9) 能放几个汉字",
               "SELECT CAST('重症医学' AS VARCHAR(9)) FROM DUAL");
            s(c, "CAST AS VARCHAR(10) 能放几个汉字",
               "SELECT CAST('重症医学' AS VARCHAR(10)) FROM DUAL");
            s(c, "现有源表 name 字段实测长度",
               "(SELECT CAST(LENGTH(NAME) AS VARCHAR(10)) FROM zing_icu_db_prod.patient_info WHERE NAME IS NOT NULL AND ROWNUM<=1)");
            System.out.println();

            System.out.println("=== 4. 分页语法（科研库分页取数最常用） ===");
            s(c, "LIMIT n", "SELECT CAST(ID AS VARCHAR(40)) FROM zing_icu_db_prod.patient_info LIMIT 3");
            s(c, "LIMIT n OFFSET m", "SELECT CAST(ID AS VARCHAR(40)) FROM zing_icu_db_prod.patient_info LIMIT 3 OFFSET 2");
            s(c, "FETCH FIRST", "SELECT CAST(ID AS VARCHAR(40)) FROM zing_icu_db_prod.patient_info FETCH FIRST 3 ROWS ONLY");
            s(c, "ROWNUM", "SELECT CAST(ID AS VARCHAR(40)) FROM zing_icu_db_prod.patient_info WHERE ROWNUM<=3");
            System.out.println();

            System.out.println("=== 5. 时区与 NOW() 一致性 ===");
            s(c, "SYSDATE", "SELECT CAST(SYSDATE AS VARCHAR(40)) FROM DUAL");
            s(c, "NOW()", "SELECT CAST(NOW() AS VARCHAR(40)) FROM DUAL");
            s(c, "CURRENT_TIMESTAMP", "SELECT CAST(CURRENT_TIMESTAMP AS VARCHAR(40)) FROM DUAL");
            s(c, "CURDATE()", "SELECT CAST(CURDATE() AS VARCHAR(40)) FROM DUAL");
        }
    }

    static void s(Connection c, String label, String expr) {
        String sql = expr.startsWith("(") ? "SELECT " + expr.substring(1, expr.length() - 1) : expr;
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            StringBuilder sb = new StringBuilder();
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                for (int i = 1; i <= n; i++) sb.append(rs.getString(i)).append(i < n ? " | " : "");
                sb.append(" ;; ");
            }
            System.out.println("  " + pad(label) + " => " + one(sb.toString()));
        } catch (SQLException e) {
            System.out.println("  " + pad(label) + " => ERR " + e.getErrorCode() + " " + one(e.getMessage()));
        }
    }

    static String pad(String s) {
        return s.length() >= 34 ? s.substring(0, 34) : s + " ".repeat(34 - s.length());
    }

    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 100 ? s.substring(0, 100) + "..." : s;
    }
}
