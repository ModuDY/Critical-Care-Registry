import java.sql.*;
public class DmStgState {
    public static void main(String[] a) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            for (String t : new String[]{"stg_abs_record_item","stg_doc_record_score"}) {
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_ccr_db_prod."+t)) {
                    System.out.println(t+" ??="+(rs.next()?rs.getLong(1):-1));
                } catch (Exception e) { System.out.println(t+" -> "+e.getMessage().substring(0,Math.min(60,e.getMessage().length()))); }
            }
            System.out.println("--- ?? stg_ ? ---");
            try (ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='ZING_CCR_DB_PROD' AND TABLE_NAME LIKE 'STG%' ORDER BY TABLE_NAME")) {
                while (rs.next()) System.out.println("  "+rs.getString(1));
            }
        }
    }
}
