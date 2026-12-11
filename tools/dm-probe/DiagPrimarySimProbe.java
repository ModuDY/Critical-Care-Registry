import java.sql.*;
import java.util.*;

/**
 * 「主诊断类型优先级」的覆盖率模拟（只读）。
 *
 * <p>回答：把「主要诊断」从写死字符串改成可配置类型优先级后，各个候选优先级配置
 * 分别能让多少个住院挑到 winner。这是判据预期数字的唯一来源，必须实测而不是推。
 */
public class DiagPrimarySimProbe {

    static Connection c;

    static void h(String s) { System.out.println("\n===== " + s + " ====="); }

    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-30s", md.getColumnLabel(i)));
            System.out.println("-- " + title);
            System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    l.append(String.format("%-30s", v == null ? "(null)" : v));
                }
                System.out.println(l);
                if (++k > 40) { System.out.println("  ..."); break; }
            }
            if (k == 0) System.out.println("  (0 行)");
        } catch (SQLException e) {
            System.out.println("-- " + title + " [失败] " + e.getMessage());
        }
    }

    /** 构造「按优先级 CASE 挑 winner」的 SQL 片段 */
    static String sim(String name, String priorityCase, boolean restrictToPriority) {
        String where = restrictToPriority ? " AND " + priorityCase + " IS NOT NULL" : "";
        return "SELECT '" + name + "' AS scenario,"
                + " COUNT(*) AS enc_with_winner,"
                + " (SELECT COUNT(DISTINCT encounter_id) FROM zing_ccr_db_prod.fact_diagnosis"
                + "   WHERE del_flag='0') AS enc_total"
                + " FROM (SELECT encounter_id,"
                + "   ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY"
                + "     " + priorityCase + " ASC,"
                + "     diag_time DESC, src_record_id DESC) AS rn"
                + "   FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'" + where
                + " ) t WHERE rn = 1";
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

            h("0. 基线");
            q("现状 is_primary_final='1' 覆盖",
                "SELECT COUNT(DISTINCT CASE WHEN is_primary_final='1' THEN encounter_id END) AS enc_final,"
                    + "       COUNT(DISTINCT encounter_id) AS enc_total,"
                    + "       COUNT(*) AS rows_total"
                    + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'");

            h("1. 场景 A：优先级首项=出院诊断(2)，其次死亡(4)确定(8)修正(7)入院(1)初步(6)");
            // CASE 值越小越优先；未列出的类型给 999（仍可当兜底 winner）
            String caseA = "CASE diag_type_code"
                    + " WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5 WHEN '6' THEN 6 WHEN '3' THEN 7 WHEN '9' THEN 8"
                    + " WHEN '13' THEN 9 WHEN '11' THEN 10 WHEN '5' THEN 11 WHEN '10' THEN 12"
                    + " WHEN '12' THEN 13 WHEN '14' THEN 14 WHEN '55' THEN 15 WHEN '56' THEN 16"
                    + " WHEN '52' THEN 17 ELSE 999 END";
            q("A. 全类型兜底（任何诊断都能当 winner）", sim("A_all", caseA, false));
            q("B. 只允许优先级列表内（不兜底）", sim("B_listed", caseA, true));

            h("2. 场景 C：不把「初步诊断」纳入（初诊是入院印象，不适合当最终主要诊断）");
            String caseC = "CASE diag_type_code"
                    + " WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5 WHEN '3' THEN 6 WHEN '9' THEN 7"
                    + " WHEN '13' THEN 8 WHEN '11' THEN 9 WHEN '5' THEN 10 WHEN '10' THEN 11"
                    + " WHEN '12' THEN 12 WHEN '14' THEN 13 WHEN '55' THEN 14 WHEN '56' THEN 15"
                    + " WHEN '52' THEN 16 ELSE NULL END";
            q("C. 排除初步诊断，兜底为 NULL（=无 winner）", sim("C_no_initial", caseC, true));

            h("3. 场景 D：最小可用配置（只出院+死亡+确定+修正+入院）");
            String caseD = "CASE diag_type_code"
                    + " WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5 ELSE NULL END";
            q("D. 最小配置（5 类）", sim("D_min5", caseD, true));

            h("4. 场景 E：A 院兼容（含「主要诊断」类型，但本库该类型为 0 行）");
            // 主要诊断在库里无对应 diag_type_code，只能靠 diag_type_name='主要诊断' 匹配
            String caseE = "CASE"
                    + " WHEN diag_type_name = '主要诊断' THEN 1"
                    + " WHEN diag_type_code = '2' THEN 2 WHEN diag_type_code = '4' THEN 3"
                    + " WHEN diag_type_code = '8' THEN 4 WHEN diag_type_code = '7' THEN 5"
                    + " WHEN diag_type_code = '1' THEN 6 WHEN diag_type_code = '6' THEN 7"
                    + " ELSE 999 END";
            q("E. name='主要诊断' 优先，再按 code 兜底", sim("E_name_first", caseE, false));

            h("5. 脓毒子队列（104 住院）在各场景下的覆盖");
            String sepsis = " AND encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                    + " WHERE del_flag='0' AND diag_name LIKE '%脓毒%')";
            q("脓毒 A（全兜底）",
                "SELECT COUNT(*) AS enc_with_winner FROM (SELECT encounter_id,"
                    + " ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY " + caseA + " ASC,"
                    + " diag_time DESC, src_record_id DESC) rn"
                    + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'" + sepsis
                    + ") t WHERE rn=1");
            q("脓毒 C（排除初步）",
                "SELECT COUNT(*) AS enc_with_winner FROM (SELECT encounter_id,"
                    + " ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY " + caseC + " ASC,"
                    + " diag_time DESC, src_record_id DESC) rn"
                    + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'" + sepsis
                    + "  AND " + caseC + " IS NOT NULL"
                    + ") t WHERE rn=1");
            q("脓毒队列住院总数",
                "SELECT COUNT(DISTINCT encounter_id) AS enc FROM zing_ccr_db_prod.fact_diagnosis"
                    + " WHERE del_flag='0'" + sepsis);
            q("脓毒队列停留数（dim_stay 侧，窗口条件近似）",
                "SELECT COUNT(*) AS stays FROM zing_ccr_db_prod.dim_stay s WHERE s.del_flag='0'"
                    + "   AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis dg"
                    + "     WHERE dg.encounter_id=s.encounter_id AND dg.del_flag='0'"
                    + "       AND dg.diag_name LIKE '%脓毒%')");

            h("6. winner 的 diag_type_name 分布（挑出来的是哪些类型）");
            q("A 场景 winner 的类型分布",
                "SELECT diag_type_code, diag_type_name, COUNT(*) AS enc_cnt FROM ("
                    + " SELECT encounter_id, diag_type_code, diag_type_name,"
                    + "  ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY " + caseA + " ASC,"
                    + "   diag_time DESC, src_record_id DESC) rn"
                    + "  FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0') t"
                    + " WHERE rn=1 GROUP BY diag_type_code, diag_type_name ORDER BY enc_cnt DESC");

            h("7. src_sort_no 在 STG 的分布（能否留作第二排序键）");
            q("stg_diagnosis.src_sort_no 分布",
                "SELECT src_sort_no, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
                    + " WHERE del_flag='0' GROUP BY src_sort_no ORDER BY cnt DESC");

            h("8. 同一住院同类型多条的情况（决定是否必须靠 diag_time 收敛）");
            q("每住院每类型最大条数分布",
                "SELECT cnt_per_type, COUNT(*) AS encounter_cnt FROM ("
                    + " SELECT encounter_id, diag_type_code, COUNT(*) cnt_per_type"
                    + "  FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'"
                    + "  GROUP BY encounter_id, diag_type_code) t"
                    + " GROUP BY cnt_per_type ORDER BY cnt_per_type");

            System.out.println("\n完成（全程只读）");
        }
    }
}
