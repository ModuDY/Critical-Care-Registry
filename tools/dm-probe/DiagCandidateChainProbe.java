import java.sql.*;
import java.util.*;

/**
 * 精确复现 {@code FactDiagnosisLoader#readFinalPrimary} 的候选竞争链（只读）。
 *
 * <p>要回答的核心问题：把「主要诊断」从写死字符串改成类型优先级后，
 * 「候选竞争层」是否还有<b>第二条独立成因</b>会让住院拿不到 winner？
 * 现有三层过滤链缺一不可：
 * <ol>
 *   <li>src_record_id 非空、src_patient_id 可解析成雪花 → 能定位 dim_stay；</li>
 *   <li>dim_stay.src_stay_id → encounter_id；</li>
 *   <li>住院窗 {@code contains(diag_time)}（dim_encounter 缺行按 OPEN_ENDED 放开）。</li>
 * </ol>
 * 逐层统计「还剩多少个住院能产出 winner」，定位真正的瓶颈层。
 */
public class DiagCandidateChainProbe {

    static Connection c;

    static void h(String s) { System.out.println("\n===== " + s + " ====="); }

    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-32s", md.getColumnLabel(i)));
            System.out.println("-- " + title);
            System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    l.append(String.format("%-32s", v == null ? "(null)" : v));
                }
                System.out.println(l);
                if (++k > 40) { System.out.println("  ..."); break; }
            }
            if (k == 0) System.out.println("  (0 行)");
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

            h("1. dim_stay src_stay_id 可解析性（第 1 层：能否从 src_patient_id 关联到停留）");
            q("dim_stay 行数与 src_stay_id 形态",
                "SELECT COUNT(*) AS total,"
                    + " SUM(CASE WHEN src_stay_id IS NULL OR src_stay_id='' THEN 1 ELSE 0 END) AS empty_key,"
                    + " SUM(CASE WHEN REGEXP_LIKE(src_stay_id,'^[0-9]{19}$') THEN 1 ELSE 0 END) AS snowflake19,"
                    + " SUM(CASE WHEN NOT REGEXP_LIKE(src_stay_id,'^[0-9]+$') THEN 1 ELSE 0 END) AS non_numeric"
                    + " FROM zing_ccr_db_prod.dim_stay");

            h("2. 第 1 层损耗：STG 诊断里 src_patient_id 匹配不上 dim_stay.src_stay_id 的行/住院");
            q("STG 诊断的 src_patient_id 关联成功率",
                "SELECT COUNT(*) AS stg_rows,"
                    + " SUM(CASE WHEN ds.id IS NULL THEN 1 ELSE 0 END) AS orphan_rows,"
                    + " COUNT(DISTINCT CASE WHEN ds.id IS NOT NULL THEN ds.encounter_id END) AS reachable_enc"
                    + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                    + " LEFT JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                    + " WHERE sg.del_flag='0'");

            h("3. 第 3 层：按住院窗过滤后，还剩多少住院有窗内候选");
            // 完全复现 EncounterWindow.contains：
            //   admit_time 非空且 diag_time < admit -> 滤
            //   discharge_time 非空且 diag_time > discharge+1天 -> 滤
            //   dim_encounter 缺行 -> OPEN_ENDED（全放）
            q("逐层剩余住院数（优先级列表=全部类型）",
                "SELECT COUNT(DISTINCT ds.encounter_id) AS after_layer12,"
                    + " COUNT(DISTINCT CASE WHEN (e.id IS NULL"
                    + "       OR ((e.admit_time IS NULL OR sg.diag_time >= e.admit_time)"
                    + "       AND (e.discharge_time IS NULL OR sg.diag_time <= e.discharge_time + 1)))"
                    + "     THEN ds.encounter_id END) AS after_layer3_window"
                    + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                    + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                    + " LEFT JOIN zing_ccr_db_prod.dim_encounter e ON e.id = ds.encounter_id"
                    + " WHERE sg.del_flag='0'");

            h("4. 只允许「出院诊断(2)」一种类型时，窗内覆盖率下降多少");
            q("窄列表的损耗（证明必须保留兜底）",
                "SELECT COUNT(DISTINCT CASE WHEN sg.diag_type_code='2' THEN ds.encounter_id END) AS only_discharge,"
                    + " COUNT(DISTINCT ds.encounter_id) AS all_types"
                    + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                    + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                    + " LEFT JOIN zing_ccr_db_prod.dim_encounter e ON e.id = ds.encounter_id"
                    + " WHERE sg.del_flag='0'"
                    + "   AND (e.id IS NULL"
                    + "     OR ((e.admit_time IS NULL OR sg.diag_time >= e.admit_time)"
                    + "     AND (e.discharge_time IS NULL OR sg.diag_time <= e.discharge_time + 1)))");

            h("5. 住院窗内只有单一类型的住院数（决定兜底有多重要）");
            q("窗内类型数分布",
                "SELECT type_cnt, COUNT(*) AS enc_cnt FROM ("
                    + " SELECT ds.encounter_id, COUNT(DISTINCT sg.diag_type_code) AS type_cnt"
                    + "  FROM zing_ccr_db_prod.stg_diagnosis sg"
                    + "  JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                    + "  LEFT JOIN zing_ccr_db_prod.dim_encounter e ON e.id = ds.encounter_id"
                    + "  WHERE sg.del_flag='0'"
                    + "    AND (e.id IS NULL"
                    + "      OR ((e.admit_time IS NULL OR sg.diag_time >= e.admit_time)"
                    + "      AND (e.discharge_time IS NULL OR sg.diag_time <= e.discharge_time + 1)))"
                    + "  GROUP BY ds.encounter_id) t GROUP BY type_cnt ORDER BY type_cnt");

            h("6. 精确模拟：优先级 + 兜底，STG 侧能覆盖多少住院（应与 fact 侧 2,735 对齐）");
            String prio = "CASE sg.diag_type_code"
                    + " WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5 WHEN '3' THEN 6 WHEN '9' THEN 7 WHEN '13' THEN 8"
                    + " WHEN '11' THEN 9 WHEN '5' THEN 10 WHEN '10' THEN 11 WHEN '12' THEN 12"
                    + " WHEN '14' THEN 13 WHEN '55' THEN 14 WHEN '56' THEN 15 WHEN '52' THEN 16"
                    + " ELSE 999 END";
            q("STG 侧全链路复现（含兜底）",
                "SELECT COUNT(*) AS enc_with_winner FROM ("
                    + " SELECT ds.encounter_id, ROW_NUMBER() OVER (PARTITION BY ds.encounter_id"
                    + "   ORDER BY " + prio + " ASC, sg.diag_time DESC, sg.src_record_id DESC) rn"
                    + "  FROM zing_ccr_db_prod.stg_diagnosis sg"
                    + "  JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                    + "  LEFT JOIN zing_ccr_db_prod.dim_encounter e ON e.id = ds.encounter_id"
                    + "  WHERE sg.del_flag='0'"
                    + "    AND (e.id IS NULL"
                    + "      OR ((e.admit_time IS NULL OR sg.diag_time >= e.admit_time)"
                    + "      AND (e.discharge_time IS NULL OR sg.diag_time <= e.discharge_time + 1)))"
                    + ") t WHERE rn=1");

            h("7. 「无窗」住院（dim_encounter 缺行）是否影响覆盖");
            q("dim_stay 的 encounter 在 dim_encounter 里缺失数",
                "SELECT COUNT(DISTINCT ds.encounter_id) AS enc_missing_window"
                    + " FROM zing_ccr_db_prod.dim_stay ds"
                    + " LEFT JOIN zing_ccr_db_prod.dim_encounter e ON e.id = ds.encounter_id"
                    + " WHERE ds.del_flag='0' AND e.id IS NULL");

            h("8. 队列页口径：筛选走全部类型、显示走 final —— 改造后两处是否一致");
            q("脓毒队列按 dim_stay 计的停留数与有 winner 的停留数（改造后预期）",
                "SELECT COUNT(*) AS sepsis_stays,"
                    + " SUM(CASE WHEN w.encounter_id IS NOT NULL THEN 1 ELSE 0 END) AS stays_with_winner"
                    + " FROM zing_ccr_db_prod.dim_stay s"
                    + " LEFT JOIN (SELECT DISTINCT encounter_id FROM ("
                    + "    SELECT ds.encounter_id, ROW_NUMBER() OVER (PARTITION BY ds.encounter_id"
                    + "      ORDER BY " + prio + " ASC, sg.diag_time DESC, sg.src_record_id DESC) rn"
                    + "     FROM zing_ccr_db_prod.stg_diagnosis sg"
                    + "     JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                    + "     LEFT JOIN zing_ccr_db_prod.dim_encounter e ON e.id = ds.encounter_id"
                    + "     WHERE sg.del_flag='0'"
                    + "       AND (e.id IS NULL"
                    + "         OR ((e.admit_time IS NULL OR sg.diag_time >= e.admit_time)"
                    + "         AND (e.discharge_time IS NULL OR sg.diag_time <= e.discharge_time + 1)))"
                    + "   ) t WHERE rn=1) w ON w.encounter_id = s.encounter_id"
                    + " WHERE s.del_flag='0'"
                    + "   AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis dg"
                    + "     WHERE dg.encounter_id=s.encounter_id AND dg.del_flag='0'"
                    + "       AND dg.diag_name LIKE '%脓毒%')");

            System.out.println("\n完成（全程只读）");
        }
    }
}
