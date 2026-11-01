package com.ccr.config;

/**
 * 单个数据源的连接池参数。
 * <p>
 * 《工程方案》未规定连接池参数，这里的默认值是按 ETL 的实际并发形态推出来的，
 * 不是照搬 Hikari 的默认值：
 * <ul>
 *   <li><b>源库 4 条</b>：ETL 在单容器内串行执行（{@code etl.concurrency=1}），
 *       同一时刻只有一个抽取线程在跑；4 条足够覆盖「抽取 + 对账 + 偶发人工查询」，
 *       再多只会白占源库的会话数——医院库的会话额度往往是被 DBA 卡死的资源。</li>
 *   <li><b>目标库 8 条</b>：同时承载 ETL 写入与页面查询，读写混用需要留余量。</li>
 *   <li><b>超时 10s</b>：不用 Hikari 默认的 30s。启动自检要快速失败，
 *       30 秒的等待会让「库不可达」在容器日志里表现得像「服务卡死了」。</li>
 * </ul>
 * 参数可按部署环境在 {@code datasources.<name>.pool.*} 覆盖。
 */
public class PoolConfig {

    /** 最大连接数 */
    private int maxSize = 4;

    /** 最小空闲连接数；源库只读，留 1 条常驻即可，避免空闲期反复建连 */
    private int minIdle = 1;

    /** 取连接超时（毫秒）。失败要快，否则启动期问题会被误读为卡死 */
    private long connectionTimeoutMs = 10_000L;

    /**
     * 连接最长存活时间（毫秒）。{@code 0} 表示交给 Hikari 默认值（30 分钟）。
     *
     * <p><b>为什么必须可配：装载任务会跑得比 30 分钟长得多。</b>
     * 实测 A 院观测装载在 <b>30 分 40 秒</b> 报 {@code Connection is closed}，
     * 栈里落在 {@code rollback} 那一行——看起来像「写库时断了」，
     * 实际是 Hikari 到点主动关闭了池中连接（默认 {@code maxLifetime=30min}）。
     * 判断依据是失败时刻与 30 分钟的吻合程度，不是猜测：
     * 装载前 30 分钟一切正常、写入速率稳定，第 1840 秒整批失败。
     *
     * <p>后果是<b>整批作废</b>：装载器开头会按批号删除旧数据，
     * 所以失败后不能「续跑」，只能从头再来。1,812 万行的表若每 30 分钟断一次，
     * 就永远装不完——这不是调参问题，是正确性问题。
     *
     * <p>取值上限受源库 {@code wait_timeout}（A 院实测 28800 秒 = 8 小时）约束，
     * 必须小于它，否则会出现「池里以为是活的、服务端已断」的僵尸连接。
     */
    private long maxLifetimeMs = 0L;

    public PoolConfig() {
    }

    public PoolConfig(int maxSize) {
        this.maxSize = maxSize;
    }

    public PoolConfig(int maxSize, long maxLifetimeMs) {
        this.maxSize = maxSize;
        this.maxLifetimeMs = maxLifetimeMs;
    }

    public int getMaxSize() { return maxSize; }
    public void setMaxSize(int maxSize) { this.maxSize = maxSize; }

    public int getMinIdle() { return minIdle; }
    public void setMinIdle(int minIdle) { this.minIdle = minIdle; }

    public long getConnectionTimeoutMs() { return connectionTimeoutMs; }
    public void setConnectionTimeoutMs(long connectionTimeoutMs) { this.connectionTimeoutMs = connectionTimeoutMs; }

    public long getMaxLifetimeMs() { return maxLifetimeMs; }
    public void setMaxLifetimeMs(long maxLifetimeMs) { this.maxLifetimeMs = maxLifetimeMs; }
}
