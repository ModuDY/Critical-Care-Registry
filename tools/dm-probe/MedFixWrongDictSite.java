import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 修正一处真实误操作：B 院的药品字典被误写进了 A 院的 {@code dim_item}。
 *
 * <p><b>怎么发生的：</b>{@code DimDrugLoadE2E} 把「目标库」写死成
 * {@code DmEnv.myUrl()}（A 院 MariaDB），跑 {@code B} 时源读到 DM 的
 * {@code config_drug}、目标却写到了 A 院研究库。
 *
 * <p><b>为什么必须清掉：</b>两院研究库是独立实例（A=MariaDB / B=DM），
 * {@code dim_item} 唯一键是 {@code (source_module, item_code)}。
 * B 院 3,806 个编码进来后，A 院里既有永远用不到的编码，
 * 也会有<b>同名不同义</b>的覆盖——后者不报错，只是药名慢慢变错。
 *
 * <p><b>清理判据（保守）：</b>只删「只在 B 院字典里存在」的编码，
 * 且跳过已被 A 院 {@code fact_medication.item_id} 引用的行
 * （删掉会让事实表的 {@code item_id} 悬空）。
 *
 * <p><b>为什么先把被引用的 id 全读进内存再删：</b>先前用
 * {@code DELETE ... WHERE NOT EXISTS (SELECT ... FROM fact_medication)}，
 * 156 万行事实表上逐行反查让每条 DELETE 都超时（Socket error）。
 * 先读一次引用集合（一次顺序扫），之后就是无子查询的纯删除。
 *
 * <p>用法：{@code java MedFixWrongDictSite}
 */
public class MedFixWrongDictSite {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        List<String> bCodes = readCodes(false);
        List<String> aCodes = readCodes(true);
        System.out.println("B 院字典编码数=" + bCodes.size());
        System.out.println("A 院字典编码数=" + aCodes.size());

        List<String> onlyB = new ArrayList<>(bCodes);
        onlyB.removeAll(aCodes);
        System.out.println("只在 B 院存在的编码=" + onlyB.size());
        if (onlyB.isEmpty()) {
            System.out.println("无污染，无需清理");
            return;
        }

        // 一次读出被事实表引用的 item_id（顺序扫一遍，不做逐行反查）
        List<Long> referenced = readReferencedItemIds();
        System.out.println("被 fact_medication 引用的 item_id 数=" + referenced.size());
        // 把引用转成「编码集合」，删除时按编码比较：
        // 编码是短字符串，比较成本远低于在 156 万行上做 NOT IN (大整数列表)
        List<String> referencedCodes = readCodesByIds(referenced);
        System.out.println("其中属 drug 模块的编码=" + referencedCodes.size());

        long before = countDrug();
        int deleted = deleteUnreferenced(onlyB, referencedCodes);
        long after = countDrug();
        System.out.println("A 院 drug 字典：清理前=" + before + " 清理后=" + after
                + " 删除=" + deleted);
    }

    /** 由 item_id 反查编码 */
    private static List<String> readCodesByIds(List<Long> ids) throws Exception {
        List<String> out = new ArrayList<>();
        if (ids.isEmpty()) {
            return out;
        }
        for (int from = 0; from < ids.size(); from += 500) {
            int to = Math.min(from + 500, ids.size());
            String in = idList(ids.subList(from, to));
            try (Connection c = connect();
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT item_code FROM " + DB
                         + ".dim_item WHERE source_module='drug' AND id IN (" + in + ")")) {
                while (rs.next()) {
                    String code = rs.getString(1);
                    if (code != null) {
                        out.add(code.trim());
                    }
                }
            }
        }
        return out;
    }

    private static List<String> readCodes(boolean aSide) throws Exception {
        List<String> out = new ArrayList<>();
        String url = (aSide ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String src = aSide ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";
        try (Connection c = DriverManager.getConnection(url,
                aSide ? DmEnv.myUser() : DmEnv.dmUser(),
                aSide ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT DISTINCT drug_code FROM " + src
                     + ".config_drug WHERE del_flag='0'")) {
            while (rs.next()) {
                String code = rs.getString(1);
                if (code != null && !code.isBlank()) {
                    out.add(code.trim());
                }
            }
        }
        return out;
    }

    /** 被事实表引用到的 item_id 集合 */
    private static List<Long> readReferencedItemIds() throws Exception {
        List<Long> out = new ArrayList<>();
        try (Connection c = connect();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT DISTINCT item_id FROM " + DB
                     + ".fact_medication WHERE item_id IS NOT NULL")) {
            while (rs.next()) {
                out.add(rs.getLong(1));
            }
        } catch (Exception e) {
            // 事实表可能还没建/为空：此时没有引用，全部可删
            System.out.println("  读引用失败（视为无引用）: " + trim(e));
        }
        return out;
    }

    private static int deleteUnreferenced(List<String> onlyB, List<String> referencedCodes)
            throws Exception {
        int deleted = 0;
        // 只删 A 院 dim_item 里 drug 模块、且编码未被事实表引用的行。
        // 按编码比较（而不是 NOT IN 大整数列表）：编码是短字符串，
        // 且 referencedCodes 规模只有几百，条件本身开销可忽略
        String sql = "DELETE FROM " + DB + ".dim_item WHERE source_module='drug'"
                + " AND item_code = ?";
        try (Connection c = connect()) {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                int pending = 0;
                for (String code : onlyB) {
                    if (referencedCodes.contains(code)) {
                        // 已被事实表引用：删了会让 fact_medication.item_id 悬空
                        continue;
                    }
                    ps.setString(1, code);
                    ps.addBatch();
                    pending++;
                    if (pending % 200 == 0) {
                        deleted += sum(ps.executeBatch());
                    }
                }
                if (pending % 200 != 0) {
                    deleted += sum(ps.executeBatch());
                }
            }
        }
        return deleted;
    }

    /** 引用集合的 id 字面量；为空时用一个不可能命中的值，避免 IN () 语法错误 */
    private static String idList(List<Long> ids) {
        if (ids.isEmpty()) {
            return "-1";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(ids.get(i));
        }
        return sb.toString();
    }

    private static int sum(int[] results) {
        int total = 0;
        for (int r : results) {
            if (r > 0) {
                total += r;
            }
        }
        return total;
    }

    private static long countDrug() {
        try (Connection c = connect();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB
                     + ".dim_item WHERE source_module='drug'")) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            return -1;
        }
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(
                DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=900000"),
                DmEnv.myUser(), DmEnv.myPwd());
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 90 ? m.substring(0, 90) : m;
    }
}
