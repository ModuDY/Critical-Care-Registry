import java.sql.*;
import java.util.*;
public class DiagTypeProbe {
    static Connection c;
    static void h(String s){ System.out.println("\n===== "+s+" ====="); }
    static void q(String sql){
        try (Statement st=c.createStatement(); ResultSet rs=st.executeQuery(sql)){
            ResultSetMetaData md=rs.getMetaData(); int n=md.getColumnCount();
            StringBuilder hd=new StringBuilder();
            for(int i=1;i<=n;i++) hd.append(String.format("%-26s",md.getColumnLabel(i)));
            System.out.println(hd);
            int k=0;
            while(rs.next()){
                StringBuilder l=new StringBuilder();
                for(int i=1;i<=n;i++){ String v=rs.getString(i);
                    l.append(String.format("%-26s", v==null?"(null)":(v.length()>24?v.substring(0,24):v))); }
                System.out.println(l); k++;
                if(k>25){ System.out.println("  ..."); break; }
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
            h("1. 源表 diag_type（TINYINT）取值分布");
            q("SELECT diag_type, COUNT(*) AS cnt FROM zing_icu_db_prod.patient_info_diagnosis"
            + " WHERE del_flag=0 GROUP BY diag_type ORDER BY cnt DESC");

            h("2. 源表 diag_type × diag_type_name 交叉");
            q("SELECT diag_type, diag_type_name, COUNT(*) AS cnt FROM zing_icu_db_prod.patient_info_diagnosis"
            + " WHERE del_flag=0 GROUP BY diag_type, diag_type_name ORDER BY cnt DESC");

            h("3. 源表 status（TINYINT）取值分布");
            q("SELECT status, COUNT(*) AS cnt FROM zing_icu_db_prod.patient_info_diagnosis"
            + " WHERE del_flag=0 GROUP BY status ORDER BY cnt DESC");

            h("4. 源表 is_auto 分布");
            q("SELECT is_auto, COUNT(*) AS cnt FROM zing_icu_db_prod.patient_info_diagnosis"
            + " WHERE del_flag=0 GROUP BY is_auto ORDER BY cnt DESC");

            h("5. STG 里 diag_type 分布（装载是否保留）");
            q("SELECT diag_type, COUNT(*) AS cnt FROM zing_ccr_db_prod.stg_diagnosis"
            + " WHERE del_flag='0' GROUP BY diag_type ORDER BY cnt DESC");

            h("6. 某住院的全部诊断（含 diag_type / status）");
            q("SELECT patient_id, diag_name, diag_type_name, diag_type, status, sort_no, diag_time"
            + " FROM zing_icu_db_prod.patient_info_diagnosis WHERE del_flag=0"
            + "  AND patient_id=(SELECT MIN(patient_id) FROM zing_icu_db_prod.patient_info_diagnosis"
            + "      WHERE del_flag=0 AND diag_name LIKE '%脓毒%') ORDER BY diag_time");

            System.out.println("\n完成（只读）");
        }
    }
}
