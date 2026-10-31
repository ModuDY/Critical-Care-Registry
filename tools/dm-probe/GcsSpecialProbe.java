import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 查 GCS 中含 D / C 特殊标记的记录，确定它们的分值与真实含义。
 *
 * <p><b>为什么必须有这一步：</b>初次解析器只认 {@code E1-4 / V(T|1-5) / M1-6}，
 * 把 {@code E4VDM6}(237 条)、{@code ECVTM1}(93 条) 当成了无法解析。
 * 但 ICU 的标准 GCS 记法里，V/D 与 E/C 都是合法的特殊状态
 * （镇静插管、无法评估），不是脏数据。靠猜会猜错，必须看源库自己的 json 怎么说。
 *
 * <p>只读。
 */
public class GcsSpecialProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("gcs-special.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            String[] forms = {"E4VDM6", "ECVTM1", "E4VDM4", "E4VT", "E4M6", "VTM3", "E4V5", "16", "镇静"};

            for (String f : forms) {
                out.println("########## [" + f + "]");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT s.score_value, s.score_json_value "
                             + "FROM zing_icu_db_prod.patient_doc_record r "
                             + "JOIN zing_icu_db_prod.patient_doc_record_score s ON s.doc_record_id=r.id "
                             + "WHERE s.del_flag=0 AND r.doc_code='Z_ICU_GCS' AND s.score_value='" + f + "' "
                             + "ORDER BY LENGTH(s.score_json_value) DESC LIMIT 3")) {
                    while (rs.next()) {
                        out.println("  raw=" + rs.getString(1));
                        out.println("  json=" + rs.getString(2));
                    }
                }
                out.println();
            }

            // 该编码的所有 D / C 形态及其频次，确认字母是否只在特定位置出现
            out.println("########## 含 D 或 C 的全部形态");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT s.score_value, COUNT(1) AS n FROM zing_icu_db_prod.patient_doc_record r "
                         + "JOIN zing_icu_db_prod.patient_doc_record_score s ON s.doc_record_id=r.id "
                         + "WHERE s.del_flag=0 AND r.doc_code='Z_ICU_GCS' "
                         + "AND (INSTR(s.score_value,'D')>0 OR INSTR(s.score_value,'C')>0) "
                         + "GROUP BY s.score_value ORDER BY n DESC")) {
                while (rs.next()) {
                    out.println("  [" + rs.getString(1) + "]  n=" + rs.getString(2));
                }
            }
        }
        System.out.println("done");
    }
}
