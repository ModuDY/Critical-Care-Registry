package com.ccr.web.cohort;

/**
 * 一条「项目条件」：某个观察项或检验项目，满足某个数值区间/时间窗。
 *
 * <p><b>为什么观察项与检验共用一个结构：</b>使用者对这两件事的心智模型是同一个——
 * 「某个指标，落在某个范围，在入科后的某个时段内」。差异只在<b>落在哪张事实表、
 * 按什么粒度关联</b>，那是 {@link CohortFilterSql} 的事，不该泄漏到条件定义里。
 * 若各写一个 record，两边的归一、校验、回显就要各写一遍，而差异会慢慢长出来
 * （一边允许 min&gt;max、一边不允许），最后表现为「同一个数字填进两块位置，
 * 一块报错一块不报」。
 *
 * <p><b>【itemCode 是项目编码，绝不是 item_id】</b>这一点是本类最要紧的一句。
 * {@code item_id} 是 {@code dim_item} 的自增代理键，而字典同步是重装式的
 * （删了再插）。实测该表 {@code MAX(id) - COUNT(*)} 已达 <b>6,891</b>，
 * 说明自增号被大量消耗过——每重装一次，同一个项目就换一个 id。
 * 若条件里存的是 item_id，那么<b>字典重建之后，同一份 {@code filter_json}
 * 会静默指向另一个项目</b>：队列换了一种病，界面上一个字都不会变，
 * 而研究包里的 filter 回显仍然写着当初选的那个名字。
 * 编码（{@code item_code}，如 {@code oi_cvp} / {@code 502338}）
 * 有 {@code UNIQUE(source_module, item_code)} 约束，重装后仍指向同一个项目。
 *
 * <p><b>为什么把名字存进条件里（而不是回显时再查字典）：</b>
 * 因为 {@code describe()} 的输出有三个去处：页面的条件回显、研究包的
 * {@code filterEcho}、以及 manifest。后两个是<b>离线</b>重建时才读的——
 * 那时手里没有数据库连接，也不该为了显示一个名字去连库。
 * 若回显只能拿到编码，论文附录里就会出现「观察项：oi_cvp ≥10」，
 * 而读的人不认识 {@code oi_cvp}。
 *
 * <p>名字只在<b>定义时</b>取一次（前端从字典选项目时带上），之后随条件一起持久化：
 * 字典日后改名了，老数据集重建出的回显仍是当初选的那个名字——
 * 这是对的，回显要复原的是「当时的研究者看到的条件」，不是「今天字典怎么叫」。
 * 名称<b>永不进 SQL</b>，SQL 只用 {@code itemCode}，所以改名字既不影响筛选，
 * 也不构成注入面。
 *
 * <p><b>为什么 min / max 用包装类型而不是 double：</b>{@code null} 表示「这一侧不限」，
 * 与「下限是 0」是两件事。基本类型会把「不限」压成 0，
 * 于是「肌酐 ≥0」这种恒真条件会出现在 SQL 里，而人数看起来完全正常。
 *
 * <p><b>两个边界都为空 = 只判「做过这个项目」</b>，这是本结构有意支持的一种用法：
 * 研究者问「做过血培养的是哪批人」时，他并不关心结果值。
 * 此时 SQL 只生成 EXISTS 的存在性判定，不带任何数值谓词。
 *
 * @param itemCode    {@code dim_item.item_code}，不是 item_id（见上）
 * @param itemName    项目显示名（如「CVP」「*肌酐」）。<b>只用于回显，永不进 SQL。</b>
 *                    见下方「为什么把名字存进条件里」
 * @param min         数值下限（含）；{@code null} 表示不限
 * @param max         数值上限（含）；{@code null} 表示不限
 * @param withinHours 「入 ICU 后 N 小时内」；{@code null} 表示整个停留/住院期间。
 *                    见 {@link CohortFilter} 里对时点口径的说明
 */
public record ItemFilter(String itemCode, String itemName, Double min, Double max,
                         Integer withinHours) {

    /** 名称长度上限，与 {@code dim_item.item_name} 的 {@code VARCHAR(128)} 对齐 */
    private static final int MAX_NAME_LEN = 128;

    /**
     * 允许的最大时间窗（小时）。
     *
     * <p>30 天远超任何真实 ICU 停留，作用只是拦住「填了 100000」这种输入。
     * 不设上限的话，一个大到荒谬的数与「留空」在 SQL 里等价，
     * 但两者在 filter 回显里写法完全不同——回显说「入科 100000 小时内」，
     * 复核的人会以为系统真按一个窗口筛过。
     */
    public static final int MAX_WITHIN_HOURS = 720;

    public ItemFilter {
        // 编码从字典来，但可能被前端误传成带空白的串；不 trim 会让
        // 「oi_cvp 」查不到任何项目，而 SQL 不会报错，只会返回 0 行
        itemCode = itemCode == null ? null : itemCode.trim();
        if (itemCode != null && itemCode.isEmpty()) {
            itemCode = null;
        }
        // 名称同样 trim；超长截断而不是报错——它只是回显用的标签，
        // 为一个标签长度拒掉整个查询，用户拿到的 400 帮不上任何忙。
        if (itemName != null) {
            String n = itemName.trim();
            itemName = n.isEmpty() ? null
                    : (n.length() > MAX_NAME_LEN ? n.substring(0, MAX_NAME_LEN) : n);
        }
    }

    /**
     * 回显用的标签：有名字用名字，没有就退回编码。
     *
     * <p>退回编码而不是退回「（未命名）」：编码本身就是可核对的身份，
     * 而「（未命名）」会让人以为是数据缺失。
     */
    public String label() {
        return itemName != null ? itemName : String.valueOf(itemCode);
    }

    /** 是否带了数值条件。false 表示只判「做过这个项目」 */
    public boolean hasValueBound() {
        return min != null || max != null;
    }

    /** 是否限定了入科后的时间窗 */
    public boolean hasWindow() {
        return withinHours != null;
    }

    /** 条件是否完整可用：没有项目编码的条件无法生成 SQL */
    public boolean isUsable() {
        return itemCode != null;
    }

    /**
     * 中文回显，如 {@code CVP ≥10 且 ≤20（入科 24h 内）}。
     *
     * <p><b>时间口径必须逐条写出来，不能省。</b>同一个数值，换个时间窗就是另一个队列：
     * 「乳酸 &gt;2（入科 6h 内）」与「乳酸 &gt;2（停留全程）」的人数可能差一倍。
     * 若回显只写「乳酸 &gt;2」，复核的人无法判断当初用的是哪一个，
     * 按它重跑很可能得到一个不同的队列，而两份记录看起来一字不差。
     *
     * @param wholeScope 未填时间窗时该写什么。观察项是「停留全程」（按 stay_id 关联），
     *                   检验是「住院全程」（该表无 stay_id，按 encounter_id 关联）——
     *                   两者粒度不同，不能共用一个词，否则回显在说一件它没做的事
     */
    public String describe(String wholeScope) {
        StringBuilder sb = new StringBuilder(label());
        if (hasValueBound()) {
            sb.append(' ').append(rangeText());
        }
        sb.append('（');
        if (hasWindow()) {
            sb.append("入科 ").append(withinHours).append("h 内");
        } else {
            sb.append(wholeScope);
        }
        sb.append('）');
        return sb.toString();
    }

    /**
     * 区间文本。单侧条件只说那一侧——「≥10 且 ≤不限」里后半句会让读者
     * 以为系统还加了某个上限，而回显的意义正是让用户核对系统到底筛了什么。
     */
    public String rangeText() {
        if (min == null && max == null) {
            return "";
        }
        if (min == null) {
            return "≤" + numText(max);
        }
        if (max == null) {
            return "≥" + numText(min);
        }
        return numText(min) + "–" + numText(max);
    }

    /** 整数不带小数位：JSON 数字反序列化后一律是 Double，直拼会出现「2.0」 */
    private static String numText(Double v) {
        if (v == null) {
            return "不限";
        }
        return v == Math.rint(v) && Math.abs(v) < 1e15
                ? String.valueOf((long) (double) v)
                : String.valueOf(Math.round(v * 100) / 100.0);
    }
}
