import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核查 {@code fact_medication} 隔离率偏高的原因。
 *
 * <p><b>为什么 181,732 行（19%）被隔离必须查清：</b>隔离原因是
 * 「{@code execute_id} 在 {@code stg_advice_execute} 中不存在」。这有两种可能：
 * <ol>
 *   <li><b>源侧真实孤儿</b>——药品明细的上级执行记录已作废删除，属数据现状；
 *   <li><b>两表抽取时差</b>——{@code stg_advice_execute} 是更早的批次，
 *       那之后新增的执行记录不在 STG 里，于是新药品明细找不到上级。
 * </ol>
 * 前者只能接受并说明；后者是<b>可修的顺序问题</b>——先抽 execute 再抽 drug
 * 就能把大部分孤儿补上。两者的区别在于：孤儿在<b>源库</b>里是否真的不存在。
 *
 * <p>本探针直接拿隔离的 execute_id 回源库查，命中数就是「两表时差」的大小。
 */
public class MedOrphanProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC_DB = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "B";
        boolean mysql = "A".equals(side);
        String url = mysql ? DmEnv.myUrl() : DmEnv.dmUrl();
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.myPwd();
        // 防御：两边口令相同只是当前站点的情况，取正确的那一个
        if (!mysql) {
            pwd = DmEnv.dmPwd();
        }
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");

        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            long drugStg = scalar(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute_drug");
            long execStg = scalar(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute");
            long drugSrc = scalar(st, "SELECT COUNT(*) FROM " + SRC_DB
                    + ".patient_advice_execute_drug");
            long execSrc = scalar(st, "SELECT COUNT(*) FROM " + SRC_DB
                    + ".patient_advice_execute");
            System.out.printf("  STG  drug=%,d  execute=%,d%n", drugStg, execStg);
            System.out.printf("  源库 drug=%,d  execute=%,d%n", drugSrc, execSrc);

            // 抽 5 万个在 STG execute 里找不到的 execute_id，回源库查
            String orphanIds = "SELECT d.src_execute_id FROM " + DB + ".stg_advice_execute_drug d"
                    + " LEFT JOIN " + DB + ".stg_advice_execute e"
                    + " ON e.src_record_id = d.src_execute_id"
                    + " WHERE e.src_record_id IS NULL AND d.src_execute_id IS NOT NULL";
            long orphanTotal = scalar(st, "SELECT COUNT(*) FROM (" + orphanIds + ") t");
            System.out.printf("  STG 内孤儿 drug 行 = %,d%n", orphanTotal);

            // 这些孤儿在源库里是否存在
            String existsInSource = "SELECT COUNT(*) FROM " + SRC_DB + ".patient_advice_execute e"
                    + " JOIN (" + orphanIds + ") t ON t.src_execute_id = CAST(e.id AS CHAR)";
            try {
                long inSource = scalar(st, existsInSource);
                System.out.printf("  其中在源库 execute 里<b>存在</b> = %,d  ← 这部分是两表抽取时差%n",
                        inSource);
                System.out.printf("  源库也不存在（真孤儿）        = %,d%n", orphanTotal - inSource);
            } catch (Exception e) {
                System.out.println("  源库比对失败（类型转换）: " + first(e.getMessage()));
            }
        } catch (Exception e) {
            System.out.println("  失败: " + first(e.getMessage()));
        }
    }

    private static long scalar(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private static String first(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}
