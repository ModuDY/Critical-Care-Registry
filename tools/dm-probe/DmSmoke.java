import java.sql.*;

/**
 * DM8 DDL/DML 冒烟测试（COMPATIBLE_MODE=4 MySQL 模式下）
 * 目的：判定"一套 MySQL 语法 SQL 能否同时跑在 MariaDB 与 DM8"
 * 范围：只在独立 schema ICU_SMOKE 内建对象，结束前整库 DROP，不触碰任何业务 schema
 */
public class DmSmoke {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();
    static final String S = "ICU_SMOKE";

    static int pass = 0, fail = 0;

    public static void main(String[] a) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            c.setAutoCommit(true);
            System.out.println("=== DM8 冒烟：schema " + S + " ===");
            System.out.println("COMPATIBLE_MODE=" + scalar(c, "SELECT SF_GET_PARA_VALUE(2,'COMPATIBLE_MODE') FROM DUAL"));
            System.out.println();

            cleanup(c);
            try {
                ddl(c);
                dml(c);
                crossSchema(c);
                identifiers(c);
                semantics(c);
            } finally {
                System.out.println("--- 清理 ---");
                cleanup(c);
                System.out.println("剩余对象检查: " + scalar(c,
                        "SELECT COUNT(*) FROM SYS.SYSOBJECTS WHERE TYPE$='SCH' AND NAME='" + S + "'"));
            }
            System.out.println();
            System.out.println("=== 结果：通过 " + pass + " / 失败 " + fail + " ===");
        }
    }

    static void cleanup(Connection c) {
        try (Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + S + " CASCADE");
        } catch (SQLException e) {
            System.out.println("  cleanup: " + one(e.getMessage()));
        }
    }

    // ---------- DDL ----------
    static void ddl(Connection c) throws SQLException {
        System.out.println("--- A. DDL 兼容性 ---");
        t(c, "A1 CREATE SCHEMA", "CREATE SCHEMA " + S);

        // MySQL 写法：建表内 KEY / ENGINE / 内联 COMMENT
        t(c, "A2 MySQL风格建表(KEY+ENGINE+COMMENT)",
                "CREATE TABLE " + S + ".T_MYSQL (\n" +
                "  id BIGINT NOT NULL AUTO_INCREMENT,\n" +
                "  code VARCHAR(64) NOT NULL COMMENT '编码',\n" +
                "  amt DECIMAL(12,2) DEFAULT 0.00,\n" +
                "  PRIMARY KEY (id),\n" +
                "  KEY idx_code (code)\n" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='测试表'");

        t(c, "A3 DM风格建表(IDENTITY+独立约束)",
                "CREATE TABLE " + S + ".T_DM (\n" +
                "  ID BIGINT IDENTITY(1,1) NOT NULL,\n" +
                "  CODE VARCHAR(64) NOT NULL,\n" +
                "  AMT DECIMAL(12,2) DEFAULT 0.00,\n" +
                "  CONSTRAINT PK_T_DM PRIMARY KEY (ID)\n" +
                ")");
        t(c, "A4 COMMENT ON COLUMN", "COMMENT ON COLUMN " + S + ".T_DM.CODE IS '编码'");
        t(c, "A5 CREATE INDEX(独立语句)", "CREATE INDEX IDX_T_DM_CODE ON " + S + ".T_DM(CODE)");

        // CTAS：科研库最常见的建表方式
        t(c, "A6 CREATE TABLE AS SELECT(跨schema)",
                "CREATE TABLE " + S + ".T_CTAS AS SELECT ID, IN_HOSPITAL_HIS_NO, OUT_VEST_TYPE FROM zing_icu_db_prod.patient_info WHERE 1=0");
        t(c, "A7 CTAS 带数据(限10行)",
                "CREATE TABLE " + S + ".T_CTAS2 AS SELECT ID, GENDER FROM zing_icu_db_prod.patient_info WHERE ROWNUM<=10");

        t(c, "A8 分区表(RANGE)",
                "CREATE TABLE " + S + ".T_PART (\n" +
                "  ID BIGINT NOT NULL, TS TIMESTAMP, PRIMARY KEY (ID, TS)\n" +
                ") PARTITION BY RANGE (TS) (\n" +
                "  PARTITION P1 VALUES LESS THAN ('2026-07-01'),\n" +
                "  PARTITION P2 VALUES LESS THAN (MAXVALUE)\n" +
                ")");
        t(c, "A9 分区表(主键不含分区列)",
                "CREATE TABLE " + S + ".T_PART_BAD (ID BIGINT NOT NULL, TS TIMESTAMP, PRIMARY KEY (ID)) " +
                "PARTITION BY RANGE (TS) (PARTITION P1 VALUES LESS THAN (MAXVALUE))");
        System.out.println();
    }

    // ---------- DML ----------
    static void dml(Connection c) throws SQLException {
        System.out.println("--- B. DML 兼容性 ---");
        t(c, "B1 INSERT(多行)", "INSERT INTO " + S + ".T_DM (CODE, AMT) VALUES ('a', 1.00), ('b', 2.00)");
        t(c, "B2 INSERT...ON DUPLICATE KEY UPDATE",
                "INSERT INTO " + S + ".T_DM (ID, CODE, AMT) VALUES (1, 'x', 3.00) ON DUPLICATE KEY UPDATE AMT=3.00");
        t(c, "B3 REPLACE INTO", "REPLACE INTO " + S + ".T_DM (ID, CODE, AMT) VALUES (2, 'y', 4.00)");
        t(c, "B4 UPDATE...JOIN",
                "UPDATE " + S + ".T_DM A JOIN " + S + ".T_DM B ON A.ID=B.ID SET A.AMT=B.AMT+1");
        t(c, "B5 UPDATE 子查询式", "UPDATE " + S + ".T_DM A SET AMT=(SELECT AMT FROM " + S + ".T_DM B WHERE B.ID=A.ID) WHERE ID=1");
        t(c, "B6 DELETE...JOIN",
                "DELETE A FROM " + S + ".T_DM A JOIN " + S + ".T_DM B ON A.ID=B.ID WHERE A.ID=9");
        t(c, "B7 MERGE INTO", "MERGE INTO " + S + ".T_DM T USING (SELECT 3 AS ID, 'z' AS CODE FROM DUAL) S " +
                "ON (T.ID=S.ID) WHEN MATCHED THEN UPDATE SET T.CODE=S.CODE WHEN NOT MATCHED THEN INSERT (ID,CODE) VALUES (S.ID,S.CODE)");
        t(c, "B8 GROUP_CONCAT", "SELECT GROUP_CONCAT(CODE) FROM " + S + ".T_DM");
        t(c, "B9 LISTAGG", "SELECT LISTAGG(CODE, ',') WITHIN GROUP (ORDER BY CODE) FROM " + S + ".T_DM");
        t(c, "B10 WM_CONCAT", "SELECT WM_CONCAT(CODE) FROM " + S + ".T_DM");
        t(c, "B11 LIMIT", "SELECT * FROM " + S + ".T_DM LIMIT 2 OFFSET 1");
        t(c, "B12 IFNULL", "SELECT IFNULL(NULL,'x') FROM DUAL");
        t(c, "B13 DATE_FORMAT", "SELECT DATE_FORMAT(SYSDATE,'%Y-%m-%d %H:%i:%s') FROM DUAL");
        t(c, "B14 DATE_SUB", "SELECT DATE_SUB(SYSDATE, INTERVAL 7 DAY) FROM DUAL");
        t(c, "B15 JSON_EXTRACT", "SELECT JSON_EXTRACT('{\"a\":1}','$.a') FROM DUAL");
        t(c, "B16 COUNT DISTINCT", "SELECT COUNT(DISTINCT CODE) FROM " + S + ".T_DM");
        System.out.println();
    }

    // ---------- 跨 schema ----------
    static void crossSchema(Connection c) throws SQLException {
        System.out.println("--- C. 跨 schema 写入（科研库从源库抽取的核心动作）---");
        t(c, "C1 INSERT SELECT 跨schema",
                "INSERT INTO " + S + ".T_CTAS (ID, IN_HOSPITAL_HIS_NO, OUT_VEST_TYPE) " +
                "SELECT ID, IN_HOSPITAL_HIS_NO, OUT_VEST_TYPE FROM zing_icu_db_prod.patient_info WHERE ROWNUM<=100");
        System.out.println("    实际插入: " + scalar(c, "SELECT COUNT(*) FROM " + S + ".T_CTAS"));
        t(c, "C2 跨schema JOIN",
                "SELECT COUNT(*) FROM " + S + ".T_CTAS A JOIN zing_icu_db_prod.patient_info B ON A.ID=B.ID");
        t(c, "C3 三schema JOIN",
                "SELECT COUNT(*) FROM " + S + ".T_CTAS A " +
                "JOIN zing_icu_db_prod.patient_info B ON A.ID=B.ID " +
                "JOIN zing_icu_db_prod.patient_observe_module_item_record R ON R.PATIENT_ID=A.ID WHERE ROWNUM<=5");
        System.out.println();
    }

    // ---------- 标识符 ----------
    static void identifiers(Connection c) throws SQLException {
        System.out.println("--- D. 标识符与大小写 ---");
        t(c, "D1 反引号标识符", "SELECT `CODE` FROM " + S + ".T_DM LIMIT 1");
        t(c, "D2 双引号标识符", "SELECT \"CODE\" FROM " + S + ".T_DM LIMIT 1");
        t(c, "D3 小写表名访问", "SELECT COUNT(*) FROM " + S + ".t_dm");
        t(c, "D4 混大小写表名", "SELECT COUNT(*) FROM " + S + ".T_Dm");
        System.out.println("    " + S + " 内对象: " + scalar(c,
                "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + S + "'"));
        System.out.println();
    }

    // ---------- 语义 ----------
    static void semantics(Connection c) throws SQLException {
        System.out.println("--- E. 关键语义（LENGTH_IN_CHAR=0 的真实影响）---");
        t(c, "E1 VARCHAR(128) 存 50 汉字",
                "INSERT INTO " + S + ".T_DM (CODE) VALUES ('" + repeat("中", 50) + "')");
        System.out.println("    存入后 LENGTH=" + scalar(c, "SELECT LENGTH(CODE) FROM " + S + ".T_DM WHERE ID=(SELECT MAX(ID) FROM " + S + ".T_DM)"));
        t(c, "E2 CHAR(1) 存 1 汉字",
                "CREATE TABLE " + S + ".T_C1 (F CHAR(1))");
        t(c, "E2b 插入", "INSERT INTO " + S + ".T_C1 VALUES ('中')");

        System.out.println("    TIMESTAMP 精度: " + scalar(c,
                "SELECT CAST(CAST('2026-10-29 14:30:05.123456' AS TIMESTAMP(6)) AS VARCHAR(40)) FROM DUAL"));
        System.out.println("    DATETIME  精度: " + scalar(c,
                "SELECT CAST(CAST('2026-10-29 14:30:05.123456' AS DATETIME) AS VARCHAR(40)) FROM DUAL"));
        System.out.println("    当前时区/秒精度: " + scalar(c, "SELECT CAST(SYSDATE AS VARCHAR(40)) FROM DUAL"));
        System.out.println();
    }

    // ---------- helpers ----------
    static void t(Connection c, String name, String sql) {
        try (Statement st = c.createStatement()) {
            boolean hasRs = st.execute(sql);
            if (hasRs) {
                try (ResultSet rs = st.getResultSet()) {
                    if (rs.next()) {
                        System.out.println("  PASS  " + name + "  -> " + one(rs.getString(1)));
                        pass++;
                        return;
                    }
                }
            }
            st.getUpdateCount();
            System.out.println("  PASS  " + name + "  (ok)");
            pass++;
        } catch (SQLException e) {
            System.out.println("  FAIL  " + name + "  code=" + e.getErrorCode() + " :: " + one(e.getMessage()));
            fail++;
        }
    }

    static String scalar(Connection c, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? one(rs.getString(1)) : "(null)";
        } catch (SQLException e) {
            return "ERR " + one(e.getMessage());
        }
    }

    static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(s);
        return b.toString();
    }

    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}
