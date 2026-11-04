/**
 * 自测：唯一键冲突的放行范围。
 *
 * 【这道测试守的是什么】
 * 为了让 013 的种子 INSERT 可重跑，DbInit 把「INSERT 撞唯一键」当作「数据已存在」跳过。
 * 这个放行有真实风险：放宽一点，就会把建表失败、非空违反、外键违反一起吞掉，
 * 于是回到「看起来成功、实际只建了一半」的老问题 —— 那正是早期版本刻意拒绝幂等的理由。
 * 所以必须钉住两条边界：
 *   1) 该放行的（重复键）要放行，否则现场又卡在唯一键冲突上
 *   2) 不该放行的（语法错、权限、非空、外键、连接断）一律不能放行
 */
import java.lang.reflect.Method;
import java.sql.SQLException;

public final class DbUniqTolerantTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        Method isInsert = Class.forName("DbInit").getDeclaredMethod("isInsert", String.class);
        Method isUniq = Class.forName("DbInit").getDeclaredMethod("isUniqueViolation", SQLException.class);
        isInsert.setAccessible(true);
        isUniq.setAccessible(true);

        System.out.println("== 1. isInsert 只认 INSERT ==");
        chk("INSERT 被识别", call(isInsert, "INSERT INTO t (a) VALUES (1)"));
        chk("小写 insert 被识别", call(isInsert, "insert into t (a) values (1)"));
        chk("带前置空白被识别", call(isInsert, "  \n INSERT INTO t SELECT ..."));
        chk("INSERT ... SELECT 被识别",
                call(isInsert, "INSERT INTO t (a) SELECT 'x' FROM DUAL WHERE NOT EXISTS (...)"));
        chk("CREATE TABLE 不被识别", !call(isInsert, "CREATE TABLE t (a INT)"));
        chk("UPDATE 不被识别", !call(isInsert, "UPDATE t SET a=1"));
        chk("ALTER 不被识别", !call(isInsert, "ALTER TABLE t ADD b INT"));
        chk("DELETE 不被识别", !call(isInsert, "DELETE FROM t"));

        System.out.println("== 2. 该放行的：唯一键冲突 ==");
        // 达梦实测原文（现场日志一字不差）
        chk("DM 违反唯一性约束", uniq(isUniq, "23xxx",
                "违反表[job_sys_user]唯一性约束条件[uq_job_sys_user_username]"));
        chk("DM 唯一约束（另一种说法）", uniq(isUniq, "23xxx", "违反[唯一约束]"));
        chk("MySQL Duplicate entry", uniq(isUniq, "23000",
                "Duplicate entry 'admin' for key 'uq_job_sys_user_username'"));
        chk("MySQL 1062 文案", uniq(isUniq, "23000", "Duplicate entry 'x' for key 'PRIMARY'"));
        chk("MariaDB duplicate key", uniq(isUniq, "23000", "duplicate key value violates"));

        System.out.println("== 3. 不该放行的：必须记为失败 ==");
        chk("语法错误（DM -2007）", !uniq(isUniq, "42000", "无效的数据类型"));
        chk("对象已存在（DM 建表）", !uniq(isUniq, "42000",
                "对象[FACT_OBS]已存在"));  // 与唯一键无关，必须不走跳过路径
        chk("非空违反", !uniq(isUniq, "23000", "违反表[t]非空约束条件[col]"));
        chk("外键违反", !uniq(isUniq, "23000",
                "违反表[t]外键约束条件[fk_x]"));
        chk("权限不足", !uniq(isUniq, "42501", "权限不足"));
        chk("连接断开", !uniq(isUniq, "08000", "Connection reset"));
        chk("空消息 + 可疑 state", !uniq(isUniq, null, ""));
        chk("表不存在", !uniq(isUniq, "42000", "表或视图不存在"));

        // 关键组合：唯一键冲突消息 + 但语句不是 INSERT → 不放行
        // 这模拟「建表时因重名索引报唯一约束」之类，不能当数据跳过
        System.out.println("== 4. 两条边界同时成立才放行 ==");
        boolean ins = call(isInsert, "CREATE TABLE t (a INT)");
        boolean dup = uniq(isUniq, "23000", "Duplicate entry 'x' for key 'y'");
        chk("CREATE + 重复键消息 → 不放行（语句类型不符）", !(ins && dup));

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) {
            System.exit(1);
        }
    }

    private static boolean call(Method m, String s) throws Exception {
        return (Boolean) m.invoke(null, s);
    }

    private static boolean uniq(Method m, String state, String msg) throws Exception {
        return (Boolean) m.invoke(null, new SQLException(msg, state));
    }

    private static void chk(String label, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("  [OK] " + label);
        } else {
            fail++;
            System.out.println("  [NG] " + label);
        }
    }
}
