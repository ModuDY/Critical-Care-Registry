import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：SOFA 取数前提勘查（MariaDB / A 院版）。
 *
 * <p>与 {@link DmSofaProbe} 回答同一组问题（Q7–Q11），只是跑在另一侧数据源。
 * 两院结构实测 799 张同名表、15 张核心表列级一致（方案 §17.11），
 * 所以这里可以用同一套查询；若有差异，差异本身就是有价值的信息。
 *
 * <p><b>全部为只读 SELECT，不建表、不写入。</b>输出写 UTF-8 文件，
 * 不走控制台——Windows 代码页会把中文 item_name 破坏成 ????，
 * 之前多轮留档都有这个问题，结论无法复核。
 *
 * <p>运行：
 * <pre>
 *   javac -encoding UTF-8 -cp mariadb-java-client-3.3.3.jar MySofaProbe.java
 *   java -cp .;mariadb-java-client-3.3.3.jar MySofaProbe sofa-probe-mysql.txt
 * </pre>
 */
public class MySofaProbe {

    /** 源库 schema。A 院实测为 zing_icu_db_prod */
    static final String S = "zing_icu_db_prod.";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String outFile = args.length > 0 ? args[0] : "sofa-probe-mysql.txt";

        try (PrintWriter out = new PrintWriter(new File(outFile), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("########## SOFA 取数前提勘查（MariaDB / A 院）##########");
            out.println("product = " + c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion());
            out.println("readOnly = " + c.isReadOnly());
            out.println();

            // ---------- Q8：PaO2 ----------
            out.println("=== Q8. 血气表 item_code 分布（找 PaO2）===");
            out.println("--- 8.0 patient_abs_record_item 列清单 ---");
            cols(out, c, "zing_icu_db_prod", "patient_abs_record_item");
            out.println("--- 8.0b config_abs_item 列清单 ---");
            cols(out, c, "zing_icu_db_prod", "config_abs_item");

            // 实测该表用 record_id 关联主表、自身无 patient_id，故不按患者数聚合，
            // 改按记录数排序——只要有数据量就能看出是哪个 item。
            out.println("--- 8.1 血气表的 item_code 与名称（按记录数）---");
            q(out, c, "abs-dict",
                    "SELECT I.item_code, CFG.item_name, CFG.item_unit, COUNT(*) AS cnt "
                            + "FROM " + S + "patient_abs_record_item I "
                            + "LEFT JOIN " + S + "config_abs_item CFG ON I.item_code = CFG.item_code "
                            + "WHERE I.del_flag = 0 "
                            + "GROUP BY I.item_code, CFG.item_name, CFG.item_unit "
                            + "ORDER BY cnt DESC", 40);

            out.println("--- 8.2 字典里名称含氧的项 ---");
            q(out, c, "pao2-by-name",
                    "SELECT item_code, item_name, item_unit FROM " + S + "config_abs_item "
                            + "WHERE item_name LIKE '%氧%' OR item_name LIKE '%PaO2%' "
                            + "OR item_name LIKE '%氧分压%' ORDER BY item_code");

            // 观测表极大，必须带 item_code 过滤，否则全表扫描会 socket timeout
            out.println("--- 8.3 观测表里名称含氧分压的项目（仅查字典，不扫明细）---");
            q(out, c, "pao2-in-observe",
                    "SELECT item_code, item_name, item_unit FROM " + S + "config_observe_item "
                            + "WHERE item_name LIKE '%氧分压%' OR item_name LIKE '%PaO2%' "
                            + "ORDER BY item_code");

            out.println("--- 8.4 LIS 里名称含氧分压的项 ---");
            q(out, c, "pao2-in-lis",
                    "SELECT lis_item_name, lis_item_unit, COUNT(*) AS cnt "
                            + "FROM " + S + "patient_info_lis_item "
                            + "WHERE lis_item_name LIKE '%氧分压%' "
                            + "GROUP BY lis_item_name, lis_item_unit ORDER BY cnt DESC");

            // ---------- Q9：GCS ----------
            out.println("=== Q9. GCS：两个 code 的取值域 ===");
            q(out, c, "gcs-range",
                    "SELECT item_code, COUNT(*) AS cnt, COUNT(DISTINCT item_value) AS distinct_vals, "
                            + "MIN(item_value) AS min_v, MAX(item_value) AS max_v "
                            + "FROM " + S + "patient_observe_module_item_record "
                            + "WHERE item_code IN ('oi_GCSpf','oi_gcs_nicu') AND item_time >= '2026-01-01' GROUP BY item_code");

            q(out, c, "gcs-values",
                    "SELECT item_code, item_value, COUNT(*) AS cnt "
                            + "FROM " + S + "patient_observe_module_item_record "
                            + "WHERE item_code IN ('oi_GCSpf','oi_gcs_nicu') AND item_time >= '2026-01-01' "
                            + "GROUP BY item_code, item_value ORDER BY item_code, cnt DESC", 40);

            // ---------- Q10 / Q11：尿量 ----------
            out.println("=== Q10/Q11. 尿量口径 ===");
            q(out, c, "urine-per-day",
                    "SELECT rows_per_day, COUNT(*) AS stay_days FROM ("
                            + "  SELECT patient_id, DATE_FORMAT(item_time,'%Y%m%d') AS d, COUNT(*) AS rows_per_day "
                            + "  FROM " + S + "patient_observe_module_item_record "
                            + "  WHERE item_code = 'oi_yll' "
                            + "  GROUP BY patient_id, DATE_FORMAT(item_time,'%Y%m%d')"
                            + ") T GROUP BY rows_per_day ORDER BY rows_per_day");

            q(out, c, "urine-values",
                    "SELECT item_value, COUNT(*) AS cnt FROM " + S + "patient_observe_module_item_record "
                            + "WHERE item_code = 'oi_yll' GROUP BY item_value ORDER BY cnt DESC");

            // ---------- Q7：param_ 前缀 ----------
            out.println("=== Q7. param_ 前缀是否存在 ===");
            q(out, c, "param-prefix",
                    "SELECT 'observe' AS src, COUNT(*) AS cnt FROM " + S + "config_observe_item "
                            + "WHERE SUBSTR(item_code,1,6) = 'param_' "
                            + "UNION ALL SELECT 'oi', COUNT(*) FROM " + S + "config_observe_item "
                            + "WHERE SUBSTR(item_code,1,3) = 'oi_'");

            q(out, c, "param-named",
                    "SELECT item_code, item_name, item_unit FROM " + S + "config_observe_item "
                            + "WHERE item_code IN ('param_IBPm','param_NIBPm','param_VTe','param_set_FiO2',"
                            + "'param_Ppeak','oi_pjy','oi_ycpjy','oi_yll')");

            // ---------- 附加：MAP、升压药、体重 ----------
            out.println("=== 附加 A. MAP 两项 ===");
            q(out, c, "map-range",
                    "SELECT item_code, COUNT(*) AS cnt, MIN(item_value) AS min_v, MAX(item_value) AS max_v "
                            + "FROM " + S + "patient_observe_module_item_record "
                            + "WHERE item_code IN ('oi_pjy','oi_ycpjy') GROUP BY item_code");

            out.println("=== 附加 B. 升压药与体重 ===");
            q(out, c, "vaso-names",
                    "SELECT name, COUNT(*) AS cnt, COUNT(DISTINCT patient_id) AS pts "
                            + "FROM " + S + "patient_advice_execute "
                            + "WHERE name LIKE '%去甲%' OR name LIKE '%多巴胺%' "
                            + "OR name LIKE '%肾上腺素%' OR name LIKE '%多巴酚丁胺%' "
                            + "GROUP BY name ORDER BY pts DESC");

            q(out, c, "speed-units",
                    "SELECT drug_speed_unit, COUNT(*) AS cnt, "
                            + "SUM(CASE WHEN drug_now_speed IS NOT NULL THEN 1 ELSE 0 END) AS has_speed "
                            + "FROM " + S + "patient_advice_execute "
                            + "WHERE name LIKE '%去甲%' OR name LIKE '%多巴胺%' "
                            + "OR name LIKE '%肾上腺素%' OR name LIKE '%多巴酚丁胺%' "
                            + "GROUP BY drug_speed_unit");

            q(out, c, "weight-field",
                    "SELECT COUNT(*) AS stays, "
                            + "SUM(CASE WHEN standard_weight IS NOT NULL THEN 1 ELSE 0 END) AS has_std_weight, "
                            + "SUM(CASE WHEN weight IS NOT NULL THEN 1 ELSE 0 END) AS has_weight "
                            + "FROM " + S + "patient_info");

            // ---------- 目标 schema 是否已建 ----------
            out.println("=== 附加 C. icu_* 目标 schema 是否已存在（MySQL 里 database 即 schema）===");
            q(out, c, "target-schemas",
                    "SELECT schema_name FROM information_schema.schemata "
                            + "WHERE schema_name IN ('icu_stg','icu_core','icu_derived','icu_research')");

            out.println("=== 完成 ===");
        }
        System.out.println("done");
    }

    /** 用 DatabaseMetaData 取列清单，避免假设列名存在 */
    static void cols(PrintWriter out, Connection c, String catalog, String table) {
        out.println("[" + table + "-columns]");
        try {
            DatabaseMetaData md = c.getMetaData();
            java.util.List<String> found = new java.util.ArrayList<>();
            try (ResultSet rs = md.getColumns(catalog, null, table, null)) {
                while (rs.next()) {
                    found.add(rs.getString("COLUMN_NAME") + ":" + rs.getString("TYPE_NAME"));
                }
            }
            out.println(found.isEmpty() ? "  (未取到列)" : "  " + String.join(", ", found));
        } catch (SQLException e) {
            out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
        }
        out.println();
    }

    static void q(PrintWriter out, Connection c, String label, String sql) {
        q(out, c, label, sql, 60);
    }

    static void q(PrintWriter out, Connection c, String label, String sql, int maxRows) {
        out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < maxRows) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 40) {
                        v = v.substring(0, 40) + "..";
                    }
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                out.println(sb);
                rows++;
            }
            if (rows == 0) {
                out.println("  (0 rows)");
            }
        } catch (SQLException e) {
            out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
        }
        out.println();
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 140 ? s.substring(0, 140) + "..." : s;
    }
}
