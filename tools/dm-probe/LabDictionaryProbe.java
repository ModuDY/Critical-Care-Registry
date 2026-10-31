import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/** 只读核查两院 LIS 项目字典；不读取患者明细，不执行任何写操作。 */
public class LabDictionaryProbe {

    private static final String SOURCE = "zing_icu_db_prod";
    private static final String TARGET = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("lab-dictionary-probe.txt"), StandardCharsets.UTF_8)) {
            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                probe(out, c, true);
            }
            out.println();
            out.println("########## DM8 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                probe(out, c, false);
            }
        }
        System.out.println("已写入 lab-dictionary-probe.txt");
    }

    private static void probe(PrintWriter out, Connection c, boolean mysql) {
        String columns = mysql
                ? "SELECT column_name, data_type FROM information_schema.columns"
                + " WHERE table_schema='" + SOURCE + "' AND table_name='config_lis_item'"
                + " ORDER BY ordinal_position"
                : "SELECT column_name, data_type FROM all_tab_columns"
                + " WHERE owner=UPPER('" + SOURCE + "') AND table_name=UPPER('config_lis_item')"
                + " ORDER BY column_id";
        query(out, c, "config_lis_item columns", columns);
        query(out, c, "dictionary count",
                "SELECT COUNT(*) AS n FROM " + SOURCE + ".config_lis_item");
        query(out, c, "dictionary sample", "SELECT * FROM " + SOURCE + ".config_lis_item"
                + (mysql ? " LIMIT 8" : " WHERE ROWNUM <= 8"));
        String indexes = mysql
                ? "SELECT index_name, column_name, seq_in_index FROM information_schema.statistics"
                + " WHERE table_schema='" + SOURCE + "' AND table_name='patient_info_lis_item'"
                + " ORDER BY index_name, seq_in_index"
                : "SELECT index_name, column_name, column_position FROM all_ind_columns"
                + " WHERE table_owner=UPPER('" + SOURCE + "')"
                + " AND table_name=UPPER('patient_info_lis_item')"
                + " ORDER BY index_name, column_position";
        query(out, c, "patient_info_lis_item indexes", indexes);
        query(out, c, "target lab items", "SELECT source_module, COUNT(*) AS n FROM "
                + TARGET + ".dim_item WHERE del_flag='0' GROUP BY source_module");
    }

    private static void query(PrintWriter out, Connection c, String label, String sql) {
        out.println("[" + label + "]");
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(20);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int rows = 0;
                while (rs.next() && rows < 30) {
                    StringBuilder line = new StringBuilder("  |");
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        String value = rs.getString(i);
                        if (value != null && value.length() > 60) {
                            value = value.substring(0, 60) + "..";
                        }
                        line.append(' ').append(md.getColumnLabel(i)).append('=')
                                .append(value).append(" |");
                    }
                    out.println(line);
                    rows++;
                }
                if (rows == 0) {
                    out.println("  (0 rows)");
                }
            }
        } catch (Exception e) {
            out.println("  ERROR: " + e.getMessage());
        }
        out.println();
    }
}
