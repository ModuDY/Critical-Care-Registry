import java.sql.*;
public class CleanTube {
    public static void main(String[] a) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        int total=0;
        for (int i=0;i<40;i++) {
            try (Connection c = DriverManager.getConnection(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
                 Statement st=c.createStatement()) {
                st.setQueryTimeout(12);
                int n=st.executeUpdate("DELETE FROM zing_ccr_db_prod.stg_tube_record WHERE load_batch LIKE 'e2e!_%' ESCAPE '!' LIMIT 40000");
                total+=n;
                System.out.println("  ? "+i+" ? "+n+"??? "+total);
                if (n<40000) break;
            } catch (Exception e) { System.out.println("  ? "+i+" ??("+e.getMessage().substring(0,Math.min(40,e.getMessage().length()))+")?????"); }
        }
        System.out.println("???? "+total);
    }
}
