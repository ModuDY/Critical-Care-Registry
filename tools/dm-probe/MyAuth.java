import java.sql.*;

/** MariaDB 账号小范围验证，避免频繁尝试导致锁定 */
public class MyAuth {
    public static void main(String[] a) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String base = DmEnv.myUrl();
        String[][] combos = { {DmEnv.myUser(), DmEnv.myPwd()} };
        for (String[] c : combos) {
            try (Connection k = DriverManager.getConnection(base, c[0], c[1])) {
                String v = k.getMetaData().getDatabaseProductVersion();
                System.out.println("OK   user=" + c[0] + "  version=" + v);
                try (Statement st = k.createStatement();
                     ResultSet rs = st.executeQuery("SELECT CURRENT_USER() AS CU, @@version_comment AS VC")) {
                    if (rs.next()) System.out.println("     CURRENT_USER=" + rs.getString("CU") + "  comment=" + rs.getString("VC"));
                } catch (SQLException e) {
                    System.out.println("     info ERR " + e.getMessage());
                }
            } catch (SQLException e) {
                System.out.println("FAIL user=" + c[0] + "  code=" + e.getErrorCode() + " msg=" + one(e.getMessage()));
            }
        }
    }
    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}
