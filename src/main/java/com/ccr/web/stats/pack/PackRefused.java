package com.ccr.web.stats.pack;

import java.util.List;

/**
 * 业务拒绝：规则判定「这个包不该出」。
 *
 * <p><b>与 {@link PackBuildException} 的分界线是「重试有没有用」：</b>
 * 本异常表示「同样的输入再跑一次，结果仍然是拒绝」——条件与 manifest 不符、
 * 跨组分母不等、字典被截断、缺件。用户需要做的是改条件或找管理员，
 * 而不是再点一次「生成」。技术失败则表示「这次 IO 出问题了，重试可能成功」。
 *
 * <p><b>为什么两者都不产生任何可下载件：</b>残包的危险在于它看起来与完整包
 * 一样（清单里也没提缺了哪件），接收方会以为拿到了完整材料 ——
 * 直到答辩现场发现正文引用的图不存在。故拒绝必须在落 ZIP 之前发生。
 *
 * <p><b>为什么必须带 {@code diagnosis}：</b>「不符合规则」这句话对用户毫无用处。
 * 他需要知道<b>哪一条</b>不符、差多少。诊断项直接渲染成差异表与诊断页六段。
 *
 * @see PackBuildException
 */
public class PackRefused extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 逐条诊断。永远非 null，可能为空（仅当拒绝理由本身无需逐条说明） */
    private final List<String> diagnosis;

    /** 缺失的文件路径清单，供 PRD §7.1 第 8 条原文列出「缺哪几个」 */
    private final List<String> missingFiles;

    public PackRefused(String message) {
        this(message, List.of(), List.of());
    }

    public PackRefused(String message, List<String> diagnosis) {
        this(message, diagnosis, List.of());
    }

    public PackRefused(String message, List<String> diagnosis, List<String> missingFiles) {
        super(message);
        this.diagnosis = diagnosis == null ? List.of() : List.copyOf(diagnosis);
        this.missingFiles = missingFiles == null ? List.of() : List.copyOf(missingFiles);
    }

    public PackRefused(String message, Throwable cause, List<String> diagnosis) {
        super(message, cause);
        this.diagnosis = diagnosis == null ? List.of() : List.copyOf(diagnosis);
        this.missingFiles = List.of();
    }

    /** 逐条诊断；调用方按顺序渲染，不排序、不去重（顺序本身是设计的一部分） */
    public List<String> diagnosis() {
        return diagnosis;
    }

    /** 缺失文件路径；非空时页面按 §7.1 第 8 条原文列出具体路径 */
    public List<String> missingFiles() {
        return missingFiles;
    }

    /**
     * 单行摘要，用于写入 {@code research_pack_task.last_error}。
     *
     * <p><b>为什么不直接 {@code getMessage()}：</b>{@code last_error} 只有 2000 字符，
     * 而完整诊断可能有十几条（每条含两个数字与来源）。这里给出「总数 + 首条」，
     * 剩下的由详情接口的 {@code diagnosis[]} 逐条返回——
     * 界面能看全，库不必为一个失败原因扩容。
     */
    public String summary() {
        StringBuilder sb = new StringBuilder(getMessage() == null ? "出包被拒绝" : getMessage());
        if (!missingFiles.isEmpty()) {
            sb.append("（缺失：").append(String.join("、", missingFiles)).append("）");
        }
        if (!diagnosis.isEmpty()) {
            sb.append("；首条诊断：").append(diagnosis.get(0));
            if (diagnosis.size() > 1) {
                sb.append("（另有 ").append(diagnosis.size() - 1).append(" 条）");
            }
        }
        return sb.toString();
    }
}
