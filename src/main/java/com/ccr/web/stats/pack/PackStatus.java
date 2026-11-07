package com.ccr.web.stats.pack;

/**
 * 出包任务状态（T7.2a）。
 *
 * <p><b>为什么状态要落库、且必须单向：</b>出包是 40 秒左右的多步编排，
 * 用户全程盯着一个进度条。若状态只在内存里，进程重启后界面会停在
 * 「已生成 18 / 24」——用户看到的不是「任务丢了」，而是一个看起来还在跑、
 * 实际什么都没在跑的任务，且没有任何可重试的对象。
 *
 * <p>取值用小写，与既有 {@code job_etl_task.run_status} 保持同一风格
 * （{@code ready}/{@code running}/{@code failed} 已是该表的值域）。
 *
 * <p>状态转移只允许前进：
 * <pre>
 *   queued --claim--&gt; checking --markBuilding--&gt; building --markReady--&gt; ready
 *      |                  |                          |
 *      \------------------+---markFailed------------→ failed（任意活动态）
 * </pre>
 *
 * <p><b>为什么不允许 failed → queued 的「原地重试」：</b>重出会产出一份新的
 * ZIP、新的 {@code export_code}、新的一行审计。把旧行改回 {@code queued} 会让
 * 一个 {@code export_code} 前后对应两份不同的文件，而审计的意义恰是
 * 「这个批次号对应哪一次外发」。故重生成一律新建任务行，旧行保持 failed。
 */
public enum PackStatus {

    /** 已受理、尚未被工作线程领取。用户点完「生成」后立即看到的状态 */
    QUEUED("queued"),

    /** 正在全量取数并做一致性校验。此阶段仍可能因校验 FAIL 而转 failed */
    CHECKING("checking"),

    /** 正在组装 24 个文件（内存 Map），逐件刷新 done_count 与心跳 */
    BUILDING("building"),

    /** 24 件齐备、ZIP 已落盘、审计已写入。只有这个状态可下载 */
    READY("ready"),

    /** 失败。业务拒绝（PackRefused）与技术失败（PackBuildException）都落到这里 */
    FAILED("failed");

    private final String code;

    PackStatus(String code) {
        this.code = code;
    }

    /** 落库取值 */
    public String code() {
        return code;
    }

    /**
     * 是否处于「活动态」——即界面应显示「生成中」的那三个状态。
     *
     * <p><b>为什么单独提供这个方法，而不是让调用方写 {@code status != READY
     * && status != FAILED}：</b>三道防线的第二道（心跳失联判定）与启动清理
     * （recoverZombies）判的完全是同一组状态。判据分散写两处时，
     * 将来加一个中间状态（如 {@code packaging}）必然漏掉其中一处——
     * 漏掉启动清理的后果是：重启后那一行永远显示「生成中」，
     * 而它对应的线程早已不存在。
     */
    public boolean active() {
        return this == QUEUED || this == CHECKING || this == BUILDING;
    }

    /** 是否为终态（可下载或已明确失败） */
    public boolean terminal() {
        return this == READY || this == FAILED;
    }

    /**
     * 活动态的 SQL 字面量集合，如 {@code 'queued', 'checking', 'building'}。
     *
     * <p><b>为什么由枚举生成，而不是在 {@code PackTaskStore} 里手写一份字符串：</b>
     * 手写的那份与 {@link #active()} 是两个独立的真相来源，而它们判的必须是同一组状态。
     * 两者一旦不一致，失效方式极隐蔽：启动清理按手写集合走，界面「生成中」按枚举走，
     * 于是那个落在差集里的状态会被<b>两边都当成正常</b>——它永远显示「生成中」，
     * 而对应的线程早已随进程消失。这类缺陷没有任何一个现场信号会指向它。
     *
     * <p>故这里做成派生值：新增活动态时只改枚举，SQL 侧自动跟上，无法漏改。
     * 返回的顺序固定（枚举声明顺序），SW150 与日志里的 SQL 文本因此稳定可 diff。
     */
    public static String activeCodesSql() {
        StringBuilder sb = new StringBuilder();
        for (PackStatus s : values()) {
            if (!s.active()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append('\'').append(s.code).append('\'');
        }
        return sb.toString();
    }

    /**
     * 解析落库值。
     *
     * @throws IllegalArgumentException 遇到未知取值时明确报错。
     *         静默当成 QUEUED 会让一条状态被写坏的任务重新排队执行，
     *         而它的失败原因再也看不出来。
     */
    public static PackStatus from(String code) {
        if (code != null) {
            for (PackStatus s : values()) {
                if (s.code.equals(code)) {
                    return s;
                }
            }
        }
        throw new IllegalArgumentException("未知的出包任务状态: " + code);
    }
}
