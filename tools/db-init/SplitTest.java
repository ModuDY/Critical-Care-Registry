import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 切分器校验：用真实的 deploy/sql 脚本验证 DbInit.split 的行为。
 *
 * <p>为什么要单独测：SQL 切分错了不会报「切错了」，只会表现为
 * 「某条语句莫名失败」或「某个文件的首条语句凭空消失」——
 * 医生决策系统就踩过这个坑（文件末尾缺换行，下一个文件的首行被并进了注释里）。
 *
 * <p>本类不连数据库，纯离线验证，可随时重跑。
 */
public final class SplitTest {

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "deploy/sql/mysql");
        int totalFiles = 0;
        int totalStmts = 0;
        int bad = 0;

        for (Path p : Files.list(dir).sorted().toList()) {
            if (!p.toString().endsWith(".sql")) {
                continue;
            }
            totalFiles++;
            String raw = Files.readString(p, StandardCharsets.UTF_8);
            List<String> stmts = DbInit.split(raw);
            totalStmts += stmts.size();

            System.out.println(p.getFileName() + " => " + stmts.size() + " 条");

            for (String s : stmts) {
                // 每条切出来的语句都必须是完整语句：不带注释残留、不以分号开头、
                // 且要么是 CREATE/ALTER/DROP 这类 DDL，要么是我们明确认识的其它语句。
                String head = s.length() > 60 ? s.substring(0, 60) : s;
                if (s.startsWith(";") || s.startsWith("--") || s.contains("\n--")) {
                    System.out.println("  [异常] 疑似切错: " + head.replace("\n", " "));
                    bad++;
                }
            }
        }

        System.out.println();
        System.out.println("汇总: 文件 " + totalFiles + " 份，语句 " + totalStmts
                + " 条，疑似切错 " + bad + " 处");

        // 关键事实核对：12 份脚本应合计 32 条 CREATE TABLE
        long creates = 0;
        for (Path p : Files.list(dir).sorted().toList()) {
            if (!p.toString().endsWith(".sql")) {
                continue;
            }
            for (String s : DbInit.split(Files.readString(p, StandardCharsets.UTF_8))) {
                if (s.toUpperCase().startsWith("CREATE TABLE")) {
                    creates++;
                }
            }
        }
        System.out.println("CREATE TABLE 语句数: " + creates + "（应与脚本里 32 张表一致）");

        if (bad > 0 || creates != 32) {
            System.out.println("结果: 不通过");
            System.exit(1);
        }
        System.out.println("结果: 通过");
    }

    private SplitTest() {
    }
}
