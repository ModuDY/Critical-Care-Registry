import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code drug_code} 的行级覆盖率，分「全部药品」与「血管活性药」两段。
 *
 * <p><b>为什么必须分行级而不是 code 级：</b>先前只测了 distinct code
 * （3,178 个里 889 个能在 {@code config_drug} 找到），但事实表的对账按<b>行</b>算。
 * 一次泵注的溶媒和附加药 code 命中率可能差一个数量级，
 * 只看 code 数会把「大部分行都命中」误判成「只有三成能用」。
 *
 * <p>另外确认 {@code dim_item} 的唯一约束形状：若只有 (source_module, item_code)
 * 唯一，drug 字典同步可以直接复用 {@code DimItemDictionaryLoader}；
 * 若还有别的约束，需要另建装载器。
 *
 * <p>用法：{@code java DrugCoverageProbe <A|B>}
 */
public class DrugCoverageProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            System.out.println("========== " + side + " 院 drug_code 行级覆盖 ==========");

            String join = " FROM " + src + ".patient_advice_execute_drug d"
                    + " JOIN " + src + ".patient_advice_execute e"
                    + " ON e.id = d.execute_id AND e.del_flag = 0"
                    + " WHERE d.del_flag = 0";

            System.out.println("  [全部] 有效关联行=" + one(st, "SELECT COUNT(*)" + join));
            System.out.println("  [全部] drug_code 非空=" + one(st, "SELECT COUNT(*)" + join
                    + " AND d.drug_code IS NOT NULL AND d.drug_code <> ''"));
            System.out.println("  [全部] drug_code 在 config_drug 命中=" + one(st,
                    "SELECT COUNT(*)" + join + " AND d.drug_code <> ''"
                            + " AND EXISTS (SELECT 1 FROM " + src
                            + ".config_drug g WHERE g.drug_code = d.drug_code)"));

            String vaso = " AND (d.drug_name LIKE '%去甲%' OR d.drug_name LIKE '%多巴胺%'"
                    + " OR d.drug_name LIKE '%肾上腺素%' OR d.drug_name LIKE '%多巴酚丁胺%')";
            System.out.println("  [血管活性药] 行数=" + one(st, "SELECT COUNT(*)" + join + vaso));
            System.out.println("  [血管活性药] code 命中=" + one(st, "SELECT COUNT(*)" + join + vaso
                    + " AND d.drug_code <> '' AND EXISTS (SELECT 1 FROM " + src
                    + ".config_drug g WHERE g.drug_code = d.drug_code)"));
            System.out.println("  [血管活性药] 未命中 code 的样本=" + rows(st,
                    "SELECT d.drug_code, d.drug_name, COUNT(*) AS n" + join + vaso
                            + " AND d.drug_code <> '' AND NOT EXISTS (SELECT 1 FROM " + src
                            + ".config_drug g WHERE g.drug_code = d.drug_code)"
                            + " GROUP BY d.drug_code, d.drug_name ORDER BY n DESC"));

            System.out.println("--- dim_item 唯一约束 ---");
            System.out.println("    " + rows(st, mysql
                    ? "SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS cols,"
                    + " NON_UNIQUE FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + DB
                    + "' AND TABLE_NAME='dim_item' GROUP BY INDEX_NAME, NON_UNIQUE"
                    : "SELECT CONSTRAINT_NAME, LISTAGG(COLUMN_NAME, ',')"
                    + " WITHIN GROUP (ORDER BY POSITION) AS cols, 0 AS non_unique"
                    + " FROM ALL_CONSTRAINTS c JOIN ALL_CONS_COLUMNS USING (OWNER, CONSTRAINT_NAME,"
                    + " TABLE_NAME) WHERE c.OWNER='" + DB + "' AND c.TABLE_NAME='DIM_ITEM'"
                    + " AND c.CONSTRAINT_TYPE IN ('U','P') GROUP BY CONSTRAINT_NAME"));

            System.out.println("--- dim_item 现有 source_module 分布 ---");
            System.out.println("    " + rows(st, "SELECT source_module, COUNT(*) AS n FROM " + DB
                    + ".dim_item GROUP BY source_module ORDER BY n DESC"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            return "ERR " + m.substring(0, Math.min(70, m.length()));
        }
    }

    private static String rows(Statement st, String sql) {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            int shown = 0;
            while (rs.next() && shown++ < 20) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append("=");
                    }
                    sb.append(rs.getString(i));
                }
            }
        } catch (Exception e) {
            return "ERR";
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }
}
