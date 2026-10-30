import java.sql.*;
import java.util.*;

/**
 * 双库【列级】对比：判断"一套数据模型能否同时覆盖 A 院与 B 院"
 * A = MariaDB 10.5.6 (<MY_HOST>:<MY_PORT>)  B = DM8 8.1.4.80 (<DM_HOST>:<DM_PORT>)
 * 只读。
 */
public class DmCompare2 {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser();
    static final String MY_PWD = DmEnv.myPwd();

    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser();
    static final String DM_PWD = DmEnv.dmPwd();

    static final String MY_S = "zing_icu_db_prod";
    static final String DM_S = "ZING_ICU_DB_PROD";

    /** 方案里真正要用的核心表 */
    static final String[] CORE = {
            "patient_info",
            "patient_observe_module_item",
            "patient_observe_module_item_record",
            "patient_observe_module_item_history",
            "patient_io_module_item_record",
            "patient_io_module_item_history",
            "patient_measure_module_item_record",
            "patient_advice",
            "patient_advice_execute_item",
            "patient_info_lis_item",
            "patient_info_diagnosis",
            "config_observe_item",
            "config_io_item",
            "config_measure_item",
            "config_unit",
    };

    public static void main(String[] a) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        Map<String, LinkedHashMap<String, String>> myCols = new LinkedHashMap<>();
        Map<String, LinkedHashMap<String, String>> dmCols = new LinkedHashMap<>();
        Set<String> myTabs = new TreeSet<>(), dmTabs = new TreeSet<>();

        try (Connection m = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            for (String t : CORE) myCols.put(t, colsMy(m, MY_S, t));
            try (Statement st = m.createStatement();
                 ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + MY_S + "' AND TABLE_TYPE='BASE TABLE'")) {
                while (rs.next()) myTabs.add(rs.getString(1).toLowerCase());
            }
            System.out.println("A 院表数: " + myTabs.size());
        }
        try (Connection d = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            for (String t : CORE) dmCols.put(t, colsDm(d, DM_S, t));
            try (Statement st = d.createStatement();
                 ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + DM_S + "'")) {
                while (rs.next()) dmTabs.add(rs.getString(1).toLowerCase());
            }
            System.out.println("B 院表数: " + dmTabs.size());
        }
        System.out.println();

        System.out.println("=== 1. 核心表列级差异 ===");
        for (String t : CORE) {
            LinkedHashMap<String, String> mc = myCols.get(t), dc = dmCols.get(t);
            if (mc.isEmpty() || dc.isEmpty()) {
                System.out.println("\n[" + t + "]  " + (mc.isEmpty() ? "A院缺失 " : "") + (dc.isEmpty() ? "B院缺失" : ""));
                continue;
            }
            Set<String> onlyMy = new TreeSet<>(mc.keySet()); onlyMy.removeAll(dc.keySet());
            Set<String> onlyDm = new TreeSet<>(dc.keySet()); onlyDm.removeAll(mc.keySet());
            String flag = (onlyMy.isEmpty() && onlyDm.isEmpty()) ? "列完全一致" : "有差异";
            System.out.println("\n[" + t + "]  A=" + mc.size() + "列  B=" + dc.size() + "列  -> " + flag);
            if (!onlyMy.isEmpty()) System.out.println("   仅A有: " + onlyMy);
            if (!onlyDm.isEmpty()) System.out.println("   仅B有: " + onlyDm);
            // 同名列类型比对
            List<String> typeDiff = new ArrayList<>();
            for (String c : mc.keySet()) {
                if (!dc.containsKey(c)) continue;
                String mt = norm(mc.get(c)), dt = norm(dc.get(c));
                if (!mt.equals(dt)) typeDiff.add(c + " [A:" + mc.get(c) + " | B:" + dc.get(c) + "]");
            }
            if (!typeDiff.isEmpty()) {
                System.out.println("   同名但类型不同(" + typeDiff.size() + "):");
                for (int i = 0; i < typeDiff.size() && i < 8; i++) System.out.println("     - " + typeDiff.get(i));
                if (typeDiff.size() > 8) System.out.println("     ...共 " + typeDiff.size() + " 处");
            }
        }

        System.out.println();
        System.out.println("=== 2. 方案依赖的关键列是否两边都有 ===");
        check(myCols, dmCols, "patient_info", "out_vest_type", "die_time", "is_ards", "is_sepsis_shock", "in_hospital_time", "out_depart_time");
        check(myCols, dmCols, "patient_observe_module_item_record", "item_code", "item_value", "item_unit", "item_time", "del_flag", "patient_id");
        check(myCols, dmCols, "patient_observe_module_item_history", "item_code", "item_value", "item_unit", "item_time", "del_flag");
        check(myCols, dmCols, "patient_io_module_item_record", "item_code", "item_value", "item_unit", "item_time");
        check(myCols, dmCols, "patient_advice", "start_time", "advice_content", "advice_type", "drug_code");
        check(myCols, dmCols, "config_observe_item", "item_code", "item_name", "item_unit");

        System.out.println();
        System.out.println("=== 3. 只在 A 院有的表里，哪些是方案相关的 ===");
        Set<String> onlyMyTabs = new TreeSet<>(myTabs); onlyMyTabs.removeAll(dmTabs);
        List<String> relevant = new ArrayList<>();
        for (String t : onlyMyTabs) {
            if (t.contains("_copy") || t.contains("_bf_") || t.length() <= 2) continue;
            relevant.add(t);
        }
        System.out.println("  排除副本/备份表后的实质差异表(" + relevant.size() + " 张):");
        for (String t : relevant) System.out.println("    - " + t);

        System.out.println();
        System.out.println("=== 4. 只在 B 院有的表 ===");
        Set<String> onlyDmTabs = new TreeSet<>(dmTabs); onlyDmTabs.removeAll(myTabs);
        for (String t : onlyDmTabs) System.out.println("    - " + t);
    }

    static void check(Map<String, LinkedHashMap<String, String>> mc, Map<String, LinkedHashMap<String, String>> dc,
                      String tab, String... columns) {
        LinkedHashMap<String, String> a = mc.getOrDefault(tab, new LinkedHashMap<>());
        LinkedHashMap<String, String> b = dc.getOrDefault(tab, new LinkedHashMap<>());
        StringBuilder sb = new StringBuilder("  " + tab + ": ");
        for (String c : columns) {
            boolean inA = a.keySet().stream().anyMatch(x -> x.equalsIgnoreCase(c));
            boolean inB = b.keySet().stream().anyMatch(x -> x.equalsIgnoreCase(c));
            sb.append(c).append(inA && inB ? "✓" : (inA ? "[仅A]" : (inB ? "[仅B]" : "✗"))).append(' ');
        }
        System.out.println(sb);
    }

    static LinkedHashMap<String, String> colsMy(Connection c, String s, String t) {
        LinkedHashMap<String, String> r = new LinkedHashMap<>();
        String sql = "SELECT COLUMN_NAME, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, NUMERIC_PRECISION, NUMERIC_SCALE, IS_NULLABLE " +
                "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, s);
            ps.setString(2, t);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString(2);
                    String len = rs.getString(3);
                    String prec = rs.getString(4), scale = rs.getString(5);
                    String desc = type;
                    if (len != null && !len.isEmpty() && Long.parseLong(len) < 1000000) desc += "(" + len + ")";
                    else if (prec != null) desc += "(" + prec + "," + scale + ")";
                    r.put(rs.getString(1).toLowerCase(), desc);
                }
            }
        } catch (SQLException e) {
            return r;
        }
        return r;
    }

    static LinkedHashMap<String, String> colsDm(Connection c, String s, String t) {
        LinkedHashMap<String, String> r = new LinkedHashMap<>();
        String sql = "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, DATA_SCALE FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER=? AND TABLE_NAME=? ORDER BY COLUMN_ID";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, s.toUpperCase());
            ps.setString(2, t.toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString(2);
                    String len = rs.getString(3);
                    String prec = rs.getString(4), scale = rs.getString(5);
                    String desc = type;
                    String base = type == null ? "" : type.toUpperCase();
                    if (base.contains("CHAR")) desc += "(" + len + ")";
                    else if (prec != null && !"0".equals(prec)) desc += "(" + prec + "," + scale + ")";
                    r.put(rs.getString(1).toLowerCase(), desc);
                }
            }
        } catch (SQLException e) {
            return r;
        }
        return r;
    }

    /** 把类型粗归一，只比较"族"，避免 int(10) vs INT 这类噪声 */
    static String norm(String s) {
        if (s == null) return "";
        String u = s.toUpperCase(Locale.ROOT);
        u = u.replaceAll("\\(.*\\)", "");
        if (u.contains("CHAR") || u.contains("TEXT") || u.contains("CLOB")) return "CHAR";
        if (u.contains("INT")) return "INT";
        if (u.contains("DEC") || u.contains("NUM") || u.contains("NUMBER")) return "NUM";
        if (u.contains("DATETIME") || u.contains("TIMESTAMP") || u.contains("DATE")) return "TIME";
        if (u.contains("BLOB")) return "BLOB";
        if (u.contains("DOUBLE") || u.contains("FLOAT") || u.contains("REAL")) return "FLOAT";
        return u;
    }
}
