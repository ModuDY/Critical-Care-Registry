/**
 * 自测：种子数据 INSERT 必须幂等。
 *
 * 【为什么单独测这一个】
 * 建表/建索引的幂等由 DbInit 保证（查元数据再执行），但 INSERT 走的是原样执行路径，
 * 工具不替它猜「这条该不该跳过」。于是 013_sys_user.sql 里那条种子 INSERT
 * 成了全套脚本里唯一的非幂等点：表已存在且 admin 已存在时重跑，
 * 必然撞 uq_job_sys_user_username，整轮建库以 rc=1 失败。
 * 现场表现很有欺骗性 —— 219 条语句里 218 条都「已存在，跳过」，
 * 只剩这一条报唯一键冲突，很难相信是种子数据造成的。
 *
 * 本测试不连数据库，只验证脚本层面的两个事实：
 *   1) 两个方言版本都写成了 INSERT ... SELECT ... WHERE NOT EXISTS（不裸 INSERT）
 *   2) 该语句能被 DbInit.split 正确切成完整一条（注释含括号/分号不会切歪）
 */
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

public final class DbSeedIdempotentTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        String root = args.length > 0 ? args[0] : ".";
        String[] dialects = {"mysql", "dm"};

        for (String d : dialects) {
            String p = root + "/deploy/sql/" + d + "/013_sys_user.sql";
            System.out.println("== " + d + " ==");
            String sql = new String(Files.readAllBytes(Paths.get(p)), StandardCharsets.UTF_8);

            // 1) 不得出现裸 INSERT ... VALUES（会被重复执行）
            //    判据：INSERT 之后紧跟 VALUES 即视为裸插入。
            boolean bareInsert = sql.matches("(?is).*INSERT\\s+INTO[^;]*\\bVALUES\\s*\\(.*");
            chk("不含裸 INSERT ... VALUES（重跑会撞唯一键）", !bareInsert);

            // 2) 必须带 WHERE NOT EXISTS 守卫
            chk("含 WHERE NOT EXISTS 守卫", sql.contains("WHERE NOT EXISTS"));

            // 3) 守卫条件绑在 username 上（唯一键列），而不是 id 之类的自增列
            chk("守卫绑在 username 上",
                    sql.matches("(?is).*WHERE\\s+NOT\\s+EXISTS\\s*\\(.*username.*admin.*\\).*"));

            // 4) 切分后，含 INSERT 的那条语句必须是完整的一条（以 ; 结尾的原文被切出来）
            List<String> stmts = split(sql);
            String ins = null;
            for (String s : stmts) {
                if (s.trim().toUpperCase().startsWith("INSERT")) {
                    ins = s;
                }
            }
            chk("切出了一条 INSERT", ins != null);
            if (ins != null) {
                // 关键：WHERE NOT EXISTS 的括号与子查询必须都在同一条里
                chk("切分未把 WHERE NOT EXISTS 截断", ins.toUpperCase().contains("WHERE NOT EXISTS"));
                chk("切分未把子查询截断", ins.contains("username"));
                chk("未混入后续语句", !ins.toUpperCase().contains("COMMENT ON"));
                System.out.println("    切分结果: " + ins.replaceAll("\\s+", " ").trim());
            }

            // 5) 注释里的中文与标点不得影响切分。
            //    两版注释条数不同（dm 有 5 条 COMMENT ON，mysql 只有 4 条 + 建表内联注释），
            //    故只断言「至少含建表 1 条 + 插入 1 条」，不写死总数 ——
            //    写死总数会在两方言注释差异上产生假失败。
            int create = 0;
            int insert = 0;
            for (String s : stmts) {
                String u = s.trim().toUpperCase();
                if (u.startsWith("CREATE TABLE")) {
                    create++;
                }
                if (u.startsWith("INSERT")) {
                    insert++;
                }
            }
            chk("恰好 1 条建表语句", create == 1);
            chk("恰好 1 条插入语句", insert == 1);
            // 注释没被当成语句：任何一条都不该以 -- 开头（切分应剥离纯注释段）
            boolean commentAsStmt = false;
            for (String s : stmts) {
                if (s.trim().startsWith("--")) {
                    commentAsStmt = true;
                }
            }
            chk("注释未被当成可执行语句", !commentAsStmt);
        }

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) {
            System.exit(1);
        }
    }

    /** 反射调用 DbInit 的包私有 split，避免为测试放宽生产代码可见性。 */
    private static List<String> split(String sql) throws Exception {
        Method m = Class.forName("DbInit").getDeclaredMethod("split", String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> r = (List<String>) m.invoke(null, sql);
        return r;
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
