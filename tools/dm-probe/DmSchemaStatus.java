import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.TreeSet;

/**
 * 只读：达梦侧现状探查。不执行任何 DDL/DML。
 *
 * <p><b>只读约束：</b>zing_icu_db_prod 与 zing_doctor_db_prod 是院内生产库，
 * 本类及所有探针只允许 SELECT。可写的仅科研目标 schema（icu_*）。
 * 因此这里不出现 CREATE / ALTER / INSERT / UPDATE / DELETE。
 *
 * <p>查三件事：
 * <ol>
 *   <li>实例级建库参数（PAGE_SIZE / CHARSET / LENGTH_IN_CHAR / CASE_SENSITIVE，见 T1.2）——
 *       这些在建库时确定、之后不可改，必须建库前记录；</li>
 *   <li>目标 schema 是否已存在，以及是否已存在大小写不同名的同类对象；</li>
 *   <li>当前账号与可用 schema 清单，判断 AUTHORIZATION 应指向谁。</li>
 * </ol>
 */
public class DmSchemaStatus {

    static final String[] TARGETS = {"icu_stg", "icu_core", "icu_derived", "icu_research"};

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-schema-status.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            DatabaseMetaData md = c.getMetaData();
            out.println("product = " + md.getDatabaseProductName()
                    + " " + md.getDatabaseProductVersion());
            out.println("user    = " + md.getUserName());
            out.println("url     = " + DmEnv.dmUrl());
            out.println();

            // 1. 实例参数。V$DM_INI 需 SYSDBA 或 DBA 角色；无权限时记下错误而不是中断
            out.println("--- 实例建库参数（T1.2）---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT PARA_NAME, PARA_VALUE FROM V$DM_INI WHERE PARA_NAME IN "
                       + "('PAGE_SIZE','EXTENT_SIZE','CHARSET','LENGTH_IN_CHAR',"
                       + "'CASE_SENSITIVE','BLANK_PAD_MODE','COMPATIBLE_MODE')")) {
                while (rs.next()) {
                    out.println("  " + String.format("%-18s", rs.getString(1)) + " = " + rs.getString(2));
                }
            } catch (SQLException e) {
                out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
            }
            out.println();

            // 2. schema 现状。用 ALL_SCHEMAS 而非 JDBC 元数据：
            //    后者在 MySQL 上实测有缓存，DM 侧同样不保证实时。
            out.println("--- 目标 schema 现状 ---");
            TreeSet<String> all = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT SCHEMA_NAME FROM ALL_SCHEMAS")) {
                while (rs.next()) {
                    String s = rs.getString(1);
                    if (s != null) {
                        all.add(s);
                    }
                }
            }
            for (String t : TARGETS) {
                String hit = null;
                for (String s : all) {
                    if (s.equalsIgnoreCase(t)) {
                        hit = s;
                        break;
                    }
                }
                out.println("  " + String.format("%-14s", t)
                        + (hit == null ? "缺失" : "存在（原样名 " + hit + "）"));
            }
            out.println();

            out.println("--- 实例内全部 schema（" + all.size() + "）---");
            for (String s : all) {
                out.println("  " + s);
            }
            out.println();

            // 3. 当前账号的角色，判断建库后应用能否在其中建表
            out.println("--- 当前账号角色 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT GRANTEE, GRANTED_ROLE FROM DBA_ROLE_PRIVS WHERE GRANTEE = USER")) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1) + " <- " + rs.getString(2));
                }
            } catch (SQLException e) {
                out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
            }

            out.println();
            out.println("--- 实例内用户 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT USERNAME FROM ALL_USERS ORDER BY USERNAME")) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1));
                }
            } catch (SQLException e) {
                out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
            }
        }
        System.out.println("已写入 dm-schema-status.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
