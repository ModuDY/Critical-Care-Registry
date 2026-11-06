package com.ccr.etl;

import java.util.ArrayList;
import java.util.List;

/**
 * 单批对账结果（任务 T2.5，方案 §6.1）。
 * <p>
 * 方案 §6.1 只给了一条对账等式，但它是一条<b>硬约束</b>：
 * <blockquote>每批只增加一项必需对账：{@code 源有效数 = 入仓数 + 明确过滤/隔离数}，
 * 无法解释的差异不得通过。</blockquote>
 * <p>
 * 这里的关键词是「<b>明确</b>」。差异不是靠阈值放过的——不是「差异小于 1% 就通过」，
 * 而是每一行没进事实表的数据，都必须能指到一个有名字的过滤/隔离原因。
 * 一旦允许阈值，脏数据的放行标准就会随人心情浮动，而这张表的用途是科研统计，
 * 分母错了，后面每个指标都跟着错，且事后无法还原。
 * <p>
 * 因此本类只做两件事：把三个计数放在一起，并判定差额是否被完全解释。
 * 它<b>不碰数据库</b>——计数怎么来由调用方决定（不同通道口径不同），
 * 这样判定逻辑可以脱离真实实例单测。
 */
public record Reconciliation(
        String taskCode,
        String loadBatch,
        long sourceValidCount,
        long loadedCount,
        long filteredCount,
        long quarantinedCount,
        List<String> reasons,
        long outOfScopeCount,
        String scopeFilter
) {

    public Reconciliation {
        if (taskCode == null || taskCode.isBlank()) {
            throw new IllegalArgumentException("taskCode 不能为空");
        }
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空，否则对账结果无法归属到批次");
        }
        // 负数只可能来自统计口径本身出错（例如 COUNT 写错表），
        // 放任它会让「已解释」的计算出现负数差额，从而误判为通过。
        if (sourceValidCount < 0 || loadedCount < 0
                || filteredCount < 0 || quarantinedCount < 0) {
            throw new IllegalArgumentException(
                    "对账计数不能为负: source=" + sourceValidCount + ", loaded=" + loadedCount
                            + ", filtered=" + filteredCount + ", quarantined=" + quarantinedCount);
        }
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
        if (outOfScopeCount < 0) {
            throw new IllegalArgumentException("范围外行数不能为负: " + outOfScopeCount);
        }
        scopeFilter = scopeFilter == null ? "" : scopeFilter;
    }

    /** 无取数范围（全表抽取）的构造：范围外恒为 0 */
    public Reconciliation(String taskCode, String loadBatch, long sourceValidCount,
                          long loadedCount, long filteredCount, long quarantinedCount,
                          List<String> reasons) {
        this(taskCode, loadBatch, sourceValidCount, loadedCount, filteredCount,
                quarantinedCount, reasons, 0, "");
    }

    /** 已解释的量：明确过滤 + 明确隔离 */
    public long explainedCount() {
        return filteredCount + quarantinedCount;
    }

    /** 未解释的差额：源有效数 − 入仓数 − 已解释数 */
    public long unexplainedCount() {
        return sourceValidCount - loadedCount - explainedCount();
    }

    /**
     * 本批是否通过对账。
     * <p>
     * 判据是「未解释差额为 0」，而不是「差额在容忍范围内」。
     * 注意差额为<b>负</b>也算不通过：入仓数多于源有效数，说明同一行被写了两次，
     * 或源侧统计漏了某些行。这类错误比丢数据更隐蔽——统计结果只会略微偏大，很难被发现。
     */
    public boolean balanced() {
        return unexplainedCount() == 0;
    }

    /**
     * 未通过时的说明文本。
     * <p>
     * 正向差额（丢数据）与负向差额（重复写入）的原因完全不同，
     * 报同一句话会让人往错的方向排查，所以分开表述。
     */
    public String describeImbalance() {
        long diff = unexplainedCount();
        // 范围外行数只在有取数范围时出现。写清「有意不取」，
        // 否则读的人会以为这是另一笔去向不明的数据。
        String scopeNote = scopeFilter.isEmpty() ? ""
                : "；范围外 " + outOfScopeCount + " 行未纳入本次抽取（scope: " + scopeFilter + "）";
        if (diff == 0) {
            return "对账通过：" + sourceValidCount + " = " + loadedCount
                    + "（入仓）+ " + explainedCount() + "（过滤 " + filteredCount
                    + " / 隔离 " + quarantinedCount + "）" + scopeNote;
        }
        String hint = diff > 0
                ? "有 " + diff + " 行去向不明：既未入仓，也没有可指认的过滤/隔离原因"
                : "入仓数比源有效数多 " + (-diff) + " 行：疑似同一行被重复写入，或源侧统计漏算";
        // 【必须把四个计数一并写出，否则这条消息无法用于定位】
        //
        // 实跑现场只留下「有 30 行去向不明」时，能做的判断只有「可能丢数据了」：
        // 分母是 30 还是 3,000,000、过滤数是 0 还是 17 万、差额来自哪一侧，
        // 全部要回服务端翻日志、还要能对上当时的 SQL。
        // 而这条消息会被写进 job_etl_task.last_error，是现场唯一长期可查的凭据——
        // 四个数一起写进去，读的人当场就能判断是「分母口径偏大」还是「真的少搬了」。
        // 附带消耗只有几十字节，而 last_error 列宽 2000。
        String detail = "（源 " + sourceValidCount + " / 入仓 " + loadedCount
                + " / 过滤 " + filteredCount + " / 隔离 " + quarantinedCount + "）";
        return "对账未通过（" + taskCode + "/" + loadBatch + "）：" + hint + detail + scopeNote;
    }

    /**
     * 返回一个带原因的副本。
     * <p>
     * 原因在构建时可能还说不全（例如先拿到计数、后归因），
     * 用不可变追加而不是暴露可变集合，避免调用方共享同一个 List 后在别处被改。
     */
    public Reconciliation withReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return this;
        }
        List<String> merged = new ArrayList<>(reasons);
        merged.add(reason);
        return new Reconciliation(taskCode, loadBatch, sourceValidCount, loadedCount,
                filteredCount, quarantinedCount, merged, outOfScopeCount, scopeFilter);
    }
}
