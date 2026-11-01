package com.ccr.db;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.PoolConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 三个数据源的连接池持有者（任务 T1.3）。
 * <p>
 * 为什么不用 Spring 的 {@code DataSourceAutoConfiguration}：本项目是配置驱动的多数据源，
 * 且<b>允许无库启动</b>（{@code deployment.skip-db-checks=true} 的开发模式）。
 * 自动配置会在启动时就建池，开发模式下会直接失败。
 * <p>
 * 因此这里采用<b>惰性建池</b>：只有真正取连接时才创建，跳过自检的开发模式全程不碰数据库。
 */
@Component
public class DataSourceRegistry {

    private static final Logger log = LoggerFactory.getLogger(DataSourceRegistry.class);

    /** 与配置文件中的键一致，勿随意改名 */
    public static final String ICU = "icu";
    public static final String DOCTOR = "doctor";
    public static final String RESEARCH = "research";
    /**
     * ETL 专用连接（不是独立数据源，复用 research 的凭据）。
     * <p>
     * <b>为什么要单独一个池：</b>它与 research 走同一个库，但连接特征正好相反：
     * <ul>
     *   <li>页面查询：短语句、高频、并发多 → 希望 {@code socketTimeout} 短，
     *       网络断了要快点报错，而不是让用户看着转圈十分钟；</li>
     *   <li>ETL 批处理：单条 {@code INSERT ... SELECT} 长达数十秒（实测血气冷缓存
     *       单批 20 秒、热缓存 5–8 秒），且低频、串行 → 必须放宽。</li>
     * </ul>
     * 用同一个池就只能二选一：放宽会让页面在断网时挂很久，收紧会让 ETL 必断。
     */
    public static final String ETL = "etl";

    /**
     * ETL 连接的 {@code socketTimeout}（毫秒）。
     * <p>
     * <b>这是真机定位到的根因，不是调参。</b>A 院站点的 JDBC URL 自带
     * {@code socketTimeout=15000}，而该参数的含义是「服务端多久没发出任何字节就断开」——
     * {@code INSERT ... SELECT} 在整批写完之前<b>一个字节都不返回</b>。
     * 实测对照（血气 153 万行，每批 5 万）：
     * <pre>
     *   socketTimeout=15000   第一批在 15.7 s 被切断，整表从未成功
     *   socketTimeout=600000  31 批全部通过，共 318 s
     * </pre>
     * 与之无关的量都已排除：{@code wait_timeout=28800}、
     * {@code net_write_timeout=60}、{@code max_statement_time=0}（不限）、
     * 事务模式（autocommit 0/1 对照无差异）、连接复用（同一连接连跑 4 批均成功）。
     * <p>
     * 取 10 分钟：单批最慢的冷缓存是 20 秒，留足两个数量级余量；
     * 同时不至无限挂起——真正卡死时仍会在 10 分钟内失败，而不是永远不返回。
     */
    private static final long ETL_SOCKET_TIMEOUT_MS = 600_000L;

    /**
     * ETL 连接的 {@code maxLifetime}（毫秒）= 7 小时。
     *
     * <p><b>这是 A 院观测装载「永远装不完」的真正根因，不是调参。</b>
     * 实测该装载在 <b>30 分 40 秒（1840 s）</b> 报 {@code Connection is closed}，
     * 栈落在 {@code rollback} 那一行。查过服务端三个候选参数后可以排除它们：
     * <pre>
     *   wait_timeout      = 28800 s（8 小时）  → 非 1840
     *   net_write_timeout = 60 s               → 非 1840
     *   net_read_timeout  = 30 s               → 非 1840
     * </pre>
     * 真正的原因是 Hikari 的默认 {@code maxLifetime = 30 min}，且它会给每条连接
     * 加 0–2.5% 的随机抖动以错开过期时刻，即实际落在 <b>1800–1845 s</b>——
     * 1840 s 正在这个区间内。装载前 30 分钟速率稳定、第 1840 秒整批失败，
     * 与该区间唯一吻合。
     *
     * <p><b>为什么这会致命：</b>各装载器的形态是「外层连接全程持有 + 每批借一条
     * 短连接反复读写」，池里只有 4 条<b>物理</b>连接被反复借还。{@code maxLifetime}
     * 记的是物理连接的年龄，与借还次数无关：满 30 分钟后 housekeeping 线程会把它
     * 关掉——即使此刻正好借给了某一批在用。于是某批写库中途拿到一条「已经死了」
     * 的连接，报 {@code Connection is closed}。
     *
     * <p><b>后果是整批作废，不能续跑。</b>装载器开头按批号整批删除旧数据，
     * 失败后重跑等于从零开始。A 院观测 1,812 万行按实测约 845 行/秒
     * 需要约 6 小时——若每 30 分钟断一次，这张表永远不会装完。
     *
     * <p><b>取值约束：必须小于服务端 {@code wait_timeout}。</b>Hikari 要求
     * maxLifetime 明显小于数据库侧的空闲断连时间，否则会出现「池里以为还活着、
     * 服务端已经断开」的僵尸连接——那类故障比现在这个更难查（表现为随机的中途失败）。
     * A 院 {@code wait_timeout} 实测 28800 s（8 小时），取 7 小时留 1 小时余量，
     * 同时也覆盖单次全量装载的最坏耗时（约 6 小时）。
     */
    static final long ETL_MAX_LIFETIME_MS = 7 * 3600_000L;

    private final DataSourceProperties props;
    private final Map<String, HikariDataSource> pools = new ConcurrentHashMap<>();

    public DataSourceRegistry(DataSourceProperties props) {
        this.props = props;
    }

    /**
     * 取名对应的数据源。首次调用时才建池并启动。
     *
     * @throws IllegalStateException url 未配置时快速失败，而不是让 Hikari 抛出难以定位的异常
     */
    public DataSource get(String name) {
        return pools.computeIfAbsent(name, this::build);
    }

    public DataSource getIcu() { return get(ICU); }

    public DataSource getDoctor() { return get(DOCTOR); }

    public DataSource getResearch() { return get(RESEARCH); }

    /**
     * ETL 专用数据源：与 research 同库，但 {@code socketTimeout} 放宽到 10 分钟。
     * <p>
     * 只给批处理用（{@code StgExtractor} 等长语句通道）。页面查询仍走
     * {@link #getResearch()}，保留短超时以快速暴露网络故障。
     */
    public DataSource getEtl() { return get(ETL); }

    /**
     * 把 URL 里的 {@code socketTimeout} 换成指定值；没有该参数则追加。
     * <p>
     * <b>为什么在 Java 侧改而不是要求运维改配置：</b>站点给的 URL 是院方 DBA
     * 按「页面查询」场景定的（15 秒，快速失败），对 ETL 批处理本来就不合适。
     * 这是本平台自身的运行特征差异，不该转嫁成对院方的配置要求——
     * 否则每上一个新站点都要重新沟通一次，且漏配就表现为「大表永远搬不完」。
     * <p>
     * 只动这一个参数：连接串的其余部分（地址、库名、字符集、SSL）
     * 原样保留，避免把运维配好的其他参数覆盖掉。
     *
     * @param url 原始 JDBC URL，可能已带查询串
     * @param millis 目标 socketTimeout 毫秒数
     * @return 替换后的 URL；{@code url} 为空时原样返回（交由调用方报错）
     */
    static String withSocketTimeout(String url, long millis) {
        if (url == null || url.isBlank()) {
            return url;
        }
        String kv = "socketTimeout=" + millis;
        // 只替换已存在的同名键，不用 contains 判断——
        // "socketTimeout" 是 "socketTimeoutXxx" 的前缀，用正则锚定键名避免误伤
        if (url.matches("(?s).*[?&]socketTimeout=\\d+.*")) {
            return url.replaceAll("([?&])socketTimeout=\\d+", "$1" + kv);
        }
        char sep = url.contains("?") ? '&' : '?';
        return url + sep + kv;
    }

    /** 已创建的池数量，供测试断言「惰性」确实生效 */
    public int poolCount() {
        return pools.size();
    }

    private HikariDataSource build(String name) {
        String url;
        String user;
        String pwd;
        PoolConfig pool;
        boolean readOnly;

        switch (name) {
            case ICU -> {
                url = props.getIcu().getUrl();
                user = props.getIcu().getUsername();
                pwd = props.getIcu().getPassword();
                pool = props.getIcu().getPool();
                // 源库只读必须在连接层强制，不能只靠「代码里没人写」这种约定
                readOnly = true;
            }
            case DOCTOR -> {
                url = props.getDoctor().getUrl();
                user = props.getDoctor().getUsername();
                pwd = props.getDoctor().getPassword();
                pool = props.getDoctor().getPool();
                readOnly = true;
            }
            case RESEARCH -> {
                url = props.getResearch().getUrl();
                user = props.getResearch().getUsername();
                pwd = props.getResearch().getPassword();
                pool = props.getResearch().getPool();
                readOnly = false;
            }
            case ETL -> {
                // 与 research 同库同凭据，只放宽 socketTimeout 与 maxLifetime
                // （两者的原因分别见 ETL_SOCKET_TIMEOUT_MS、ETL_MAX_LIFETIME_MS）
                url = withSocketTimeout(props.getResearch().getUrl(), ETL_SOCKET_TIMEOUT_MS);
                user = props.getResearch().getUsername();
                pwd = props.getResearch().getPassword();
                // 【必须留余量，不能只给 2 条】
                // 各装载器的连接形态是「外层统计连接全程持有 + 每批再借一条读写」，
                // 即单任务峰值就要 2 条。而 CORE 维表、事实、派生都是这个形态，
                // 一旦它们走同一个池且并发（将来 etl.concurrency>1，或运维手工触发
                // 一次装载而夜间调度同时在跑），2 条会立刻互等 ——
                // 表现是连接获取超时 10 秒后整批失败，与「数据库慢」的症状极像。
                // 4 条：单任务峰值 2 条 + 一条人工装载 + 一条余量。
                pool = new PoolConfig(4, ETL_MAX_LIFETIME_MS);
                readOnly = false;
            }
            default -> throw new IllegalArgumentException("未知数据源: " + name);
        }

        // 明确报错，而不是把空 URL 交给驱动去抛一句看不懂的话
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("数据源 " + name + " 的 url 未配置，无法建立连接池");
        }

        HikariConfig hc = new HikariConfig();
        hc.setPoolName("ccr-" + name);
        hc.setJdbcUrl(url);
        hc.setUsername(user);
        hc.setPassword(pwd);
        hc.setReadOnly(readOnly);
        hc.setMaximumPoolSize(pool.getMaxSize());
        hc.setMinimumIdle(Math.min(pool.getMinIdle(), pool.getMaxSize()));
        hc.setConnectionTimeout(pool.getConnectionTimeoutMs());
        // 0 表示配置未指定，保留 Hikari 默认（30 分钟）；
        // ETL 池显式给 7 小时，理由见 ETL_MAX_LIFETIME_MS
        if (pool.getMaxLifetimeMs() > 0) {
            hc.setMaxLifetime(pool.getMaxLifetimeMs());
        }

        // 源库：HikariConfig.setReadOnly 对 MariaDB 驱动**不下发到服务器**，
        // 实测 setReadOnly(true) 后 UPDATE 仍能执行成功。因此必须按方言在建连时
        // 额外下发会话级只读（见 SourceReadOnlyGuard 的实测表）。
        // 用 connectionInitSql 而不是「取连接后手动设」：前者对池中每条物理连接
        // 都保证执行一次，后者一旦某条路径忘记调用就留下一条可写连接。
        String initSql = readOnly ? SourceReadOnlyGuard.initSqlFor(url) : null;
        boolean isMysql = initSql != null;
        if (isMysql) {
            hc.setConnectionInitSql(initSql);
        }

        log.info("建立连接池 {}: max={} minIdle={} readOnly={}",
                hc.getPoolName(), hc.getMaximumPoolSize(), hc.getMinimumIdle(), readOnly);

        // 构造即启动：库不可达时在这里快速失败，而不是等到第一次业务查询
        HikariDataSource datasource = new HikariDataSource(hc);

        // 源库建池后立刻用服务端状态证明只读真的生效，而不是只看客户端标志
        if (readOnly) {
            verifyReadOnly(name, datasource, isMysql);
        }
        return datasource;
    }

    /**
     * 用服务端状态验证连接确实只读，不通过就关闭池并抛错。
     * <p>
     * 为什么不信任 {@code HikariConfig.setReadOnly(true)}：MariaDB 实测该配置下
     * {@code Connection.isReadOnly()} 返回 true，而 UPDATE 照样执行成功——
     * 那是客户端标志，不是服务器约束。用超级账号连生产库时，这种「假只读」
     * 是唯一防线，必须在启动期用可执行证据戳穿它。
     */
    private void verifyReadOnly(String name, HikariDataSource datasource, boolean isMysql) {
        try (Connection conn = datasource.getConnection()) {
            if (!SourceReadOnlyGuard.verify(conn, isMysql)) {
                datasource.close();
                throw new IllegalStateException(
                        "数据源 " + name + " 声称只读，但服务端未处于只读状态。"
                        + "拒绝使用一条可能写入生产库的连接。"
                        + "DM 应支持 setReadOnly；MariaDB 需 SET SESSION TRANSACTION READ ONLY");
            }
        } catch (SQLException e) {
            datasource.close();
            throw new IllegalStateException(
                    "数据源 " + name + " 只读状态校验失败: " + e.getMessage(), e);
        }
    }

    @PreDestroy
    public void close() {
        pools.forEach((name, ds) -> {
            try {
                ds.close();
                log.info("已关闭连接池 ccr-{}", name);
            } catch (RuntimeException e) {
                log.warn("关闭连接池 ccr-{} 失败: {}", name, e.getMessage());
            }
        });
        pools.clear();
    }
}
