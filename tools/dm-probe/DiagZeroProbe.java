import java.sql.*;
import java.util.*;

/** 只读：定位「队列页主要诊断覆盖 0/148」的成因。 */
public class DiagZeroProbe {
    static String url, user, pwd;
    static Connection c;
    static void h(String s){ System.out.println("\n========== "+s+" =========="); }
    static void q(String sql){
        try (Statement st=c.createStatement(); ResultSet rs=st.executeQuery(sql)){
            ResultSetMetaData md=rs.getMetaData(); int n=md.getColumnCount();
            StringBuilder hd=new StringBuilder();
            for(int i=1;i<=n;i++) hd.append(String.format("%-32s",md.getColumnLabel(i)));
            System.out.println(hd);
            int k=0;
            while(rs.next()){
                StringBuilder l=new StringBuilder();
                for(int i=1;i<=n;i++){ String v=rs.getString(i);
                    l.append(String.format("%-32s", v==null?"(null)":(v.length()>30?v.substring(0,30):v))); }
                System.out.println(l); k++;
                if(k>40){ System.out.println("  ...(截断)"); break; }
            }
            if(k==0) System.out.println("  (0 行)");
        } catch(SQLException e){ System.out.println("  [失败] "+e.getMessage()); }
    }
    public static void main(String[] a) throws Exception {
        Properties p=new Properties();
        try(java.io.FileInputStream in=new java.io.FileInputStream("tools/dm-probe/dm-probe.local.properties")){ p.load(in); }
        Class.forName("dm.jdbc.driver.DmDriver");
        url=p.getProperty("dm.url"); user=p.getProperty("dm.user"); pwd=p.getProperty("dm.pwd");
        try(Connection conn=DriverManager.getConnection(url,user,pwd)){
            c = conn;

            h("1. fact_diagnosis 总量 与 is_primary / is_primary_final 分布");
            q("SELECT COUNT(*) AS total,"
            + " SUM(CASE WHEN is_primary='1' THEN 1 ELSE 0 END) AS is_primary_1,"
            + " SUM(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS is_primary_final_1,"
            + " COUNT(DISTINCT encounter_id) AS enc_cnt"
            + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'");

            h("2. diag_type_name 取值分布（前 20）");
            q("SELECT diag_type_name, COUNT(*) AS cnt FROM zing_ccr_db_prod.fact_diagnosis"
            + " WHERE del_flag='0' GROUP BY diag_type_name ORDER BY cnt DESC");

            h("3. STG 诊断表里 diag_type_name 的原始分布（判装载是否丢了类型）");
            q("SELECT diag_type_name, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + " WHERE del_flag='0' GROUP BY diag_type_name ORDER BY cnt DESC");

            h("4. is_primary_final='1' 的行 按批分布");
            q("SELECT load_batch, COUNT(*) AS cnt FROM zing_ccr_db_prod.fact_diagnosis"
            + " WHERE del_flag='0' AND is_primary_final='1' GROUP BY load_batch ORDER BY load_batch");

            h("5. diag_time 为 NULL 的比例（null 会让候选全部出局）");
            q("SELECT COUNT(*) AS total,"
            + " SUM(CASE WHEN diag_time IS NULL THEN 1 ELSE 0 END) AS null_time,"
            + " SUM(CASE WHEN diag_type_name LIKE '%主要%' AND diag_time IS NULL THEN 1 ELSE 0 END) AS primary_null_time"
            + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'");

            h("6. 含「脓毒」的诊断行 属于哪些住院、其 is_primary_final 情况");
            q("SELECT COUNT(*) AS rows_cnt, COUNT(DISTINCT encounter_id) AS enc_cnt,"
            + " SUM(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS final1"
            + " FROM zing_ccr_db_prod.fact_diagnosis"
            + " WHERE del_flag='0' AND diag_name LIKE '%脓毒%'");

            h("7. 含「脓毒」的住院里，该住院有没有任何 is_primary_final='1'");
            q("SELECT COUNT(*) AS sep_enc,"
            + " SUM(CASE WHEN EXISTS (SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis d2"
            + "   WHERE d2.encounter_id=d.encounter_id AND d2.del_flag='0' AND d2.is_primary_final='1')"
            + "   THEN 1 ELSE 0 END) AS has_final"
            + " FROM (SELECT DISTINCT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
            + "   WHERE del_flag='0' AND diag_name LIKE '%脓毒%') d");

            h("8. dim_stay / dim_encounter / dim_patient 行数");
            q("SELECT (SELECT COUNT(*) FROM zing_ccr_db_prod.dim_stay WHERE del_flag='0') AS stays,"
            + " (SELECT COUNT(*) FROM zing_ccr_db_prod.dim_encounter WHERE del_flag='0') AS encs,"
            + " (SELECT COUNT(*) FROM zing_ccr_db_prod.dim_patient WHERE del_flag='0') AS pats");

            h("9. dim_encounter 的 admit/discharge 是否为空（空窗会导致 contains 全 false）");
            q("SELECT COUNT(*) AS total,"
            + " SUM(CASE WHEN admit_time IS NULL THEN 1 ELSE 0 END) AS null_admit,"
            + " SUM(CASE WHEN discharge_time IS NULL THEN 1 ELSE 0 END) AS null_discharge"
            + " FROM zing_ccr_db_prod.dim_encounter WHERE del_flag='0'");

            h("10. 抽样：某次含脓毒的住院，其全部诊断行");
            q("SELECT encounter_id, diag_name, diag_type_name, diag_time, is_primary, is_primary_final, load_batch"
            + " FROM zing_ccr_db_prod.fact_diagnosis"
            + " WHERE del_flag='0' AND encounter_id=(SELECT MIN(encounter_id) FROM zing_ccr_db_prod.fact_diagnosis"
            + "   WHERE del_flag='0' AND diag_name LIKE '%脓毒%') ORDER BY diag_time");

            System.out.println("\n完成（全程只读）");
        }
    }
}
