package com.ccr.web.stats.pack;

/**
 * 一条一致性校验记录（PRD §6.8 的一行）。
 *
 * <p><b>为什么把判定值与判定结论放同一条记录里，而不是「先算一遍再判一遍」：</b>
 * {@code consistency-check.csv} 要能<b>自证</b>——接收方看到的不只是「PASS」，
 * 而是「A 是 6,623（来源 /api/stats/table1?…）、B 是 6,623（来源
 * /api/cohort/funnel?…）、判定 PASS」。结论与它的材料必须同行出现，
 * 否则「系统宣称通过」与「结论成立」就无法区分。这也是 PRD §6.8
 * 那句话的落地形态：「这就是『可复核』与『请相信我』的区别」。
 *
 * <p><b>{@code itemClass} 是本条的第二重要的一位（第一是 {@code verdict}）：</b>
 * PRD §6.6 规定「分母类 UNKNOWN 视同 FAIL」，而证据类 UNKNOWN 允许出包但须标注。
 * 归错类的后果不对称：
 * <ul>
 *   <li>把<b>证据类</b>误归为分母类 → 功能被焊死。实测最典型的是
 *       「冻结条件比对受 {@code ManifestService} 的列宽截断」：它比的是
 *       <b>条件文本</b>，不是两个分母。按分母类处理，则所有带长条件的数据集都出不了包，
 *       而症状会被误读成「数据有问题」——用户会去重建数据集，换数据集，全都无效；</li>
 *   <li>把<b>分母类</b>误归为证据类 → 一个两个分母对不上的包被放行，
 *       而那正是本特性全部价值要拦的东西。</li>
 * </ul>
 * 故这一位<b>不是可选修饰</b>，每条校验都必须显式回答「我比的是不是两个分母」。
 *
 * <p><b>为什么用两值枚举而不是 {@code boolean}：</b>{@code boolean} 的默认值是
 * {@code false}，而 {@code false} 恰好等于「证据类」——于是漏写这一位时，
 * 一条本该阻断的分母类校验会<b>静默降级成不阻断</b>，方向正好是危险的那一侧。
 * 枚举没有默认值，编译器强制每条校验写明立场。
 * 也<b>刻意不建第三个取值</b>（如 {@code UNKNOWN_ONLY}）：三态一出现，
 * 「该不该阻断」就要靠判定处再想一次，两处规则必然分叉。
 *
 * @param key       机器可读的项标识，如 {@code table1.vs.datasetRowCount}。
 *                  用来在日志与测试里定位，不进 CSV（CSV 用 {@code name}）
 * @param name      给人看的校验项名称（CSV「校验项」列），如「队列分母：Table 1 与纳排漏斗」
 * @param group     CSV「分组」列：{@code A}（不含入科时间条件）/ {@code B}（含）/
 *                  {@code AB}（跨组）/ {@code -}（与分母无关）。这四值是 PRD §6.2 的分类，
 *                  不是实现自由发挥——读者拿它对照 §6.1 的四方分母表
 * @param aLabel    A 侧标签（如 {@code table1.total}）
 * @param aValue    A 侧值。**{@code null} 表示「这一侧根本没取到」**，
 *                  与「取到 0」是两件事：前者要判 UNKNOWN，后者是一个确定事实
 * @param aSource   A 侧来源（可直接复调的接口路径 + 参数原文）
 * @param bLabel    B 侧标签
 * @param bValue    B 侧值
 * @param bSource   B 侧来源
 * @param verdict   判定。三态见 {@link Verdict}
 * @param gap       允许不同类的差额；必须相等类为 {@code null}。
 *                  **不用 0 表示「相等」**：0 与「本项不适用差额」在 CSV 里
 *                  看起来一样，而读者一定会去算
 * @param explain   说明（中文，写给读者看）。PASS 写「相等」，
 *                  允许不同类写差额原因，UNKNOWN 写「为什么判不了」。
 *                  <b>不得为空</b>：无说明的 PASS 与无说明的 UNKNOWN
 *                  在接收方眼里同样可疑
 * @param itemClass 本项的类型。{@link ItemClass#DENOMINATOR} = 比的是「这批人有多少」，
 *                  UNKNOWN 视同 FAIL；{@link ItemClass#EVIDENCE} = 比文本或元数据，
 *                  UNKNOWN 允许出包但必须三处标注
 */
public record ConsistencyItem(String key, String name, String group,
                              String aLabel, Object aValue, String aSource,
                              String bLabel, Object bValue, String bSource,
                              Verdict verdict, Long gap, String explain,
                              ItemClass itemClass) {

    /** 三态判定（PRD §6.6） */
    public enum Verdict {
        /** 数字相等 / 关系符合声明 */
        PASS,
        /** 必须相等的数字不等，或关系不成立。**硬阻断** */
        FAIL,
        /** 记录本身缺失或不足以判定全等。分母类视同 FAIL，证据类允许出包须标注 */
        UNKNOWN
    }

    /**
     * 校验项类型。<b>只有两值，且没有第三值。</b>
     *
     * <p>命名上刻意<b>不叫 {@code DenominatorClass}</b>：证据类不是「分母类的兄弟」，
     * 它是另一件事——比的是<b>条件文本或元数据</b>，不是「这批人有多少」。
     * 叫成 denominator 的枚举会让后来的人下意识认为证据类是分母类的一个特例，
     * 于是把它的 UNKNOWN 也当成阻断，功能就被焊死了。
     */
    public enum ItemClass {
        /** 分母类：比的是两个应当相等（或应有大小关系）的人数量，UNKNOWN 视同 FAIL */
        DENOMINATOR("分母类"),
        /** 证据类：比的是条件文本 / 哈希 / 元数据，UNKNOWN 允许出包但须标注 */
        EVIDENCE("证据类");

        private final String label;

        ItemClass(String label) {
            this.label = label;
        }

        /** 中文标签，进 {@code consistency-check.csv} 的类型列 */
        public String label() {
            return label;
        }
    }

    public ConsistencyItem {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("ConsistencyItem.key 不能为空：日志与测试要靠它定位");
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("ConsistencyItem.name 不能为空：" + key);
        }
        // 无说明的 PASS/UNKNOWN 与无说明的 FAIL 同样不可接受：
        // 接收方读到的每一行都必须自己解释得通，不能靠回头问作者
        if (explain == null || explain.isBlank()) {
            throw new IllegalArgumentException(
                    "ConsistencyItem.explain 不能为空（" + key + "）：每一行都必须自我解释");
        }
        verdict = verdict == null ? Verdict.UNKNOWN : verdict;
        group = group == null || group.isBlank() ? "-" : group;
        // 类型必须由调用方写明。缺失时**不猜**：猜成证据类会放行该拦的包，
        // 猜成分母类会焊死功能——两种都错，而错的方向取决于谁来调用
        if (itemClass == null) {
            throw new IllegalArgumentException(
                    "ConsistencyItem.itemClass 必须显式给出（" + key + "）："
                            + "它是「该不该阻断」的唯一依据，不允许默认");
        }
    }

    /** 是否属于分母类（UNKNOWN 要视同 FAIL 的那一侧） */
    public boolean denominatorClass() {
        return itemClass == ItemClass.DENOMINATOR;
    }

    /** 是否阻断出包。**这是本记录唯一的「后果」判定**，不散落在调用方 */
    public boolean blocks() {
        return switch (verdict) {
            case FAIL -> true;
            // 分母类 UNKNOWN 视同 FAIL：判不了一致，就不能声称一致。
            // 证据类 UNKNOWN 只是缺口，写在包里的缺口声明正是它的去处
            case UNKNOWN -> denominatorClass();
            case PASS -> false;
        };
    }

    /** 是否为「允许出包但必须标注」的软缺口（PRD §7.2 的九条同构） */
    public boolean softGap() {
        return verdict == Verdict.UNKNOWN && !denominatorClass();
    }

    /**
     * 单条诊断短语，用于 {@link PackRefused#diagnosis()} 与页面差异表。
     *
     * <p>形态固定为「项名：A 值 vs B 值（判定）」，因为用户要看的是<b>差多少</b>，
     * 而不是「第 6 项未通过」。后者只会让他去数序号。
     */
    public String diagnosis() {
        StringBuilder sb = new StringBuilder(name).append("：")
                .append(aLabel).append('=').append(text(aValue))
                .append(" vs ").append(bLabel).append('=').append(text(bValue));
        if (gap != null) {
            sb.append("，差额 ").append(gap);
        }
        return sb.append("（").append(verdict).append("）").append(explain).toString();
    }

    /** 值的显示形态。null 显式写「未取到」而不是空——空会被读成 0 或「无所谓」 */
    private static String text(Object v) {
        return v == null ? "未取到" : String.valueOf(v);
    }
}
