import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.logging.Logger;

/**
 * 探针用的极简 DataSource：每次 getConnection 都新开一条连接。
 *
 * <p><b>为什么不用 Hikari：</b>探针是一次性脚本，连接池只会多一层状态
 * （以及关闭时的等待），换不来任何东西。而 {@link CoreDimLoader} 只需要
 * 「能拿到连接」这一个能力，接口用 {@link DataSource} 就够了。
 *
 * <p>这里刻意<b>不申请只读</b>：目标库本来就是可写的，且驱动对 MariaDB 的
 * setReadOnly 不下发到服务器（见 SourceReadOnlyGuard 的实测）。
 * 探针要写 dim_*，申请只读反而会自相矛盾。
 */
public class SingleConnDataSource implements DataSource {

    private final String url;
    private final String user;
    private final String pwd;

    public SingleConnDataSource(String url, String user, String pwd) {
        this.url = url;
        this.user = user;
        this.pwd = pwd;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return DriverManager.getConnection(url, user, pwd);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return DriverManager.getConnection(url, username, password);
    }

    @Override
    public PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
    }

    @Override
    public void setLoginTimeout(int seconds) {
    }

    @Override
    public int getLoginTimeout() {
        return 0;
    }

    @Override
    public Logger getParentLogger() {
        return Logger.getGlobal();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        throw new SQLException("不支持 unwrap");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return false;
    }

    /** 探针要关表时用，不是 DataSource 接口的一部分 */
    static void closeQuietly(AutoCloseable c) {
        try {
            if (c != null) {
                c.close();
            }
        } catch (Exception ignored) {
            // 探针收尾，失败无影响
        }
    }

    static Statement statement(Connection c) throws SQLException {
        return c.createStatement();
    }
}
