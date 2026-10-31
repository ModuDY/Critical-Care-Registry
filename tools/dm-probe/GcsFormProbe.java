import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 按 doc_code 分别统计 score_value 的形态，确认哪些值属于哪个评分。
 *
 * <p><b>为什么必须分 doc_code：</b>初次统计「不符合 E..V..M.. 形态」时得到
 * {@code [0] 48 万}、{@code [-1]~[-4] 各数千}，若把这些当成 GCS 的脏数据，
 * 结论会完全错——它们其实是 RASS（-5..4）与 CPOT（0..7）的分值。
 * 明细表按 {@code doc_record_id} 挂到不同 {@code doc_code} 上，
 * 不分组就会把全部评分混成一个"巨脏"的列。
 *
 * <p>只读。
 */
public class GcsFormProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("gcs-form.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            String[] codes = {"Z_ICU_GCS", "Z_ICU_RASS", "Z_ICU_SCORE_CPOT",
                              "Z_ICU_ZWPF_CAM", "Z_ICU_SCORE_YYNSPF"};

            for (String code : codes) {
                out.println("########## doc_code=" + code);
                // 该评分的取值 TOP 25
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT s.score_value, COUNT(1) AS n FROM zing_icu_db_prod.patient_doc_record r "
                             + "JOIN zing_icu_db_prod.patient_doc_record_score s ON s.doc_record_id=r.id "
                             + "WHERE s.del_flag=0 AND r.doc_code='" + code + "' "
                             + "AND s.score_value IS NOT NULL AND s.score_value<>'' "
                             + "GROUP BY s.score_value ORDER BY n DESC LIMIT 25")) {
                    while (rs.next()) {
                        out.println("  [" + rs.getString(1) + "]  n=" + rs.getString(2));
                    }
                }
                out.println();
            }

            // GCS 的编码形态占比：符合 E..V..M.. 的占多少
            out.println("########## Z_ICU_GCS 形态占比");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT SUM(CASE WHEN s.score_value REGEXP '^E[0-9]+V(T?[0-9]*)M[0-9]+$' THEN 1 ELSE 0 END) AS coded, "
                         + "SUM(CASE WHEN s.score_value REGEXP '^[0-9]+$' THEN 1 ELSE 0 END) AS numeric_cnt, "
                         + "COUNT(1) AS total FROM zing_icu_db_prod.patient_doc_record r "
                         + "JOIN zing_icu_db_prod.patient_doc_record_score s ON s.doc_record_id=r.id "
                         + "WHERE s.del_flag=0 AND r.doc_code='Z_ICU_GCS' "
                         + "AND s.score_value IS NOT NULL AND s.score_value<>''")) {
                while (rs.next()) {
                    out.println("  coded=" + rs.getString("coded")
                            + " numeric=" + rs.getString("numeric_cnt")
                            + " total=" + rs.getString("total"));
                }
            }
        }
        System.out.println("done");
    }
}
