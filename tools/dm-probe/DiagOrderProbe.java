import java.sql.*;
import java.util.*;

/**
 * 决定「主诊断能否被如实挑出」的关键验证（只读）。
 *
 * <p>问题：一次住院常有多条「出院诊断」（28,046 行 / 2,910 个停留 = 平均 9.6 条）。
 * 若这些行的 {@code diag_time} 全部相同、{@code sort_no} 全为 1，那么
 * 「按 diag_time DESC 挑最新」在出院诊断内部<b>无法收敛</b>，会退化到
 * {@code src_record_id DESC}（UUID 字典序）= <b>随机挑一条</b>。
 * 那种结果比留空更糟：留空医生知道没数据，挑错他会写进论文。
 *
 * <p>因此必须实测三件事：
 * <ol>
 *   <li>同一住院同一类型内部，{@code diag_time} 有几个不同取值；</li>
 *   <li>{@code sort_no} 是否真有区分（前述已在 STG 侧实测全为 1）；</li>
 *   <li>「按 diag_time 最早 vs 最晚」挑，与临床直觉（主诊断通常先录）哪个更接近。</li>
 * </ol>
 */
public class DiagOrderProbe {
    static Connection c;
    static void h(String s) { System.out.println("\n===== " + s + " ====="); }
    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-34s", md.getColumnLabel(i)));
            System.out.println("-- " + title); System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 32) v = v.substring(0, 32) + "...";
                    l.append(String.format("%-34s", v == null ? "(null)" : v));
                }
                System.out.println(l);
                if (++k > 40) { System.out.println("  ..."); break; }
            }
            if (k == 0) System.out.println("  (0 行)");
        } catch (SQLException e) { System.out.println("-- " + title + " [失败] " + e.getMessage()); }
    }

    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (java.io.FileInputStream in = new java.io.FileInputStream("tools/dm-probe/dm-probe.local.properties")) { p.load(in); }
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection conn = DriverManager.getConnection(p.getProperty("dm.url"), p.getProperty("dm.user"), p.getProperty("dm.pwd"))) {
            c = conn; c.setReadOnly(true);

            h("1. 同住院同类型：diag_time 不同取值数分布（出院诊断）");
            q("diag_time 区分度", "SELECT time_variants, COUNT(*) AS enc_type_cnt FROM ("
                + " SELECT ds.encounter_id, COUNT(DISTINCT sg.diag_time) AS time_variants"
                + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + " WHERE sg.del_flag='0' AND sg.diag_type_code='2'"
                + " GROUP BY ds.encounter_id) t GROUP BY time_variants ORDER BY time_variants");

            h("2. 同住院同类型：行数分布（出院诊断）");
            q("行数分布", "SELECT rows_cnt, COUNT(*) AS enc_cnt FROM ("
                + " SELECT ds.encounter_id, COUNT(*) AS rows_cnt"
                + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + " WHERE sg.del_flag='0' AND sg.diag_type_code='2'"
                + " GROUP BY ds.encounter_id) t GROUP BY rows_cnt ORDER BY rows_cnt");

            h("3. sort_no 全库分布（确认无区分度）");
            q("sort_no", "SELECT sort_no, COUNT(*) AS cnt FROM zing_icu_db_prod.patient_info_diagnosis"
                + " WHERE del_flag=0 GROUP BY sort_no ORDER BY cnt DESC");

            h("4. create_time 是否比 diag_time 更有区分度（HIS 录入顺序）");
            q("create_time 区分度", "SELECT time_variants, COUNT(*) AS enc_type_cnt FROM ("
                + " SELECT ds.encounter_id, COUNT(DISTINCT sg.id) AS time_variants"
                + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + " WHERE sg.del_flag='0' AND sg.diag_type_code='2'"
                + " GROUP BY ds.encounter_id) t GROUP BY time_variants ORDER BY time_variants");

            h("5. 某住院全部出院诊断按 diag_time 排序（看有无顺序语义）");
            q("样本住院明细", "SELECT sg.diag_name, sg.diag_type_name, sg.diag_time, sg.src_sort_no, sg.src_record_id"
                + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + " WHERE sg.del_flag='0' AND sg.diag_type_code='2'"
                + "   AND ds.encounter_id = (SELECT MIN(ds2.encounter_id) FROM zing_ccr_db_prod.stg_diagnosis sg2"
                + "     JOIN zing_ccr_db_prod.dim_stay ds2 ON ds2.src_stay_id = sg2.src_patient_id"
                + "     WHERE sg2.del_flag='0' AND sg2.diag_type_code='2'"
                + "       AND ds2.encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "         WHERE del_flag='0' AND diag_name LIKE '%脓毒%'))"
                + " ORDER BY sg.diag_time, sg.src_record_id");

            h("6. 脓毒队列：出院诊断内部按「最早」vs「最晚」挑，分别挑到什么（人工判断）");
            q("对比", "SELECT enc,"
                + " MIN(CASE WHEN rn_asc=1 THEN nm END) AS earliest_pick,"
                + " MIN(CASE WHEN rn_desc=1 THEN nm END) AS latest_pick"
                + " FROM (SELECT ds.encounter_id AS enc, sg.diag_name AS nm,"
                + "   ROW_NUMBER() OVER (PARTITION BY ds.encounter_id ORDER BY sg.diag_time ASC, sg.src_record_id ASC) rn_asc,"
                + "   ROW_NUMBER() OVER (PARTITION BY ds.encounter_id ORDER BY sg.diag_time DESC, sg.src_record_id DESC) rn_desc"
                + "  FROM zing_ccr_db_prod.stg_diagnosis sg"
                + "  JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + "  WHERE sg.del_flag='0' AND sg.diag_type_code='2'"
                + "    AND ds.encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "      WHERE del_flag='0' AND diag_name LIKE '%脓毒%')) t"
                + " GROUP BY enc ORDER BY enc");

            System.out.println("\n完成（全程只读）");
        }
    }
}
