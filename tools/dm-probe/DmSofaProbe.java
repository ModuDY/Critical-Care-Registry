import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：SOFA 取数前提勘查（对应《SOFA取数映射》§2、§6 的 Q7–Q11）。
 *
 * <p><b>为什么单独写一个探针而不是复用 DmVent2：</b>
 * DmVent2 解决的是"机械通气怎么算"，本类解决的是"SOFA 六项各自从哪取"。
 * 两者的失败模式不同：通气口径错了只是分母偏小，而 SOFA 映射错了会
 * <b>让六项全部变成缺项且不报错</b>——DQ 显示"缺失率高"，看起来像临床没测。
 *
 * <p><b>全部为只读 SELECT，不建表、不写入。</b>输出写 UTF-8 文件，
 * 避免 Windows 控制台编码把中文 item_name 破坏成乱码——之前几轮勘查
 * 都踩过这个坑，留档里大量 `????` 无法复核。
 *
 * <p>运行（需先在 tools/dm-probe 下配好 dm-probe.local.properties）：
 * <pre>
 *   javac -encoding UTF-8 -cp DmJdbcDriver18-8.1.3.140.jar DmSofaProbe.java
 *   java -cp .;DmJdbcDriver18-8.1.3.140.jar DmSofaProbe
 * </pre>
 *
 * <p>逐条要回答的问题：
 * <ol>
 *   <li>Q8 PaO2：血气血气表的 item_code 到底叫什么</li>
 *   <li>Q9 GCS：oi_GCSpf 与 oi_gcs_nicu 哪个是总分，取值域多少</li>
 *   <li>Q10 尿量：oi_yll 是日总量还是单次值</li>
 *   <li>Q7 param_ 前缀是否真的存在（方案 §5.1 与实测 oi_ 的冲突）</li>
 *   <li>Q11 尿量 24h 窗口：单停留单日有几条记录</li>
 * </ol>
 */
public class DmSofaProbe {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();

    /** 源库 schema。实测为 ZING_ICU_DB_PROD（大写，DM 侧大小写不敏感但保持一致） */
    static final String S = "ZING_ICU_DB_PROD.";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        String outFile = args.length > 0 ? args[0] : "sofa-probe.txt";

        try (PrintWriter out = new PrintWriter(new File(outFile), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(URL, USER, PWD)) {

            out.println("########## SOFA 取数前提勘查 ##########");
            out.println("product = " + c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion());
            out.println("readOnly = " + c.isReadOnly());
            out.println();

            // ---------- Q8：PaO2 从哪里取 ----------
            out.println("=== Q8. 血气表 item_code 分布（找 PaO2）===");
            out.println("--- 8.0 patient_abs_record_item 的真实列清单 ---");
            out.println("    （留档里从未采集过这张表的列，先自查再写依赖它的 SQL）");
            cols(out, c, "PATIENT_ABS_RECORD_ITEM");
            out.println("--- 8.0b config_abs_item 的真实列清单 ---");
            cols(out, c, "CONFIG_ABS_ITEM");

            out.println("--- 8.1 patient_abs_record_item 的 item_code 与名称 ---");
            q(out, c, "abs-dict",
                    "SELECT I.ITEM_CODE, CFG.ITEM_NAME, CFG.ITEM_UNIT, COUNT(*) AS CNT, "
                            + "COUNT(DISTINCT I.PATIENT_ID) AS PTS "
                            + "FROM " + S + "PATIENT_ABS_RECORD_ITEM I "
                            + "LEFT JOIN " + S + "CONFIG_ABS_ITEM CFG ON I.ITEM_CODE = CFG.ITEM_CODE "
                            + "GROUP BY I.ITEM_CODE, CFG.ITEM_NAME, CFG.ITEM_UNIT "
                            + "ORDER BY PTS DESC");

            out.println("--- 8.2 字典里名称含氧/PaO2 的项（不限模块）---");
            q(out, c, "pao2-by-name",
                    "SELECT ITEM_CODE, ITEM_NAME, ITEM_UNIT FROM " + S + "CONFIG_ABS_ITEM "
                            + "WHERE ITEM_NAME LIKE '%氧%' OR ITEM_NAME LIKE '%PaO2%' "
                            + "OR ITEM_NAME LIKE '%氧分压%' OR ITEM_NAME LIKE '%PO2%' "
                            + "ORDER BY ITEM_CODE");

            out.println("--- 8.3 观测表里是否有 PaO2 类项目 ---");
            q(out, c, "pao2-in-observe",
                    "SELECT R.ITEM_CODE, CFG.ITEM_NAME, CFG.ITEM_UNIT, COUNT(*) AS CNT "
                            + "FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD R "
                            + "LEFT JOIN " + S + "CONFIG_OBSERVE_ITEM CFG ON R.ITEM_CODE = CFG.ITEM_CODE "
                            + "WHERE CFG.ITEM_NAME LIKE '%氧分压%' OR CFG.ITEM_NAME LIKE '%PaO2%' "
                            + "OR R.ITEM_CODE LIKE '%pao2%' "
                            + "GROUP BY R.ITEM_CODE, CFG.ITEM_NAME, CFG.ITEM_UNIT "
                            + "ORDER BY CNT DESC");

            out.println("--- 8.4 LIS 里名称含氧分压的项（兜底来源）---");
            q(out, c, "pao2-in-lis",
                    "SELECT LIS_ITEM_NAME, LIS_ITEM_UNIT, COUNT(*) AS CNT "
                            + "FROM " + S + "PATIENT_INFO_LIS_ITEM "
                            + "WHERE LIS_ITEM_NAME LIKE '%氧分压%' "
                            + "GROUP BY LIS_ITEM_NAME, LIS_ITEM_UNIT ORDER BY CNT DESC");

            // ---------- Q9：GCS 哪个是总分 ----------
            out.println("=== Q9. GCS：oi_GCSpf 与 oi_gcs_nicu 的取值域 ===");
            out.println("--- 9.1 两个 code 的取值分布（总分 3–15，分项 1–4/1–6）---");
            q(out, c, "gcs-values",
                    "SELECT ITEM_CODE, ITEM_VALUE, COUNT(*) AS CNT "
                            + "FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD "
                            + "WHERE ITEM_CODE IN ('oi_GCSpf','oi_gcs_nicu') "
                            + "GROUP BY ITEM_CODE, ITEM_VALUE ORDER BY ITEM_CODE, CNT DESC");

            out.println("--- 9.2 两个 code 的最小/最大/去重值个数（一次看清是不是总分）---");
            q(out, c, "gcs-range",
                    "SELECT ITEM_CODE, COUNT(*) AS CNT, COUNT(DISTINCT ITEM_VALUE) AS DISTINCT_VALS, "
                            + "MIN(ITEM_VALUE) AS MIN_V, MAX(ITEM_VALUE) AS MAX_V "
                            + "FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD "
                            + "WHERE ITEM_CODE IN ('oi_GCSpf','oi_gcs_nicu','oi_GCSpfE','oi_GCSpfV','oi_GCSpfM') "
                            + "GROUP BY ITEM_CODE");

            out.println("--- 9.3 字典里全部 GCS 相关项（含 E/V/M 分项）---");
            q(out, c, "gcs-dict",
                    "SELECT ITEM_CODE, ITEM_NAME, ITEM_UNIT FROM " + S + "CONFIG_OBSERVE_ITEM "
                            + "WHERE ITEM_NAME LIKE '%GCS%' OR ITEM_NAME LIKE '%格拉斯哥%' "
                            + "OR ITEM_CODE LIKE '%gcs%' OR ITEM_CODE LIKE '%GCS%' "
                            + "ORDER BY ITEM_CODE");

            // ---------- Q10 / Q11：尿量口径 ----------
            out.println("=== Q10/Q11. 尿量：oi_yll 是日总量还是单次值，一天几条 ===");
            out.println("--- 10.1 单停留单日的 oi_yll 记录条数分布 ---");
            out.println("    （条数普遍=1 说明已是日聚合；普遍>1 说明是事件粒度，需先求和）");
            out.println("    日期用 TO_CHAR(...,'YYYYMMDD') 而非 CAST AS DATE：DM 上 CAST AS DATE 未实测过");
            q(out, c, "urine-per-day",
                    "SELECT ROWS_PER_DAY, COUNT(*) AS STAY_DAYS FROM ("
                            + "  SELECT PATIENT_ID, TO_CHAR(ITEM_TIME, 'YYYYMMDD') AS D, COUNT(*) AS ROWS_PER_DAY "
                            + "  FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD "
                            + "  WHERE ITEM_CODE = 'oi_yll' "
                            + "  GROUP BY PATIENT_ID, TO_CHAR(ITEM_TIME, 'YYYYMMDD')"
                            + ") T GROUP BY ROWS_PER_DAY ORDER BY ROWS_PER_DAY");

            out.println("--- 10.2 oi_yll 的取值分布（判断量级是日总量 ml 还是单次）---");
            q(out, c, "urine-values",
                    "SELECT ITEM_VALUE, COUNT(*) AS CNT FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD "
                            + "WHERE ITEM_CODE = 'oi_yll' GROUP BY ITEM_VALUE ORDER BY CNT DESC");

            out.println("--- 10.3 尿量相关全部字典项（可能还有单次尿量项）---");
            q(out, c, "urine-dict",
                    "SELECT ITEM_CODE, ITEM_NAME, ITEM_UNIT FROM " + S + "CONFIG_OBSERVE_ITEM "
                            + "WHERE ITEM_NAME LIKE '%尿%' ORDER BY ITEM_CODE");

            // ---------- Q7：param_ 前缀是否存在 ----------
            out.println("=== Q7. param_ 前缀是否存在（方案 §5.1 与实测 oi_ 的冲突）===");
            out.println("    用 SUBSTR 精确判前缀，避免 LIKE 里 _ 被当单字符通配符");
            out.println("--- 7.1 字典里 param_ 前缀的项有多少 ---");
            q(out, c, "param-prefix",
                    "SELECT 'observe' AS SRC, COUNT(*) AS CNT FROM " + S + "CONFIG_OBSERVE_ITEM "
                            + "WHERE SUBSTR(ITEM_CODE, 1, 6) = 'param_' "
                            + "UNION ALL "
                            + "SELECT 'measure', COUNT(*) FROM " + S + "CONFIG_MEASURE_ITEM "
                            + "WHERE SUBSTR(ITEM_CODE, 1, 6) = 'param_'");

            out.println("--- 7.2 字典里 oi_ 前缀的项有多少（对照）---");
            q(out, c, "oi-prefix",
                    "SELECT 'observe' AS SRC, COUNT(*) AS CNT FROM " + S + "CONFIG_OBSERVE_ITEM "
                            + "WHERE SUBSTR(ITEM_CODE, 1, 3) = 'oi_'");

            out.println("--- 7.3 方案 §5.1 提到的 param_IBPm / param_NIBPm / param_VTe 是否存在 ---");
            q(out, c, "param-named",
                    "SELECT ITEM_CODE, ITEM_NAME, ITEM_UNIT FROM " + S + "CONFIG_OBSERVE_ITEM "
                            + "WHERE ITEM_CODE IN ('param_IBPm','param_NIBPm','param_VTe','param_set_FiO2',"
                            + "'param_Ppeak','oi_IBPm','oi_NIBPm','oi_VTe')");

            // ---------- 附加：MAP 与升压药的可用性 ----------
            out.println("=== 附加 A. MAP 两项的取值域（SOFA 循环项下限 70）===");
            q(out, c, "map-range",
                    "SELECT ITEM_CODE, COUNT(*) AS CNT, MIN(ITEM_VALUE) AS MIN_V, MAX(ITEM_VALUE) AS MAX_V "
                            + "FROM " + S + "PATIENT_OBSERVE_MODULE_ITEM_RECORD "
                            + "WHERE ITEM_CODE IN ('oi_pjy','oi_ycpjy') GROUP BY ITEM_CODE");

            out.println("=== 附加 B. 升压药：药名与泵速可解析性 ===");
            out.println("--- B.1 血管活性药名去重清单（看浓度格式是否统一）---");
            q(out, c, "vaso-names",
                    "SELECT NAME, COUNT(*) AS CNT, COUNT(DISTINCT PATIENT_ID) AS PTS "
                            + "FROM " + S + "PATIENT_ADVICE_EXECUTE "
                            + "WHERE NAME LIKE '%去甲%' OR NAME LIKE '%多巴胺%' "
                            + "OR NAME LIKE '%肾上腺素%' OR NAME LIKE '%多巴酚丁胺%' "
                            + "GROUP BY NAME ORDER BY PTS DESC");

            out.println("--- B.2 泵速单位分布（SOFA 需要 µg/kg/min，泵速是 ml/h）---");
            q(out, c, "speed-units",
                    "SELECT DRUG_SPEED_UNIT, COUNT(*) AS CNT, "
                            + "SUM(CASE WHEN DRUG_NOW_SPEED IS NOT NULL THEN 1 ELSE 0 END) AS HAS_SPEED "
                            + "FROM " + S + "PATIENT_ADVICE_EXECUTE "
                            + "WHERE NAME LIKE '%去甲%' OR NAME LIKE '%多巴胺%' "
                            + "OR NAME LIKE '%肾上腺素%' OR NAME LIKE '%多巴酚丁胺%' "
                            + "GROUP BY DRUG_SPEED_UNIT");

            out.println("--- B.3 体重字段可用性（折算 µg/kg/min 的分母）---");
            q(out, c, "weight-field",
                    "SELECT COUNT(*) AS STAYS, "
                            + "SUM(CASE WHEN STANDARD_WEIGHT IS NOT NULL THEN 1 ELSE 0 END) AS HAS_STD_WEIGHT, "
                            + "SUM(CASE WHEN WEIGHT IS NOT NULL THEN 1 ELSE 0 END) AS HAS_WEIGHT "
                            + "FROM " + S + "PATIENT_INFO");

            out.println("=== 完成 ===");
        }
        System.out.println("已写入 " + outFile);
    }

    /**
     * 用 DatabaseMetaData 取某张表的真实列清单。
     * <p>
     * <b>为什么必须先自查而不是直接假设列名：</b>留档里 {@code patient_abs_record_item}
     * 只记录过 {@code item_unit} 一列，从没采过完整结构。若直接按方案描述写
     * {@code PATIENT_ID} 而该列实际叫别的名字，整条 SQL 会以"列不存在"失败——
     * 而这次勘查的目的恰恰是发现这类不符，不能让它自己被这种错误打断。
     */
    static void cols(PrintWriter out, Connection c, String table) {
        out.println("[" + table + "-columns]");
        try {
            DatabaseMetaData md = c.getMetaData();
            // DM 默认大写存标识符，两种写法都试
            for (String t : new String[]{table, table.toLowerCase()}) {
                java.util.List<String> found = new java.util.ArrayList<>();
                try (ResultSet rs = md.getColumns(null, null, t, null)) {
                    while (rs.next()) {
                        found.add(rs.getString("COLUMN_NAME") + ":" + rs.getString("TYPE_NAME"));
                    }
                }
                if (!found.isEmpty()) {
                    out.println("  " + String.join(", ", found));
                    break;
                }
            }
        } catch (SQLException e) {
            out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
        }
        out.println();
    }

    /**
     * 执行一条只读查询并打印。
     * <p>失败不中断整个勘查：单条 SQL 因列名不符而报错，正说明源结构与方案描述有出入，
     * 这条信息本身就要留在输出里，而不是让整轮勘查停下来。
     */
    static void q(PrintWriter out, Connection c, String label, String sql) {
        out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 60) {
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
