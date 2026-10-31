import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 导出 GCS 评分的完整 score_json_value，用于确定分项编码的解析规则。
 *
 * <p><b>为什么单独写一个：</b>通用探针 {@code MyProbeOne} 会把每个值截断到 30 字符，
 * 而 GCS 的 json 长 72–99 字符、含 item1..item23 等多字段，
 * 截断后正好丢掉判断所需的部分（哪个 item 是 E、哪个是 V、T 记在哪）。
 *
 * <p>只读，不改任何数据。凭据走 {@link DmEnv}，与其他探针一致。
 */
public class GcsJsonProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("gcs-json.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            // 覆盖三类形态：V 有具体分值、V=T（插管）、以及不同分项组合
            String[] samples = {"E4V5M6", "E4VTM3", "E1VTM1", "E4V2M4", "E3VTM6", "E2VTM3"};
            for (String s : samples) {
                out.println("########## score_value=" + s);
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT score_json_value FROM zing_icu_db_prod.patient_doc_record_score "
                             + "WHERE del_flag=0 AND score_value='" + s
                             + "' ORDER BY LENGTH(score_json_value) DESC LIMIT 2")) {
                    while (rs.next()) {
                        out.println(rs.getString(1));
                    }
                }
                out.println();
            }

            // V 的所有取值形态（按频次），判断 T 是否与数字互斥
            out.println("########## 符合 E..V..M.. 形态的取值 TOP40");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT score_value, COUNT(1) AS n FROM zing_icu_db_prod.patient_doc_record_score "
                         + "WHERE del_flag=0 AND score_value REGEXP '^E[0-9]+V(T?[0-9]*)M[0-9]+$' "
                         + "GROUP BY score_value ORDER BY n DESC LIMIT 40")) {
                while (rs.next()) {
                    out.println(rs.getString(1) + "  n=" + rs.getString(2));
                }
            }

            // 不符合该形态的 GCS 值：解析器必须知道还有哪些形态存在
            out.println();
            out.println("########## 不符合 E..V..M.. 形态的 GCS 值");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT score_value, COUNT(1) AS n FROM zing_icu_db_prod.patient_doc_record_score "
                         + "WHERE del_flag=0 AND NOT (score_value REGEXP '^E[0-9]+V(T?[0-9]*)M[0-9]+$') "
                         + "AND score_value IS NOT NULL AND score_value<>'' "
                         + "GROUP BY score_value ORDER BY n DESC LIMIT 20")) {
                while (rs.next()) {
                    out.println("[" + rs.getString(1) + "]  n=" + rs.getString(2));
                }
            }
        }
        System.out.println("done");
    }
}
