import java.sql.*;
import java.util.*;

/**
 * 「主要诊断」口径改造的只读验证探针。
 *
 * <p>回答四个问题：
 * <ol>
 *   <li>diag_type(TINYINT) 与 diag_kind_name（西医/中医）的相关性——验证它到底是不是
 *       「主/次标志」还是「体系标记」，从而判定它能不能当主诊断线索；</li>
 *   <li>diag_type_code 的完整取值域与 diag_type_name 的映射是否稳定一对一；</li>
 *   <li>按「类型优先级」挑 winner，能覆盖多少个住院（对全库 + 对脓毒子队列）；</li>
 *   <li>候选竞争层（readFinalPrimary 的 window.contains 二次过滤）是否还有独立成因
 *       导致 winner 缺失——即「有候选但被窗滤掉」的有多少个住院。</li>
 * </ol>
 *
 * <p><b>全程只读</b>：仅 SELECT，不向 zing_icu_db_prod / zing_doctor_db_prod 发任何 DDL/DML。
 */
public class DiagPrimaryTypeProbe {

    static Connection c;

    static void h(String s) {
        System.out.println("\n===== " + s + " =====");
    }

    static void q(String title, String sql, String... params) {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                StringBuilder hd = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    hd.append(String.format("%-28s", md.getColumnLabel(i)));
                }
                System.out.println("-- " + title);
                System.out.println(hd);
                int k = 0;
                while (rs.next()) {
                    StringBuilder l = new StringBuilder();
                    for (int i = 1; i <= n; i++) {
                        String v = rs.getString(i);
                        l.append(String.format("%-28s", v == null ? "(null)" : (v.length() > 26 ? v.substring(0, 26) : v)));
                    }
                    System.out.println(l);
                    if (++k > 40) { System.out.println("  ..."); break; }
                }
                if (k == 0) System.out.println("  (0 行)");
            }
        } catch (SQLException e) {
            System.out.println("-- " + title + " [失败] " + e.getMessage());
        }
    }

    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (java.io.FileInputStream in = new java.io.FileInputStream("tools/dm-probe/dm-probe.local.properties")) {
            p.load(in);
        }
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection conn = DriverManager.getConnection(
                p.getProperty("dm.url"), p.getProperty("dm.user"), p.getProperty("dm.pwd"))) {
            c = conn;
            c.setReadOnly(true);

            h("A. diag_type × diag_kind_name（验证是否「西医/中医」体系标记）");
            q("源表分布",
                "SELECT diag_type, diag_kind_code, diag_kind_name, COUNT(*) AS cnt"
                    + " FROM zing_icu_db_prod.patient_info_diagnosis WHERE del_flag=0"
                    + " GROUP BY diag_type, diag_kind_code, diag_kind_name ORDER BY cnt DESC");

            h("B. diag_type × diag_type_name（验证是否「主/次标志」）");
            q("源表交叉",
                "SELECT diag_type, diag_type_name, COUNT(*) AS cnt"
                    + " FROM zing_icu_db_prod.patient_info_diagnosis WHERE del_flag=0"
                    + " GROUP BY diag_type, diag_type_name ORDER BY diag_type, cnt DESC");

            h("C. diag_type_code → diag_type_name 映射稳定性（同一 code 是否只对应一个 name）");
            q("code/name 组合",
                "SELECT diag_type_code, diag_type_name, COUNT(*) AS cnt"
                    + " FROM zing_icu_db_prod.patient_info_diagnosis WHERE del_flag=0"
                    + " GROUP BY diag_type_code, diag_type_name ORDER BY diag_type_code, cnt DESC");

            h("D. 全库：按类型优先级挑 winner 能覆盖多少住院");
            // 优先级：出院诊断 > 死亡诊断 > 确定诊断 > 修正诊断 > 入院诊断 > 主要诊断(兼容A院) > 初步诊断
            // 这里用 ROW_NUMBER 模拟，按 encounter 聚合需要先映射史；改用 fact 侧近似：
            // 直接统计「每个 encounter 有多少种可作主诊断的类型」
            q("fact_diagnosis 侧：每住院可作主诊断的类型数分布",
                "SELECT type_cnt, COUNT(*) AS encounter_cnt FROM ("
                    + "  SELECT encounter_id, COUNT(DISTINCT diag_type_code) AS type_cnt"
                    + "    FROM zing_ccr_db_prod.fact_diagnosis"
                    + "   WHERE del_flag='0'"
                    + "     AND diag_type_code IN ('2','4','8','7','1','52')"
                    + "   GROUP BY encounter_id"
                    + ") t GROUP BY type_cnt ORDER BY type_cnt");

            q("fact_diagnosis 侧：可作主诊断的住院总数（上界）",
                "SELECT COUNT(DISTINCT encounter_id) AS enc_with_candidate,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = '2' THEN encounter_id END) AS enc_with_discharge,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = '4' THEN encounter_id END) AS enc_with_death,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = '8' THEN encounter_id END) AS enc_with_final,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = '7' THEN encounter_id END) AS enc_with_correct,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = '1' THEN encounter_id END) AS enc_with_admit,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = '6' THEN encounter_id END) AS enc_with_initial,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = '3' THEN encounter_id END) AS enc_with_outpatient,"
                    + "       COUNT(DISTINCT CASE WHEN diag_type_code = 'A' THEN encounter_id END) AS enc_with_other,"
                    + "       COUNT(DISTINCT encounter_id) AS enc_total"
                    + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'");

            h("E. 脓毒子队列：148 条停留 / 104 住院的覆盖潜力");
            q("脓毒队列的住院在 fact_diagnosis 里的类型分布",
                "SELECT dg.diag_type_code, dg.diag_type_name, COUNT(*) AS rows_cnt,"
                    + "       COUNT(DISTINCT dg.encounter_id) AS enc_cnt"
                    + " FROM zing_ccr_db_prod.fact_diagnosis dg"
                    + " WHERE dg.del_flag='0' AND dg.encounter_id IN ("
                    + "   SELECT DISTINCT d2.encounter_id FROM zing_ccr_db_prod.fact_diagnosis d2"
                    + "    WHERE d2.del_flag='0' AND d2.diag_name LIKE '%脓毒%')"
                    + " GROUP BY dg.diag_type_code, dg.diag_type_name ORDER BY rows_cnt DESC");

            h("F. 候选竞争层：diag_time 为 NULL 或窗外而被排除的候选有多少");
            q("全库：diag_time 非空率",
                "SELECT COUNT(*) AS total,"
                    + "       SUM(CASE WHEN diag_time IS NULL THEN 1 ELSE 0 END) AS null_time"
                    + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'");

            q("全库：住院时间窗缺失情况（dim_encounter 侧）",
                "SELECT COUNT(*) AS enc_total,"
                    + "       SUM(CASE WHEN admit_time IS NULL THEN 1 ELSE 0 END) AS null_admit,"
                    + "       SUM(CASE WHEN discharge_time IS NULL THEN 1 ELSE 0 END) AS null_discharge,"
                    + "       SUM(CASE WHEN admit_time IS NULL AND discharge_time IS NULL THEN 1 ELSE 0 END) AS both_null"
                    + " FROM zing_ccr_db_prod.dim_encounter");

            q("关键：有诊断行、但没有任何 is_primary_final='1' 的住院数（现状）",
                "SELECT COUNT(*) AS enc_with_rows,"
                    + "       SUM(CASE WHEN has_final=1 THEN 1 ELSE 0 END) AS enc_with_final"
                    + " FROM (SELECT encounter_id, MAX(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS has_final"
                    + "         FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'"
                    + "        GROUP BY encounter_id) t");

            h("G. STG 侧：类型优先级在 STG 上是否同样成立（装载前口径）");
            q("stg_diagnosis 类型分布",
                "SELECT diag_type_code, diag_type_name, COUNT(*) AS cnt,"
                    + "       COUNT(DISTINCT src_patient_id) AS patient_cnt"
                    + " FROM zing_ccr_db_prod.stg_diagnosis WHERE del_flag='0'"
                    + " GROUP BY diag_type_code, diag_type_name ORDER BY cnt DESC");

            h("H. sort_no 是否真的无区分度（决定它能否留作第二排序键）");
            q("src_sort_no 分布（fact 侧已搬入）",
                "SELECT src_sort_no, COUNT(*) AS cnt FROM zing_ccr_db_prod.fact_diagnosis"
                    + " WHERE del_flag='0' GROUP BY src_sort_no ORDER BY cnt DESC");

            System.out.println("\n完成（全程只读）");
        }
    }
}
