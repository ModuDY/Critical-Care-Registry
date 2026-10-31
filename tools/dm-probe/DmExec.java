import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 在达梦实例上执行单条 SQL。仅用于验证阶段的建/删表。
 *
 * <p><b>为什么需要它：</b>{@code RunDdlScripts} 只吃 {@code deploy/sql} 下的脚本文件，
 * 而验证新 DDL 时经常要「先删掉刚建的表再重建」。
 * 若为每次删除临时往 {@code deploy/} 里写一个 drop 脚本，这些文件会混进交付目录，
 * 而删表脚本一旦被误当成交付物执行，后果不可逆。
 *
 * <p>只接受单条语句，且打印执行耗时与结果，不做任何批量拼装。
 */
public class DmExec {

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args[0] == null || args[0].isBlank()) {
            System.out.println("用法: DmExec \"<单条 SQL>\"");
            return;
        }
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(new File("dm-exec.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            long t0 = System.currentTimeMillis();
            st.execute(args[0]);
            long ms = System.currentTimeMillis() - t0;
            out.println("OK (" + ms + "ms) :: " + args[0]);
        }
        System.out.println("done");
    }
}
