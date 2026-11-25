/**
 * DbInit.pkcheck 的判据自测（不连库）。
 *
 * <p><b>【为什么这条判断必须双向验】</b>
 * {@code pkHasLoadBatch} 是这个模式唯一的判断，判错的后果是两个方向都很严重：
 * <ul>
 *   <li>把「含 load_batch」判成「已迁移」→ 装出一个会在跨批次静默产生重复的库。
 *       这类重复不报错，只是统计时同一行被算两遍（A 院 fact_score 实测 98%）。</li>
 *   <li>把「已迁移」判成「含 load_batch」→ 明明干净的库被拦下，装不了机。
 *       而这正是 v1.4.1 之前在反方向上踩过的坑（误拦比漏放更招人烦）。</li>
 * </ul>
 * 所以下面两个方向都要有正例，不能只测「能检出」。
 *
 * <p>用反射调静态方法：不为测试去放宽生产代码的可见性（与 DbInitParseTest 同一约定）。
 *
 * <p>运行：
 * <pre>
 *   javac -encoding UTF-8 -d /tmp/dbic tools/db-init/DbInit.java tools/db-init/DbInitPkCheckTest.java
 *   java -cp /tmp/dbic DbInitPkCheckTest
 * </pre>
 */
public class DbInitPkCheckTest {
    static int fail = 0, pass = 0;

    static boolean call(String columns) throws Exception {
        java.lang.reflect.Method m =
                DbInit.class.getDeclaredMethod("pkHasLoadBatch", String.class);
        m.setAccessible(true);
        return (Boolean) m.invoke(null, columns);
    }

    static void chk(String label, boolean got, boolean want) {
        if (got == want) {
            pass++;
            System.out.println("  [OK] " + label);
        } else {
            fail++;
            System.out.println("  [NG] " + label + "  期望=" + want + " 实际=" + got);
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("DbInit.pkcheck 判据（含 load_batch？）");

        // ---------- 方向一：应判「是」，即 020 未迁移 ----------
        chk("达梦大写：LOAD_BATCH 在末列（B 院真实形态）",
                call("STAY_ID,ITEM_ID,ITEM_TIME,SRC_RECORD_ID,LOAD_BATCH"), true);
        chk("MySQL 小写",
                call("stay_id,item_id,item_time,src_record_id,load_batch"), true);
        chk("大小写混杂", call("stay_id,LOAD_BATCH"), true);
        chk("单列主键就是 load_batch（退化情形）", call("load_batch"), true);
        chk("7 表里最典型的 fact_medication 旧口径",
                call("stay_id,execute_time,src_record_id,load_batch"), true);

        // ---------- 方向二：应判「否」，即 020 已迁移 ----------
        // 这半边是本测试的重点：只测「能检出」的话，一个永远返回 true 的实现也能全绿。
        chk("达梦大写：已迁移的 fact_input",
                call("STAY_ID,ITEM_ID,ITEM_TIME,SRC_RECORD_ID"), false);
        chk("MySQL：已迁移的 fact_observation",
                call("stay_id,item_id,item_time,source_type,src_record_id"), false);
        chk("已迁移的 fact_score", call("stay_id,score_code,score_time,src_record_id"), false);
        chk("表不存在/无主键 → null 不判违规", call(null), false);
        chk("空串不判违规", call(""), false);

        // ---------- 边界：列名里含子串但不是 load_batch ----------
        // contains 的子串匹配是这里唯一可能的误判来源。项目里没有这种列，
        // 但若将来有人给主键加一列 load_batch_no（批号序号），
        // 它同样意味着「批号进了主键」，判成「是」反而是对的 ——
        // 所以这里断言「是」，把语义固定在「主键里有没有批号概念」上。
        chk("load_batch_no 也算批号进主键（保守判是）",
                call("stay_id,load_batch_no"), true);

        // ---------- 反向：不能因为别的列名相似就误判 ----------
        chk("src_record_id 不含 load_batch 语义", call("stay_id,src_record_id"), false);
        chk("batch_time 不是 load_batch", call("stay_id,batch_time"), false);

        System.out.println();
        System.out.println("通过 " + pass + " / 失败 " + fail);
        if (fail > 0) {
            System.out.println("判定有误 —— pkcheck 会拦错或放错，不可发版。");
            System.exit(1);
        }
    }
}
