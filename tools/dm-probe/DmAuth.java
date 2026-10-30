import java.sql.*;

public class DmAuth {
    public static void main(String[] a) {
        String url = DmEnv.dmUrl();
        String[][] combos = { {DmEnv.dmUser(), DmEnv.dmPwd()} };
        for (String[] c : combos) {
            long t0 = System.currentTimeMillis();
            try (Connection k = DriverManager.getConnection(url, c[0], c[1])) {
                System.out.println("OK   user=" + c[0] + " pwd=" + mask(c[1]) + "  (" + (System.currentTimeMillis()-t0) + "ms)");
            } catch (SQLException e) {
                System.out.println("FAIL user=" + c[0] + " pwd=" + mask(c[1]) + "  code=" + e.getErrorCode() + " msg=" + e.getMessage());
            }
        }
    }
    static String mask(String s) {
        if (s.length() <= 2) return "**";
        return s.substring(0, 2) + "***" + s.substring(s.length()-2);
    }
}
