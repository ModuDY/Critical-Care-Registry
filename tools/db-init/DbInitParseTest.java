import java.lang.reflect.Method;
import java.util.*;

/**
 * DbInit 的解析逻辑自测（不连库）：确认从真实 SQL 里能正确取出 schema/表/索引/列。
 * 解析错了就会出现「查不到对象 → 判定不存在 → 重复建表 → 报已存在」，
 * 幂等形同虚设，故这里逐条断言。
 *
 * 用反射调私有方法：不为测试去放宽生产代码的可见性。
 */
public class DbInitParseTest {
    static int fail = 0, pass = 0;

    static Object call(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = DbInit.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    static String[] objName(String sql) throws Exception {
        return (String[]) call("extractObjectName", new Class<?>[]{String.class}, sql);
    }

    static void chk(String label, String[] got, String... want) {
        List<String> g = new ArrayList<String>(Arrays.asList(got));
        List<String> w = new ArrayList<String>(Arrays.asList(want));
        if (g.equals(w)) { pass++; System.out.println("  [OK] " + label); }
        else { fail++; System.out.println("  [NG] " + label + "  期望=" + w + " 实际=" + g); }
    }

    static void chkStr(String label, String got, String want) {
        if (want == null ? got == null : want.equals(got)) { pass++; System.out.println("  [OK] " + label); }
        else { fail++; System.out.println("  [NG] " + label + "  期望=" + want + " 实际=" + got); }
    }

    static void chkBool(String label, boolean got, boolean want) {
        if (got == want) { pass++; System.out.println("  [OK] " + label); }
        else { fail++; System.out.println("  [NG] " + label + "  期望=" + want + " 实际=" + got); }
    }

    static String s(Object o) { return (String) o; }

    public static void main(String[] a) throws Exception {
        System.out.println("== 1. CREATE TABLE 对象名解析（真实 SQL 取样）==");
        chk("mysql 全限定",
                objName("CREATE TABLE zing_ccr_db_prod.map_patient (\n id BIGINT)"),
                "zing_ccr_db_prod", "map_patient");
        chk("裸表名（无 schema）", objName("CREATE TABLE job_etl_task ("), "job_etl_task");
        chk("小写裸写（达梦约定）",
                objName("create table zing_ccr_db_prod.dim_bed (id int)"),
                "zing_ccr_db_prod", "dim_bed");
        chk("反引号写法",
                objName("CREATE TABLE `zing_ccr_db_prod`.`fact_vital` ("),
                "zing_ccr_db_prod", "fact_vital");
        chk("双引号写法",
                objName("CREATE TABLE \"zing_ccr_db_prod\".\"map_encounter\" ("),
                "zing_ccr_db_prod", "map_encounter");

        System.out.println("== 2. CREATE INDEX / UNIQUE INDEX ==");
        chk("普通索引",
                objName("CREATE INDEX idx_patient_hash ON zing_ccr_db_prod.map_patient(src_hash)"),
                "zing_ccr_db_prod", "idx_patient_hash");
        chk("唯一索引",
                objName("CREATE UNIQUE INDEX uq_bed ON zing_ccr_db_prod.dim_bed(bed_no)"),
                "zing_ccr_db_prod", "uq_bed");
        chk("无 schema 索引", objName("CREATE INDEX idx_x ON t1(c1)"), "idx_x");

        System.out.println("== 3. CREATE SCHEMA ==");
        chkStr("建库（占位符已替换后）",
                s(call("extractSchemaName", new Class<?>[]{String.class},
                        "CREATE SCHEMA zing_ccr_db_prod AUTHORIZATION app_user;")),
                "zing_ccr_db_prod");
        chkStr("带双引号",
                s(call("extractSchemaName", new Class<?>[]{String.class},
                        "CREATE SCHEMA \"zing_ccr_db_prod\"")),
                "zing_ccr_db_prod");
        chkStr("带 IF NOT EXISTS",
                s(call("extractSchemaName", new Class<?>[]{String.class},
                        "CREATE SCHEMA IF NOT EXISTS zing_ccr_db_prod")),
                "zing_ccr_db_prod");

        System.out.println("== 4. ALTER TABLE ADD（加列）==");
        chkBool("ADD 列 应判为加列",
                (Boolean) call("isAlterAddColumn", new Class<?>[]{String.class},
                        "ALTER TABLE zing_ccr_db_prod.map_patient ADD COLUMN src_hash VARCHAR(64)"),
                true);
        chk("取表名",
                (String[]) call("extractAlterTarget", new Class<?>[]{String.class},
                        "ALTER TABLE zing_ccr_db_prod.map_patient ADD COLUMN x INT"),
                "zing_ccr_db_prod", "map_patient");
        chkStr("取列名（ADD COLUMN）",
                s(call("extractAddedColumn", new Class<?>[]{String.class},
                        "ALTER TABLE t ADD COLUMN src_hash VARCHAR(64)")), "src_hash");
        chkStr("取列名（ADD 无 COLUMN）",
                s(call("extractAddedColumn", new Class<?>[]{String.class},
                        "ALTER TABLE t ADD sort_no INT")), "sort_no");
        chkStr("取列名（反引号）",
                s(call("extractAddedColumn", new Class<?>[]{String.class},
                        "ALTER TABLE t ADD `del_flag` CHAR(1)")), "del_flag");
        System.out.println("  -- 以下必须判为「非加列」，否则会被误当幂等加列而跳过约束 --");
        chkBool("ADD CONSTRAINT 不是加列",
                (Boolean) call("isAlterAddColumn", new Class<?>[]{String.class},
                        "ALTER TABLE t ADD CONSTRAINT uq_x UNIQUE (c)"), false);
        chkBool("ADD PRIMARY KEY 不是加列",
                (Boolean) call("isAlterAddColumn", new Class<?>[]{String.class},
                        "ALTER TABLE t ADD PRIMARY KEY (id)"), false);
        chkBool("ADD FOREIGN KEY 不是加列",
                (Boolean) call("isAlterAddColumn", new Class<?>[]{String.class},
                        "ALTER TABLE t ADD FOREIGN KEY (a) REFERENCES b(c)"), false);

        System.out.println("== 5. COMMENT ON（列注释）==");
        chk("列注释三段",
                (String[]) call("extractCommentTarget", new Class<?>[]{String.class},
                        "COMMENT ON COLUMN zing_ccr_db_prod.map_patient.src_hash IS '哈希'"),
                "zing_ccr_db_prod", "map_patient", "src_hash");
        chk("列注释两段（无 schema）",
                (String[]) call("extractCommentTarget", new Class<?>[]{String.class},
                        "COMMENT ON COLUMN map_patient.src_hash IS 'x'"),
                null, "map_patient", "src_hash");
        chk("表级注释不解析（直接执行）",
                (String[]) call("extractCommentTarget", new Class<?>[]{String.class},
                        "COMMENT ON TABLE zing_ccr_db_prod.map_patient IS 'x'"),
                null, null, null);

        System.out.println("== 6. 语句拆分（含注释/字符串内分号）==");
        @SuppressWarnings("unchecked")
        List<String> st = (List<String>) call("split", new Class<?>[]{String.class},
                "-- 注释里有分号; 不应切开\n"
                + "CREATE TABLE a.b (id INT, c VARCHAR(10) DEFAULT 'x;y');\n"
                + "CREATE INDEX i ON a.b(id);");
        chkBool("切成 2 条", st.size() == 2, true);
        chkBool("注释与字符串里的分号未切开",
                st.get(0).contains("id INT") && st.get(0).contains("'x;y'"), true);

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }
}
