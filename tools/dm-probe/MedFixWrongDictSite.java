import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 修正一处真实误操作：B 院的药品字典被误写进了 A 院的 {@code dim_item}。
 *
 * <p><b>怎么发生的：</b>{@code DimDrugLoadE2E} 里把「目标库」写死成
 * {@code DmEnv.myUrl()}（A 院 MariaDB），于是跑 {@code B} 时，
 * 源读到的是 DM 的 {@code config_drug}，目标却写到了 A 院研究库。
 *
 * <p><b>为什么必须清掉而不是留着：</b>两侧研究库是独立实例
 * （A = MariaDB / B = DM），{@code dim_item} 的唯一键是
 * {@code (source_module, item_code)}。B 院 3,806 个药品编码进来后：
 * <ul>
 *   <li>A 院 {@code dim_item} 里出现了一批 A 院病历永远不会引用的编码；</li>
 *   <li>更糟的是<b>同名不同义</b>：若两院某编码字面相同但指不同规格的药，
 *       后写入的会覆盖前者，此后 A 院该编码的 {@code item_name} 显示的是 B 院的药名。
 *       这类覆盖不报错，只是药名慢慢变错。</li>
 * </ul>
 *
 * <p>清理判据（保守）：只删「在 B 院字典里出现、且不在 A 院字典里」的编码。
 * 两院都有的编码一律不动——它们可能已经被 A 院事实表引用，
 * 删掉会让 {@code fact_medication.item_id} 指向不存在的维度行。
 *
 * <p>用法：{@code java MedFixWrongDictSite}
 */
public class MedFixWrongDictSite {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        List<String> bCodes = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(
                DmEnv.dmUrl().replace("socketTimeout=15000", "socketTimeout=900000"),
                DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT DISTINCT drug_code FROM ZING_ICU_DB_PROD.config_drug"
                             + " WHERE del_flag='0'")) {
            while (rs.next()) {
                String code = rs.getString(1);
                if (code != null && !code.isBlank()) {
                    bCodes.add(code.trim());
                }
            }
        }
        System.out.println("B 院字典编码数=" + bCodes.size());

        List<String> aCodes = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=900000"),
                DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT DISTINCT drug_code FROM zing_icu_db_prod.config_drug"
                             + " WHERE del_flag='0'")) {
            while (rs.next()) {
                String code = rs.getString(1);
                if (code != null && !code.isBlank()) {
                    aCodes.add(code.trim());
                }
            }
        }
        System.out.println("A 院字典编码数=" + aCodes.size());

        List<String> onlyB = new ArrayList<>(bCodes);
        onlyB.removeAll(aCodes);
        System.out.println("只在 B 院存在的编码=" + onlyB.size() + "（这些是误入 A 院的部分）");

        if (onlyB.isEmpty()) {
            System.out.println("无污染，无需清理");
            return;
        }

        // 分批删除，每批 200 个编码；先数再删，确认只影响 drug 模块
        long before = countA("source_module='drug'");
        int deleted = 0;
        for (int from = 0; from < onlyB.size(); from += 200) {
            int to = Math.min(from + 200, onlyB.size());
            String in = "'" + String.join("','",
                    onlyB.subList(from, to).stream().map(s -> s.replace("'", "''")).toList()) + "'";
            // 只删没有被事实表引用的：被引用的删了会让 item_id 悬空
            deleted += execA("DELETE FROM " + DB + ".dim_item"
                    + " WHERE source_module='drug' AND item_code IN (" + in + ")"
                    + " AND NOT EXISTS (SELECT 1 FROM " + DB + ".fact_medication f"
                    + " WHERE f.item_id = " + DB + ".dim_item.id)");
        }
        long after = countA("source_module='drug'");
        System.out.println("A 院 drug 字典：清理前=" + before + " 清理后=" + after
                + " 实际删除=" + deleted);
        System.out.println("A 院 drug 剩余=" + countA("source_module='drug'"));
    }

    private static long countA(String where) {
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=900000"),
                DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB
                     + ".dim_item WHERE " + where)) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            System.out.println("  统计失败: " + m.substring(0, Math.min(80, m.length())));
            return -1;
        }
    }

    private static int execA(String sql) {
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=900000"),
                DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            return st.executeUpdate(sql);
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            System.out.println("  删除失败: " + m.substring(0, Math.min(100, m.length())));
            return 0;
        }
    }
}
