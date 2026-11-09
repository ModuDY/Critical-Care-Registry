import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：{@code patientTotal} 到底是精确值还是下界。
 *
 * <p><b>为什么要问这一句：</b>队列检索的「例患者」由
 * {@code COUNT(DISTINCT patient_id)} 得来，而 {@code COUNT(DISTINCT x)} 会
 * <b>跳过 NULL</b>。若 {@code dim_stay} 里存在 {@code patient_id IS NULL} 的
 * 在库停留，那么这个数就不是「患者数」，而是「<b>可归属</b>患者数」——
 * 少了的那部分病人不会报错，只会静默消失。这与本轮反复处理的「例/条」
 * 是同一类错：单位（口径）贴错，数值本身却看着很对。
 *
 * <p><b>判据：</b>
 * <ul>
 *   <li>NULL 数 = 0 → 可以写「例患者」（精确值）</li>
 *   <li>NULL 数 &gt; 0 → 必须写「例可归属患者」，并在 denominators[].definition
 *       里点明「跳过 patient_id 为空的停留」</li>
 * </ul>
 *
 * <p>只发 SELECT。任何 DDL/DML 都不得出现在本文件里。
 */
public class PatientNullProbe {

    static String myUrl() {
        return DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=120000");
    }

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
            c.setCatalog("zing_ccr_db_prod");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);

                // 1. 决定性的一句：在库停留里有多少条 patient_id 为空
                count(st, "1. del_flag='0' 且 patient_id IS NULL 的停留数",
                        "SELECT COUNT(*) FROM dim_stay WHERE del_flag='0' AND patient_id IS NULL");

                // 2. 分母：在库停留总数（应与 6,623 对上，对不上说明口径变了）
                count(st, "2. del_flag='0' 的停留总数",
                        "SELECT COUNT(*) FROM dim_stay WHERE del_flag='0'");

                // 3. 当前「患者数」的实际取值（COUNT DISTINCT 跳过 NULL）
                count(st, "3. COUNT(DISTINCT patient_id)（del_flag='0'）",
                        "SELECT COUNT(DISTINCT patient_id) FROM dim_stay WHERE del_flag='0'");

                // 4. 患者维度表的行数——与 3 对照，判断「患者数」该取哪一边
                count(st, "4. dim_patient 在库行数",
                        "SELECT COUNT(*) FROM dim_patient WHERE del_flag='0'");

                // 5. 住院粒度：排除「一次住院多次停留」造成的高估
                count(st, "5. COUNT(DISTINCT encounter_id)（del_flag='0'）",
                        "SELECT COUNT(DISTINCT encounter_id) FROM dim_stay WHERE del_flag='0'");

                // 6. 若 NULL 非 0，看这些停留长什么样（最多 5 条，只读）
                //    列名是 id 不是 stay_id——实测报过 1054 Unknown column 'stay_id'。
                rows(st, "6. patient_id 为空的停留样本（最多 5 条）",
                        "SELECT id, encounter_id, patient_id, in_depart_time"
                                + " FROM dim_stay WHERE del_flag='0' AND patient_id IS NULL"
                                + " ORDER BY in_depart_time DESC LIMIT 5");
            }
        }
    }

    private static void count(Statement st, String title, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            System.out.println(title + " = " + rs.getLong(1));
        }
    }

    private static void rows(Statement st, String title, String sql) throws Exception {
        System.out.println("--- " + title + " ---");
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = 0;
            while (rs.next()) {
                System.out.println("    " + rs.getString(1) + " | " + rs.getString(2)
                        + " | " + rs.getString(3) + " | " + rs.getString(4));
                n++;
            }
            if (n == 0) {
                System.out.println("    （无）");
            }
        }
    }
}
