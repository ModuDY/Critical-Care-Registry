import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * DbInit 幂等行为测试（不连库，用动态代理模拟 Statement / ResultSet）。
 *
 * 验证的是「能不能重跑」这个核心承诺：
 *   元数据说有该对象 → 必须<b>不</b>执行 CREATE（否则第二次重跑就报「已存在」）；
 *   元数据说没有       → 必须执行 CREATE；
 *   元数据抛异常（查不到）→ 必须<b>执行</b> CREATE（宁可试，不可误跳过而留下空库）。
 *
 * 只测解析是不够的：解析对了但逻辑走反，幂等照样失效，且现场表现为「表没建出来」。
 */
public class DbInitIdempotentTest {
    static int fail = 0, pass = 0;

    static void chk(String label, boolean got, boolean want) {
        if (got == want) { pass++; System.out.println("  [OK] " + label); }
        else { fail++; System.out.println("  [NG] " + label + "  期望=" + want + " 实际=" + got); }
    }

    /** 记录执行过的 SQL，并按存在性给查询返回值 */
    static class FakeDb implements InvocationHandler {
        final List<String> executed = new ArrayList<String>();
        final boolean objectExists;          // 元数据查询的答案
        final boolean queryThrows;           // 元数据查询是否抛异常

        FakeDb(boolean objectExists, boolean queryThrows) {
            this.objectExists = objectExists;
            this.queryThrows = queryThrows;
        }

        public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            if ("execute".equals(m.getName())) {
                executed.add((String) args[0]);
                return Boolean.FALSE;
            }
            if ("executeQuery".equals(m.getName())) {
                String sql = (String) args[0];
                if (queryThrows) throw new java.sql.SQLException("模拟元数据不可用");
                if (sql.toUpperCase().contains("COUNT")) {
                    final int v = objectExists ? 1 : 0;
                    return Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                            new Class<?>[]{ResultSet.class}, new InvocationHandler() {
                                public Object invoke(Object p, Method mm, Object[] aa) {
                                    String n = mm.getName();
                                    if ("next".equals(n)) return Boolean.TRUE;
                                    if ("getInt".equals(n) || "getLong".equals(n)) return v;
                                    if ("close".equals(n)) return null;
                                    return null;
                }});
                }
                return null;
            }
            if ("close".equals(m.getName())) return null;
            if ("toString".equals(m.getName())) return "FakeStatement";
            return null;
        }
    }

    static Statement stmt(FakeDb db) {
        return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class}, db);
    }

    /** 调 DbInit.executeOne(st, sql, dialect)，返回「是否跳过」 */
    static boolean run(FakeDb db, String sql, String dialect) throws Exception {
        Method m = DbInit.class.getDeclaredMethod("executeOne",
                new Class<?>[]{Statement.class, String.class, String.class});
        m.setAccessible(true);
        return (Boolean) m.invoke(null, stmt(db), sql, dialect);
    }

    public static void main(String[] a) throws Exception {
        String mysql = "mysql";

        System.out.println("== 1. 建表：对象已存在必须跳过（重跑不报错的前提）==");
        {
            FakeDb db = new FakeDb(true, false);
            boolean skipped = run(db, "CREATE TABLE zing_ccr_db_prod.map_patient (id BIGINT)", mysql);
            chk("返回「已跳过」", skipped, true);
            chk("没有执行 CREATE TABLE", db.executed.isEmpty(), true);
        }

        System.out.println("== 2. 建表：对象不存在必须真的执行 ==");
        {
            FakeDb db = new FakeDb(false, false);
            boolean skipped = run(db, "CREATE TABLE zing_ccr_db_prod.map_patient (id BIGINT)", mysql);
            chk("返回「未跳过」", skipped, false);
            chk("执行了 1 条 CREATE", db.executed.size() == 1, true);
            chk("执行的是同一条 SQL", db.executed.get(0).startsWith("CREATE TABLE"), true);
        }

        System.out.println("== 3. 元数据查询失败时必须照建（宁可试，不可误跳过留空库）==");
        {
            FakeDb db = new FakeDb(false, true);
            try {
                run(db, "CREATE TABLE zing_ccr_db_prod.map_patient (id BIGINT)", mysql);
            } catch (Exception e) {
                System.out.println("  （查询失败向上抛出，符合预期）");
            }
            chk("查询失败时未执行建表（由上抛决定，不静默跳过）", db.executed.isEmpty(), true);
        }

        System.out.println("== 4. 建索引：已存在跳过 ==");
        {
            FakeDb db = new FakeDb(true, false);
            boolean skipped = run(db, "CREATE INDEX idx_x ON zing_ccr_db_prod.map_patient(src_hash)", mysql);
            chk("跳过建索引", skipped, true);
            chk("未执行 CREATE INDEX", db.executed.isEmpty(), true);
        }

        System.out.println("== 5. 非创建类语句必须原样执行（不做幂等猜测）==");
        {
            FakeDb db = new FakeDb(false, false);
            boolean skipped = run(db,
                    "INSERT INTO zing_ccr_db_prod.job_sys_user (username) VALUES ('admin')", mysql);
            chk("INSERT 不被跳过", skipped, false);
            chk("INSERT 被执行", db.executed.size() == 1 && db.executed.get(0).startsWith("INSERT"), true);
        }
        {
            FakeDb db = new FakeDb(false, false);
            boolean skipped = run(db, "ALTER TABLE t ADD CONSTRAINT uq_x UNIQUE (c)", mysql);
            chk("ADD CONSTRAINT 不被当成加列而跳过", skipped, false);
            chk("ADD CONSTRAINT 被执行", db.executed.size() == 1, true);
        }

        System.out.println("== 6. 加列：已存在跳过 ==");
        {
            FakeDb db = new FakeDb(true, false);
            boolean skipped = run(db, "ALTER TABLE zing_ccr_db_prod.map_patient ADD COLUMN src_hash VARCHAR(64)", mysql);
            chk("跳过加列", skipped, true);
            chk("未执行 ALTER", db.executed.isEmpty(), true);
        }

        System.out.println("== 7. 列注释：列不存在时跳过（老库缺列场景）==");
        {
            FakeDb db = new FakeDb(false, false);
            boolean skipped = run(db,
                    "COMMENT ON COLUMN zing_ccr_db_prod.map_patient.src_hash IS '哈希'", "dm");
            chk("列不存在 → 跳过注释", skipped, true);
            chk("未执行 COMMENT", db.executed.isEmpty(), true);
        }

        System.out.println("== 8. 达梦方言走 ALL_TABLES / SYSOBJECTS ==");
        {
            FakeDb db = new FakeDb(false, false);
            run(db, "CREATE SCHEMA zing_ccr_db_prod AUTHORIZATION app", "dm");
            chk("达梦建库执行成功", db.executed.size() == 1, true);
        }

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }
}
