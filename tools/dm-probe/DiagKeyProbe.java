import java.sql.*;
import java.util.*;

/** 只读：这家医院的诊断源里，有没有能标识「主/次」的字段。 */
public class DiagKeyProbe {
    static Connection c;
    static void h(String s){ System.out.println("\n========== "+s+" =========="); }
    static void q(String sql){
        try (Statement st=c.createStatement(); ResultSet rs=st.executeQuery(sql)){
            ResultSetMetaData md=rs.getMetaData(); int n=md.getColumnCount();
            StringBuilder hd=new StringBuilder();
            for(int i=1;i<=n;i++) hd.append(String.format("%-30s",md.getColumnLabel(i)));
            System.out.println(hd);
            int k=0;
            while(rs.next()){
                StringBuilder l=new StringBuilder();
                for(int i=1;i<=n;i++){ String v=rs.getString(i);
                    l.append(String.format("%-30s", v==null?"(null)":(v.length()>28?v.substring(0,28):v))); }
                System.out.println(l); k++;
                if(k>30){ System.out.println("  ...(截断)"); break; }
            }
            if(k==0) System.out.println("  (0 行)");
        } catch(SQLException e){ System.out.println("  [失败] "+e.getMessage()); }
    }
    public static void main(String[] a) throws Exception {
        Properties p=new Properties();
        try(java.io.FileInputStream in=new java.io.FileInputStream("tools/dm-probe/dm-probe.local.properties")){ p.load(in); }
        Class.forName("dm.jdbc.driver.DmDriver");
        try(Connection conn=DriverManager.getConnection(p.getProperty("dm.url"),p.getProperty("dm.user"),p.getProperty("dm.pwd"))){
            c=conn;

            h("1. stg_diagnosis 的列清单");
            q("SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH FROM ALL_TAB_COLUMNS"
            + " WHERE OWNER='ZING_CCR_DB_PROD' AND TABLE_NAME='STG_DIAGNOSIS' ORDER BY COLUMN_ID");

            h("2. diag_level 分布（代码注释说 A 院全空，看这家）");
            q("SELECT diag_level, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + " WHERE del_flag='0' GROUP BY diag_level ORDER BY cnt DESC");

            h("3. diag_kind_name 分布");
            q("SELECT diag_kind_name, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + " WHERE del_flag='0' GROUP BY diag_kind_name ORDER BY cnt DESC");

            h("4. diag_type_code 与 diag_type_name 的对应");
            q("SELECT diag_type_code, diag_type_name, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + " WHERE del_flag='0' GROUP BY diag_type_code, diag_type_name ORDER BY cnt DESC");

            h("5. src_sort_no 分布（排序号能否区分主次）");
            q("SELECT src_sort_no, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + " WHERE del_flag='0' GROUP BY src_sort_no ORDER BY cnt DESC");

            h("6. 源表 patient_info_diagnosis 的列清单");
            q("SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH FROM ALL_TAB_COLUMNS"
            + " WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME='PATIENT_INFO_DIAGNOSIS' ORDER BY COLUMN_ID");

            h("7. 一次住院的诊断类型顺序抽样（看能否按类型优先级挑主诊断）");
            q("SELECT encounter_id, diag_type_name, COUNT(*) AS cnt, MIN(src_sort_no) AS min_sort"
            + " FROM zing_ccr_db_prod.stg_diagnosis d"
            + " WHERE del_flag='0' AND encounter_id IN (SELECT MIN(encounter_id) FROM zing_ccr_db_prod.stg_diagnosis)"
            + " GROUP BY encounter_id, diag_type_name ORDER BY min_sort");

            h("8. 每个住院「出院诊断」条数分布（若普遍=1，可当主要诊断）");
            q("SELECT cnt AS 出院诊断条数, COUNT(*) AS 住院数 FROM ("
            + "  SELECT encounter_id, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + "  WHERE del_flag='0' AND diag_type_name='出院诊断' GROUP BY encounter_id"
            + ") t GROUP BY cnt ORDER BY cnt");

            h("9. 每个住院「入院诊断」条数分布");
            q("SELECT cnt AS 入院诊断条数, COUNT(*) AS 住院数 FROM ("
            + "  SELECT encounter_id, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + "  WHERE del_flag='0' AND diag_type_name='入院诊断' GROUP BY encounter_id"
            + ") t GROUP BY cnt ORDER BY cnt");

            System.out.println("\n完成（全程只读）");
        }
    }
}
