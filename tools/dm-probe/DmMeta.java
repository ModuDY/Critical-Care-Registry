import java.sql.*;
import java.util.*;

/**
 * 只读：配置驱动架构的两项机制验证
 * 1. 用 DatabaseMetaData 识别方言（不依赖探测语句，避免权限差异）
 * 2. 用元数据判定"同实例 / 异地"（比较 server 指纹而非猜测）
 * 3. 三个目标库（重症/医生/自建）的可达性与命名一致性
 */
public class DmMeta {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            System.out.println("################ A 院 MariaDB ################");
            meta(c, "MariaDB");
            schemas(c, true);
        }

        System.out.println();
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            System.out.println("################ B 院 DM8 ################");
            meta(c, "DM8");
            schemas(c, false);
        }
    }

    // ---------- 1. DatabaseMetaData 方言指纹 ----------
    static void meta(Connection c, String tag) throws SQLException {
        DatabaseMetaData m = c.getMetaData();
        System.out.println("=== 元数据指纹 ===");
        p("productName", m.getDatabaseProductName());
        p("productVersion", m.getDatabaseProductVersion());
        p("driverName", m.getDriverName());
        p("driverVersion", m.getDriverVersion());
        p("identifierQuote", m.getIdentifierQuoteString());
        // 关键能力开关：决定下游 SQL 能否下推
        p("supportsBatchUpdates", m.supportsBatchUpdates());
        p("supportsTransactions", m.supportsTransactions());
        p("supportsSchemasInDataManipulation", m.supportsSchemasInDataManipulation());
        p("storesLowerCaseIdentifiers", m.storesLowerCaseIdentifiers());
        p("storesUpperCaseIdentifiers", m.storesUpperCaseIdentifiers());
        p("storesMixedCaseIdentifiers", m.storesMixedCaseIdentifiers());
        p("catalogTerm", m.getCatalogTerm());
        p("schemaTerm", m.getSchemaTerm());
        p("maxConnections", m.getMaxConnections());
        System.out.println();
    }

    // ---------- 2. 三个目标库可枚举性（配置的库名从哪来） ----------
    static void schemas(Connection c, boolean mysql) throws SQLException {
        System.out.println("=== 三个逻辑库可枚举性 ===");
        List<String> l = new ArrayList<>();
        try (ResultSet rs = c.getMetaData().getSchemas()) {
            while (rs.next()) {
                String s = rs.getString(1);
                if (s != null && s.toLowerCase().contains("zing")) l.add(s);
            }
        }
        System.out.println("  ICU/医生/科研 类 schema: " + l);

        // 我们的自建库是否已存在（应为不存在）
        for (String s : new String[]{"icu_research", "ICU_STG", "ICU_CORE", "ICU_DERIVED", "ICU_RESEARCH"}) {
            boolean exists = false;
            for (String got : l) if (got.equalsIgnoreCase(s)) exists = true;
            System.out.println("  自建库候选 " + s + " 已存在? " + exists);
        }

        // 通过元数据判断表可见性（同实例判据：能否看到别的 schema 的表）
        System.out.println("  各库表数（元数据读取，非 count）:");
        Map<String, Integer> cnt = new LinkedHashMap<>();
        try (ResultSet rs = c.getMetaData().getTables(null, null, "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                String sc = rs.getString("TABLE_SCHEM");
                String nm = rs.getString("TABLE_NAME");
                if (sc == null) continue;
                String low = sc.toLowerCase();
                if (!low.startsWith("zing")) continue;
                if (nm != null && nm.toLowerCase().endsWith("_copy1")) continue;
                cnt.merge(low, 1, Integer::sum);
            }
        }
        cnt.forEach((k, v) -> System.out.println("    " + k + " = " + v + " 表(不含 copy)"));
        System.out.println();
    }

    static void p(String k, Object v) {
        System.out.println("  " + k + " = " + v);
    }
}
