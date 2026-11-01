import java.sql.*;
public class CleanAllProbeBatches {
    static final String DB="zing_ccr_db_prod";
    static final String[] T={"stg_observe_module_item_record","stg_io_module_item_record","stg_measure_module_item_record","stg_crrt_module_item_record","stg_ecmo_module_item_record","stg_abs_record_item","stg_patient_info_lis_item","stg_advice_execute","stg_tube_record"};
    static final String[] P={"e2e!_%","chunk!_probe","tput!_probe","timing!_probe","smoke!_%","probe!_%"};
    public static void main(String[] a) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver"); Class.forName("dm.jdbc.driver.DmDriver");
        for (boolean my : new boolean[]{true,false}) {
            System.out.println(my?"##### MariaDB":"##### DM");
            try (Connection c = DriverManager.getConnection(my?DmEnv.myUrl():DmEnv.dmUrl(), my?DmEnv.myUser():DmEnv.dmUser(), my?DmEnv.myPwd():DmEnv.dmPwd())) {
                for (String t : T) for (String p : P) {
                    long tot=0;
                    while (true) {
                        String sql = "DELETE FROM "+DB+"."+t+" WHERE load_batch LIKE '"+p+"' ESCAPE '!'"+(my?" LIMIT 100000":" AND ROWNUM <= 100000");
                        int n;
                        try (Statement st=c.createStatement()) { st.setQueryTimeout(300); n=st.executeUpdate(sql); }
                        catch (Exception e) { System.out.println("  "+t+" FAIL "+e.getMessage()); break; }
                        tot+=n; if (n<100000) break;
                    }
                    if (tot>0) System.out.println("  "+t+" ["+p+"] ? "+tot);
                }
            } catch (Exception e) { System.out.println("  conn fail "+e.getMessage()); }
        }
    }
}
