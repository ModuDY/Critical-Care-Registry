import java.sql.*;

/**
 * 只读：连接探测器。逐个候选 URL 试连一次并打印结果。
 *
 * <p><b>为什么需要它：</b>{@code DmSofaProbe} 之类的勘查脚本一上来就做业务查询，
 * 连不上时报的是「通信异常」，看不出是端口、账号还是转发的问题。
 * 本类只做最小动作——连上、读元数据、数一下 schema 数量，
 * 把问题定位在「连接层」还是「数据层」。
 *
 * <p><b>每个 URL 只试一次，不循环重试。</b>多轮失败登录可能触发账号锁定，
 * 而锁定后连正确口令也进不去，排查成本远高于多写一个探测类。
 *
 * <p>用法：{@code java ... MyConnTest <url1> [url2] ...}
 * 口令从 DmEnv 读（local.properties 或环境变量），不写在命令行里。
 *
 * <p><b>2026-10-31 实测记录（排查 34567 转发问题）：</b>
 * <pre>
 *   23306（MariaDB，转发正常）: 建连 189-243ms，读 64 字节握手包
 *   34567（应为达梦，转发断）  : 建连 214-320ms，读 0 字节即关闭
 * </pre>
 * 「能建立 TCP 连接但读到 0 字节」是转发后端不可达的典型特征——
 * 转发程序接受了连接，却连不上目标端口，于是直接关掉。
 * 这与「端口被封」（连不上）和「口令错误」（能握手但认证失败）都可区分。
 */
public class MyConnTest {

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        String user = DmEnv.dmUser();
        String pwd = DmEnv.dmPwd();

        if (args.length == 0) {
            System.out.println("用法: java ... MyConnTest <jdbc:dm://host:port> [...]");
            return;
        }

        for (String url : args) {
            System.out.println("=== " + url + " ===");
            try (Connection c = DriverManager.getConnection(url, user, pwd)) {
                DatabaseMetaData md = c.getMetaData();
                System.out.println("  OK  product=" + md.getDatabaseProductName()
                        + " version=" + md.getDatabaseProductVersion());
                System.out.println("  readOnly=" + c.isReadOnly()
                        + "  user=" + md.getUserName());

                // 确认能读到 schema，避免「连上了但没权限」
                int n = 0;
                try (ResultSet rs = md.getSchemas()) {
                    while (rs.next()) {
                        n++;
                    }
                }
                System.out.println("  schemas=" + n);
            } catch (Exception e) {
                System.out.println("  FAIL " + e.getClass().getSimpleName()
                        + ": " + one(e.getMessage()));
                Throwable cause = e.getCause();
                if (cause != null) {
                    System.out.println("  root: " + cause.getClass().getSimpleName()
                            + " -> " + one(cause.getMessage()));
                }
            }
            System.out.println();
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
