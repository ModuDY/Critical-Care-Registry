import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：核实「医生视角该有、但页面上查不到」的三件事到底缺在哪一层。
 *
 * <p>三个问题分别对应三种不同的缺口，混在一起会得出错误结论：
 * <ol>
 *   <li>住院号查不到 → 标识映射表里有原始号，但检索条件没接上（接线问题）；</li>
 *   <li>出 ICU 时间不显示 → 后端返回了，前端没画这一列（展示问题）；</li>
 *   <li>药名查不出来 → 要看事实表到底有没有数据（装载问题）还是只缺入口（查询问题）。</li>
 * </ol>
 */
public class DataGapCheck {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(120);

            say("=== 1. 标识映射：医生手上的号是否可反查");
            count(st, "map_patient", "  患者注册号映射行数");
            count(st, "map_encounter", "  住院号映射行数");
            // 原始号是否真的明文留在库里——这决定了「输入住院号能否命中」
            sample(st, "SELECT src_patient_key, src_hash FROM " + DB + ".map_patient LIMIT 3",
                    "  map_patient 样本（原始号 / 哈希）");
            sample(st, "SELECT patient_id, in_hospital_serial_no FROM " + DB + ".map_encounter"
                    + " LIMIT 3", "  map_encounter 样本（患者 / 住院号）");

            say("\n=== 2. 队列停留：出科时间与诊断的可用性");
            count(st, "dim_stay", "  停留总数");
            nonNull(st, "dim_stay", "out_depart_time", "  有出科时间的停留");
            // 诊断没有任何表，这里只确认「确实没有」而不是「我没找到」
            existsTable(st, "fact_diagnosis");
            existsTable(st, "dim_diagnosis");
            existsTable(st, "stg_diagnosis");

            say("\n=== 3. 执行医嘱与药名：同步了多少、能查到多少");
            count(st, "stg_advice_execute", "  执行医嘱(STG)");
            count(st, "stg_advice_execute_drug", "  执行医嘱用药(STG)");
            count(st, "fact_medication", "  用药事实(FACT)");
            if (tableExists(st, "fact_medication")) {
                nonNull(st, "fact_medication", "drug_name", "  药名非空的用药记录");
                nonNull(st, "fact_medication", "drug_code", "  药品编码非空");
                sample(st, "SELECT drug_name, drug_code, COUNT(*) n FROM " + DB
                        + ".fact_medication WHERE del_flag='0' AND drug_name IS NOT NULL"
                        + " GROUP BY drug_name, drug_code ORDER BY n DESC LIMIT 5",
                        "  药名 TOP5（按记录数）");
                sample(st, "SELECT COUNT(DISTINCT drug_name) FROM " + DB
                        + ".fact_medication WHERE del_flag='0'", "  不同药名数");
            }

            // 药品字典走 dim_item 的 source_module='drug'，变量字典页读的就是这张表。
            // 这一查定生死：drug 模块为空，页面上就永远搜不到药名，
            // 而 fact_medication.drug_name 有一万条也没用——没人会去扫事实表找药。
            say("\n=== 4. 药品是否进了字典（dim_item.source_module='drug'）");
            sample(st, "SELECT source_module, COUNT(*) n FROM " + DB + ".dim_item"
                    + " WHERE del_flag='0' GROUP BY source_module ORDER BY n DESC",
                    "  各模块条目数");
            if (tableExists(st, "fact_medication")) {
                nonNull(st, "fact_medication", "item_id", "  用药记录的 item_id 非空（能挂上字典）");
            }
        }
    }

    private static void count(Statement st, String table, String label) {
        try (ResultSet rs = st.executeQuery(
                "SELECT COUNT(*) FROM " + DB + "." + table + " WHERE del_flag='0'")) {
            rs.next();
            say(String.format("%-34s %,d", label, rs.getLong(1)));
        } catch (Exception e) {
            say(String.format("%-34s 读不到（表可能不存在）", label));
        }
    }

    private static void nonNull(Statement st, String table, String col, String label) {
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table
                + " WHERE del_flag='0' AND " + col + " IS NOT NULL")) {
            rs.next();
            say(String.format("%-34s %,d", label, rs.getLong(1)));
        } catch (Exception e) {
            say(String.format("%-34s 读不到", label));
        }
    }

    private static void existsTable(Statement st, String table) {
        say(String.format("%-34s %s", "  诊断表 " + table,
                tableExists(st, table) ? "存在" : "不存在"));
    }

    private static boolean tableExists(Statement st, String table) {
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema='" + DB + "' AND table_name='" + table + "'")) {
            rs.next();
            return rs.getInt(1) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void sample(Statement st, String sql, String label) {
        say(label);
        try (ResultSet rs = st.executeQuery(sql)) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("    ");
                for (int i = 1; i <= cols; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 46) {
                        v = v.substring(0, 46) + "…";
                    }
                    sb.append(v).append("  ");
                }
                say(sb.toString());
            }
        } catch (Exception e) {
            say("    查询失败：" + e.getMessage());
        }
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}
