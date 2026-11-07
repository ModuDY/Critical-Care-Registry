package com.ccr.web.stats.pack;

/**
 * 技术失败：IO、渲染、序列化等「换个时刻重试可能成功」的错误。
 *
 * <p><b>为什么与 {@link PackRefused} 分开：</b>用户的下一步动作完全不同。
 * 业务拒绝要求他改条件或找管理员——再点一次「生成」不会有任何变化；
 * 技术失败则应当提示「请重新生成」。把两类混成一个异常时，
 * 页面只能给出一个笼统的「出包失败」，而用户会在两种情形下做同一件事：
 * 反复重试。反复重试遇到业务拒绝时，他不知道自己在等一件永远不会发生的事。
 *
 * <p><b>为什么继承 RuntimeException：</b>它贯穿 ZIP 写入、渲染、序列化三层，
 * 每层都声明 throws 会让签名里出现四个受检异常而调用方只关心一件事。
 * 与之配套的纪律是：捕获点只在编排层的边界（{@code PackService.runTask}）
 * 与线程池的运行体（{@code PackWorker}），中间层不吞不包——否则
 * 「哪一步失败」的信息会在包装过程中丢失，而页面只显示最后那一句。
 */
public class PackBuildException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 出错环节的短标识，如 {@code writeZip} / {@code render:los.png} */
    private final String stage;

    public PackBuildException(String message) {
        super(message);
        this.stage = "";
    }

    public PackBuildException(String message, Throwable cause) {
        super(message, cause);
        this.stage = "";
    }

    /**
     * @param stage 出错环节短标识。**必填而非可选**：出包有 24 个步骤，
     *              只写「写文件失败」等于让运维去翻 24 处代码猜是哪一步
     */
    public PackBuildException(String stage, String message, Throwable cause) {
        super((stage == null || stage.isBlank() ? "" : "[" + stage + "] ") + message, cause);
        this.stage = stage == null ? "" : stage;
    }

    /** 出错环节短标识；无则空串 */
    public String stage() {
        return stage;
    }
}
