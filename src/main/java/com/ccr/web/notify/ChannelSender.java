package com.ccr.web.notify;

/**
 * 一个投递渠道的最小契约。
 *
 * <p><b>为什么抽这个接口</b>：035 的 {@code job_notify_channel} 表已经允许
 * 规则里配 {@code SITE,SMS,EMAIL} 多个渠道，但代码里只有"渲染报文给人看"的预览。
 * 若把三个渠道的判断写进 {@link NotifyEngine} 的 if-else，第三章的邮件通道
 * （批次 3）一进来就要改引擎本体——而引擎是「通知失败不许拖垮出包」那条红线的
 * 承载者，改它一次就要重验一次。
 *
 * <p>故引擎只认这个接口：{@code Map<String, ChannelSender>} 由容器按实现注入，
 * 未注册的渠道码一律 {@code SKIPPED:'渠道未实现'}。加一个渠道 = 加一个
 * {@code @Component} 实现类，<b>引擎一行不改</b>。
 *
 * <p><b>返回值为什么是「状态 + 原因」而不是 boolean</b>：通知这件事最容易出的
 * 问题不是"发失败"，而是"看起来发了、其实没发"（无手机号、通道停用、免打扰）。
 * 这些都必须带一句人话原因落到 {@code send_detail}，否则用户问
 * 「为什么我没收到短信」时，系统里没有任何一处能回答。
 */
public interface ChannelSender {

    /** 渠道码，必须与 {@code job_notify_channel.channel_code} 一致（大写） */
    String channelCode();

    /**
     * 投递一次。
     *
     * <p><b>实现方不得抛异常</b>：所有失败都要翻译成 {@link Result#failed}。
     * 抛出会让引擎依赖自己的 try/catch 兜底，而那层兜底一旦漏掉一个实现，
     * 症状是整条规则的剩余渠道全部不发。
     */
    Result send(Target target);

    /**
     * 一次投递的入参。
     *
     * <p>{@code mobile}/{@code email} 由引擎按账号补全（可能为 null）；
     * 渠道自己判断"我这一路需不需要它"，引擎不做渠道相关的判断。
     */
    record Target(String receiver, String mobile, String email, String title, String content) {
    }

    /**
     * 一次投递的结果。
     *
     * <p>四种状态与 {@code job_notify_message.send_status} 的取值一一对应，
     * 不另立一套词汇：{@code SENT} 已发 / {@code DRY_RUN} 演练未真发 /
     * {@code SKIPPED} 本应发而未发（有原因）/ {@code FAILED} 发了但失败。
     */
    record Result(String status, String detail) {

        public static Result sent(String detail) {
            return new Result("SENT", detail);
        }

        public static Result dryRun(String detail) {
            return new Result("DRY_RUN", detail);
        }

        public static Result skipped(String detail) {
            return new Result("SKIPPED", detail);
        }

        public static Result failed(String detail) {
            return new Result("FAILED", detail);
        }
    }
}
