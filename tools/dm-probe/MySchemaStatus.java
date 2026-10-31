import java.sql.*;
import java.util.TreeSet;

/**
 * 只读探查：MySQL/MariaDB 侧的现状与可写性。
 * <p>
 * 在决定「能不能在这里建 icu_* 四个库」之前必须先看清三件事：
 * ① 当前账号有没有 CREATE 权限；② 实例是只读副本还是可写；
 * ③ 四个目标库是否已经存在（已存在则不能盲目重建）。
 * <p>
 * 本类<b>只读</b>，不执行任何 DDL。
 */
public class MySchemaStatus {

    public static void main(String[] args) throws Exception {
        String url = DmEnv.myUrl();
        String user = DmEnv.myUser();
        String pwd = DmEnv.myPwd();

        try (Connection c = DriverManager.getConnection(url, user, pwd)) {
            DatabaseMetaData md = c.getMetaData();
            System.out.println("product   = " + md.getDatabaseProductName()
                    + " " + md.getDatabaseProductVersion());
            System.out.println("user      = " + md.getUserName());
            System.out.println("url       = " + url.replaceAll("//[^/]*", "//<host>"));

            // 注意：super_read_only 是 MySQL 专有变量，MariaDB 上不存在（报 1193），
            // 因此只取 read_only；MariaDB 的只读副本用 read_only 即可判定。
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT @@hostname AS hostname, @@port AS port, "
                       + "@@read_only AS read_only, "
                       + "@@lower_case_table_names AS lctn, @@version AS ver")) {
                if (rs.next()) {
                    System.out.println("hostname        = " + rs.getString("hostname"));
                    System.out.println("port            = " + rs.getString("port"));
                    System.out.println("read_only       = " + rs.getString("read_only"));
                    System.out.println("lower_case_table_names = " + rs.getString("lctn"));
                }
            }

            // 当前账号的权限范围：判断能否建库
            System.out.println("\n--- GRANTS ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SHOW GRANTS")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1));
                }
            }

            // 四个目标库现状
            System.out.println("\n--- 目标库现状 ---");
            TreeSet<String> have = new TreeSet<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA "
                       + "WHERE SCHEMA_NAME IN ('icu_stg','icu_core','icu_derived','icu_research')")) {
                while (rs.next()) {
                    have.add(rs.getString(1));
                }
            }
            for (String t : new String[]{"icu_stg", "icu_core", "icu_derived", "icu_research"}) {
                System.out.println("  " + String.format("%-14s", t) + (have.contains(t) ? "存在" : "缺失"));
            }

            // 同名但大写的历史对象（lower_case_table_names=0 时会与目标名并存）
            System.out.println("\n--- 大小写近似名 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA "
                       + "WHERE UPPER(SCHEMA_NAME) IN "
                       + "('ICU_STG','ICU_CORE','ICU_DERIVED','ICU_RESEARCH')")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.println("  " + rs.getString(1));
                }
                if (!any) {
                    System.out.println("  （无）");
                }
            }

            // 当前默认库与已有库总览，帮助判断这台实例是不是科研专用
            System.out.println("\n--- 实例内数据库清单 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SHOW DATABASES")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1));
                }
            }
        }
    }
}
