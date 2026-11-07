package com.ccr.web.stats.pack;

import com.ccr.web.QueryDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * 包内 {@code compiled.db_engine} 的取值：<b>只到「族 + 大版本」</b>。
 *
 * <p>这一节存在的理由，是「同一份 filter 在两种库上编译出的 SQL 不同」：
 * {@code losDaysExpr} 用 {@code TIMESTAMPDIFF(HOUR,…)} 还是 {@code DATEDIFF(HOUR,…)}、
 * {@code nextDay} 用 {@code DATE_ADD} 还是 {@code DATEADD}——
 * 换院复现的人拿到两份数字略有差异的包，若不知道对方用的是哪个族，
 * <b>无法解释「条件相同而数字略差」</b>，只能怀疑自己复现错了。
 *
 * <p><b>为什么不写死字符串：</b>本项目要同时跑 MariaDB 与 DM8（双方言）。
 * 写死 {@code "mariadb"} 时，DM8 上出的包会指认错方言——而它读起来完全正常，
 * 只有对着真库核对的人才会发现。这一点与 {@code los_bucket_max_days}
 * 「不写 90 字面量」是同一类要求：<b>凡是「本机事实」都不许在包里写成常量</b>。
 *
 * <p><b>为什么不写主机/端口/账号/schema：</b>包是发给外部机构的。
 * 只写到「族 + 大版本」——它足以解释 SQL 差异，又不足以定位一台机器。
 * 库名一律称「科研库」（见 {@code PackTextWriter.DB_ALIAS}），
 * 产品名本身不含环境标识，故可以写。
 *
 * @param family {@code mariadb} / {@code mysql} / {@code dm}。取值域与
 *               {@link com.ccr.dialect.Dialect} 的枚举一一对应，
 *               <b>不认识的产品名直接抛</b>（不降级、不猜）
 * @param major  大版本号（MariaDB 10 / MySQL 8 / DM8 → 8）。
 *               小版本不写：{@code 10.6} 与 {@code 10.11} 编译出的 SQL 相同，
 *               写进去只会在对方升级小版本时让包与旧包「看起来不同」
 */
public record DbEngine(String family, int major) {

    /** 族名常量。与 {@link com.ccr.dialect.Dialect} 的 {@code templateDir()} 同值，不另造拼法 */
    public static final String FAMILY_MARIADB = "mariadb";
    public static final String FAMILY_MYSQL = "mysql";
    public static final String FAMILY_DM = "dm";

    public DbEngine {
        if (family == null || family.isBlank()) {
            throw new IllegalArgumentException(
                    "db_engine.family 不能为空：没有它，包里就无法解释「同一条件在两族库上"
                            + "编译出的 SQL 不同」。若确实取不到产品名，应让出包失败，"
                            + "而不是写一个空值——空值读起来像「这个包不需要声明方言」。");
        }
        if (major <= 0) {
            throw new IllegalArgumentException(
                    "db_engine.major 必须为正数（实测拿到 " + major + "）："
                            + "写 0 会让读者以为「大版本未知」，而未知与「已知为 0」是两件事。"
                            + "取不到版本号时应让出包失败并在报文里说明，不要写占位值。");
        }
    }

    /**
     * 由产品名与大版本号构造。
     *
     * <p><b>判据只看 {@code getDatabaseProductName()}，不探测 SQL。</b>
     * 与 {@link com.ccr.dialect.Dialect} 同一依据：DM8 开 MySQL 兼容模式后
     * {@code LIMIT} 两边都能跑，探测式判定会把 DM 认成 MySQL。
     *
     * @param productName    {@code DatabaseMetaData.getDatabaseProductName()}
     *                       （MariaDB → {@code "MariaDB"}，DM8 → {@code "DM DBMS"}）
     * @param productVersion {@code DatabaseMetaData.getDatabaseProductVersion()}
     *                       （形如 {@code "10.6.12-MariaDB"} / {@code "8.1.3.100"}）
     * @throws IllegalStateException 产品名不认识、或版本号里读不出大版本
     */
    public static DbEngine of(String productName, String productVersion) {
        String family = familyOf(productName);
        return new DbEngine(family, majorOf(productVersion, productName));
    }

    /**
     * 从连接读取。
     *
     * <p><b>为什么由取数侧调用、而不是由 {@code PackBuilder} 自己读：</b>
     * 构建器的构造参数里没有任何取数能力，这是「不得中途重取数」的<b>编译期</b>保证。
     * 给它一个 {@code DataSource}（哪怕只用来读元数据）就把那条保证换成了注释约定——
     * 下一个人在那里的第一行 {@code SELECT} 不会有任何东西拦住他。
     * 故本方法在 {@link PackConsistencyChecker#fetch} 里调一次，结果<b>随快照走</b>，
     * 与其余取数事实同源。
     *
     * @throws IllegalStateException 读不到元数据、产品名不认识、或版本号读不出大版本
     */
    public static DbEngine read(DataSource research) {
        try (Connection c = research.getConnection()) {
            String product = c.getMetaData().getDatabaseProductName();
            String version = c.getMetaData().getDatabaseProductVersion();
            return of(product, version);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "读取数据库产品名/版本号失败，无法在包内声明 compiled.db_engine："
                            + e.getMessage(), e);
        }
    }

    /**
     * 产品名 → 族。
     *
     * <p>顺序有讲究：<b>先判 {@code mariadb} 再判 {@code mysql}</b>。
     * MariaDB 驱动的产品名是 {@code "MariaDB"}，而某些版本/代理会报成 {@code "MySQL"}；
     * 反过来若先判 {@code mysql} 且用 {@code contains}，不会误伤。
     * 但 DM8 报 {@code "DM DBMS"}，<b>必须放在最后</b>——它的缩写 {@code dm}
     * 太短，放前面容易吃掉别的名字。
     */
    static String familyOf(String productName) {
        if (productName == null || productName.isBlank()) {
            throw new IllegalStateException(
                    "无法获取数据库产品名（返回 null/空），拒绝猜测方言。"
                            + "包装成「未知」会让复现者以为「条件相同、数字不同」是数据差异。");
        }
        String p = productName.toLowerCase(java.util.Locale.ROOT);
        if (p.contains(FAMILY_MARIADB)) {
            return FAMILY_MARIADB;
        }
        if (p.contains(FAMILY_MYSQL)) {
            return FAMILY_MYSQL;
        }
        if (p.contains(FAMILY_DM)) {
            return FAMILY_DM;
        }
        throw new IllegalStateException(
                "不支持的数据库产品: " + productName + "（本平台只支持 MariaDB / MySQL / DM8）。"
                        + "此处不降级：写错族比留空更危险——它会让读者以为 SQL 差异有了出处。");
    }

    /**
     * 版本号 → 大版本。
     *
     * <p>{@code "10.6.12-MariaDB"} → {@code 10}；{@code "8.1.3.100"} → {@code 8}。
     * <b>只取第一个点之前的前导数字串</b>，因为各家的版本号格式不同
     * （MariaDB 带后缀、DM8 四段、MySQL 三段），而只有大版本影响 SQL 生成。
     *
     * @throws IllegalStateException 版本号为空或不以数字开头
     */
    static int majorOf(String productVersion, String productName) {
        if (productVersion == null || productVersion.isBlank()) {
            throw new IllegalStateException(
                    "数据库「" + productName + "」的版本号为空，无法声明 compiled.db_engine.major。"
                            + "不写 0 占位：0 会被读成「大版本未知」，而读者会据此认为"
                            + "「两种库的 SQL 差异与本包无关」。");
        }
        int end = 0;
        while (end < productVersion.length() && Character.isDigit(productVersion.charAt(end))) {
            end++;
        }
        if (end == 0) {
            throw new IllegalStateException(
                    "数据库版本号「" + productVersion + "」不以数字开头，读不出大版本。"
                            + "此处的正确处置是让出包失败并暴露格式，不是猜一个数。");
        }
        int major = Integer.parseInt(productVersion.substring(0, end));
        if (major <= 0) {
            throw new IllegalStateException("数据库版本号「" + productVersion + "」读出的大版本非法：" + major);
        }
        return major;
    }

    /**
     * 是否 MySQL 系（MariaDB / MySQL）。
     *
     * <p><b>这个判据必须与 {@link QueryDialect#isMysql(Connection)} 同值</b>：
     * 后者决定「实际拼出来的 SQL 用 {@code LIMIT} 还是 {@code ROWNUM}」，
     * 前者决定「包里怎么写 {@code db_engine}」。两处若分叉，
     * 包会声称一族、而 SQL 按另一族拼——这种错的表现是
     * 「包里说 MariaDB、SQL 却是 DM 写法」，只有对着源码逐行读才发现。
     *
     * <p>故同源性不靠注释，靠两者的输入是同一个
     * {@code DatabaseMetaData.getDatabaseProductName()}：本方法由
     * {@link #of(String, String)} 从产品名推出，{@code QueryDialect} 也从产品名推出，
     * <b>中间不存在第二个判定入口</b>。
     */
    public boolean isMysqlFamily() {
        return FAMILY_MARIADB.equals(family) || FAMILY_MYSQL.equals(family);
    }

    /** 供日志与测试比对的一行文本，不含主机/端口/账号 */
    @Override
    public String toString() {
        return family + " " + major;
    }
}
