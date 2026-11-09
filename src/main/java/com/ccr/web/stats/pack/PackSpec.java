package com.ccr.web.stats.pack;

import com.ccr.web.cohort.CohortFilter;

/**
 * 一次出包的输入（T7.2a 的共享模型）。
 *
 * <p><b>为什么 {@code filterJson} 保留原文、而 {@code filter} 同时存已有解析结果：</b>
 * 两者用途不同，缺任何一个都会出错：
 * <ul>
 *   <li>原文要进审计行、进包内回显、进指纹输入。若在出包时再「序列化一遍」，
 *       键序与数字格式会与原请求不同——而这份文本正是要证明「用的是这组条件」，
 *       重新拼装的文本无法证明它与用户当时提交的是同一串。</li>
 *   <li>已解析结果供取数使用。中途重新解析原文会在两次解析之间引入
 *       「解析器版本/白名单变了」的窗口，使同一份原文解析出两套条件。</li>
 * </ul>
 *
 * <p><b>为什么这个 record 由创建接口一次性构造、之后只从库里的三列还原：</b>
 * {@code runTask} 拿不到 {@code HttpServletRequest}，也不重拼 filter。
 * 若重跑一次跑成另一套条件，两次结论不同而无人发现——架构文档把这称作
 * 「比不重跑更糟」。库里的 {@code dataset_code / filter_json / group_key}
 * 三列就是这条纪律的落地形态（{@code research_pack_task}）。
 *
 * @param datasetCode 数据集编码（裸编码，不带 {@code pack:} 前缀）
 * @param filterJson  原始条件 JSON 原文；审计、回显、指纹都用它
 * @param filter      已解析的条件对象；取数用它，不重解析原文
 * @param groupKey    分组键，取值域必须与 {@code Table1Service} 完全一致
 *                    （{@code gender / ward / kdigo / deceased}；{@code plannedAdmission}
 *                    已随 is_planned 恒为默认值一并移除，见 {@code Table1Variables}）
 * @param recipient   数据接收方（外发审计必填）
 * @param purpose     数据用途（外发审计必填）
 * @param note        用户备注；可为 null
 * @param user        发起人账号；列表按它过滤
 * @param ip          来源 IP；追责定位依据
 */
public record PackSpec(String datasetCode, String filterJson, CohortFilter filter,
                       String groupKey, String recipient, String purpose,
                       String note, String user, String ip) {

    /**
     * 分组键默认值：{@code deceased}（住院死亡），与页面默认一致。
     *
     * <p><b>为什么不取 {@code gender}：</b>PRD 已决事项 4 明写默认 {@code deceased}。
     * 这条「不做第二套」是硬线——包的分组能力若超出页面，包里就会出现
     * 一张页面渲染不出来的表，而那张表的数字没有人能核对。
     */
    public static final String DEFAULT_GROUP_KEY = "deceased";

    public PackSpec {
        if (datasetCode == null || datasetCode.isBlank()) {
            throw new IllegalArgumentException("PackSpec.datasetCode 不能为空");
        }
        datasetCode = datasetCode.trim();
        // 空分组键回落默认值而不是报错：分组键是「怎么排表1」，
        // 不是出包前提。为空时报错会让一个只想出包的用户卡在一个他看不懂的错误上
        groupKey = groupKey == null || groupKey.isBlank() ? DEFAULT_GROUP_KEY : groupKey.trim();
        // filter 为空是合法的（= 不筛选），此时 filterJson 必须是空条件的 JSON 原文。
        // 这里不替它生成 "{}"：那会让「用户没传条件」与「用户传了 {}」变得不可区分，
        // 而审计要回答的恰是「他到底传了什么」
        filter = filter == null ? CohortFilter.empty() : filter;
        note = note == null || note.isBlank() ? null : note.trim();
        user = user == null ? null : user.trim();
        ip = ip == null ? null : ip.trim();
    }

    /** 是否为空条件（不筛选）。预检页要据此说明「本次未加任何条件」 */
    public boolean filterEmpty() {
        return filter.isEmpty();
    }

    /**
     * 是否可用于写审计：接收方与用途都必填。
     *
     * <p><b>为什么这条判定放在模型上：</b>「必填」是外发审计的前提
     * （{@code research_export.recipient/purpose} 均为 NOT NULL）。
     * 判定散在控制器与编排层两处时，必有一处先放行，然后再由数据库
     * 抛出 value too long / not null——那时的错误信息指向「审计写入失败」，
     * 而真实原因（用户没填接收方）已经丢了。
     */
    public boolean auditable() {
        return recipient != null && !recipient.isBlank()
                && purpose != null && !purpose.isBlank();
    }
}
