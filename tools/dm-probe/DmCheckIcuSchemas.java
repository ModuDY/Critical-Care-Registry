import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 检查 ICU_* 四个目标 schema 在 DM8 上的存在性，以及当前账号权限。
 * 输出直接写 UTF-8 文件，避免 Windows 控制台编码破坏中文。
 */
public class DmCheckIcuSchemas {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(
                new File("check-icu.txt"), StandardCharsets.UTF_8)) {

            String[] targets = {"ICU_STG", "ICU_CORE", "ICU_DERIVED", "ICU_RESEARCH"};

            try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
                DatabaseMetaData md = c.getMetaData();
                out.println("product = " + md.getDatabaseProductName()
                        + " " + md.getDatabaseProductVersion());
                out.println("user    = " + USER);
                out.println("readOnly= " + c.isReadOnly());
                out.println("storesUpperCaseIdentifiers = " + md.storesUpperCaseIdentifiers());

                // 收集全部 schema
                java.util.Set<String> all = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                try (ResultSet rs = md.getSchemas()) {
                    while (rs.next()) {
                        String s = rs.getString("TABLE_SCHEM");
                        if (s != null) all.add(s);
                    }
                }
                out.println("\n[1] schema 总数 = " + all.size());
                out.println("    含 ICU 前缀:");
                all.stream().filter(s -> s.toUpperCase().startsWith("ICU"))
                        .forEach(s -> out.println("      " + s));
                out.println("    含 zing 前缀:");
                all.stream().filter(s -> s.toLowerCase().startsWith("zing"))
                        .forEach(s -> out.println("      " + s));

                out.println("\n[2] 目标 schema 存在性");
                for (String t : targets) {
                    out.println("    " + String.format("%-13s", t)
                            + (all.contains(t) ? "已存在" : "不存在"));
                }

                out.println("\n[3] 权限");
                out.println("    supportsSchemasInDataManipulation = "
                        + md.supportsSchemasInDataManipulation());

                out.println("\n[4] 角色");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT GRANTED_ROLE FROM SESSION_ROLES")) {
                    while (rs.next()) out.println("    ROLE=" + rs.getString(1));
                } catch (SQLException e) {
                    out.println("    SESSION_ROLES 查询失败: " + e.getMessage());
                }
            }
        }
    }
}
