import java.sql.*;
import java.util.*;

/**
 * 双库列级存在性复核（ASCII 输出，避免控制台转码误判）。
 *
 * 说明：原版依赖一份手写的「表.列」清单来抽查；该清单在一次凭据剥离中被覆盖丢失。
 * 现改为直接取两库全部列做差集，覆盖面比抽查更完整，也不再需要维护硬编码清单。
 * 连接参数由 DmEnv 从环境变量或 dm-probe.local.properties 读取。
 */
public class DmColCheck {

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        Set<String> aInfo = cols(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), "zing_icu_db_prod", true);
        Set<String> bInfo = cols(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), "ZING_ICU_DB_PROD", false);

        System.out.println("col-presence check (A=MariaDB, B=DM8)");
        System.out.println("  A columns = " + aInfo.size());
        System.out.println("  B columns = " + bInfo.size());

        // 按表聚合差异，避免逐列刷屏
        Map<String, List<String>> onlyA = new TreeMap<>();
        Map<String, List<String>> onlyB = new TreeMap<>();

        for (String k : aInfo) {
            if (!bInfo.contains(k)) {
                onlyA.computeIfAbsent(table(k), t -> new ArrayList<>()).add(column(k));
            }
        }
        for (String k : bInfo) {
            if (!aInfo.contains(k)) {
                onlyB.computeIfAbsent(table(k), t -> new ArrayList<>()).add(column(k));
            }
        }

        Set<String> tables = new TreeSet<>();
        tables.addAll(onlyA.keySet());
        tables.addAll(onlyB.keySet());

        System.out.println("\ntables with differences: " + tables.size());
        for (String t : tables) {
            List<String> a = onlyA.getOrDefault(t, Collections.emptyList());
            List<String> b = onlyB.getOrDefault(t, Collections.emptyList());
            System.out.println("\n[" + t + "]");
            if (!a.isEmpty()) System.out.println("  only-A: " + a);
            if (!b.isEmpty()) System.out.println("  only-B: " + b);
        }

        if (tables.isEmpty()) {
            System.out.println("\nno difference");
        }
    }

    private static String table(String key) {
        int i = key.indexOf('.');
        return i < 0 ? key : key.substring(0, i);
    }

    private static String column(String key) {
        int i = key.indexOf('.');
        return i < 0 ? "" : key.substring(i + 1);
    }

    static Set<String> cols(String url, String u, String p, String schema, boolean mysql) throws Exception {
        Set<String> s = new HashSet<>();
        try (Connection c = DriverManager.getConnection(url, u, p)) {
            String sql = mysql
                    ? "SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=?"
                    : "SELECT TABLE_NAME, COLUMN_NAME FROM ALL_TAB_COLUMNS WHERE OWNER=?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        s.add(rs.getString(1).toLowerCase() + "." + rs.getString(2).toLowerCase());
                    }
                }
            }
        }
        return s;
    }
}
