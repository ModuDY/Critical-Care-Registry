package com.ccr.derived;

import java.util.List;

/**
 * 机械通气参数与肺保护性通气判定（任务 T4.4，课题 3）。
 * <p>
 * <b>实测约束（B 院达梦，{@code tools/dm-probe/vent2.txt}）：</b>
 * <table>
 *   <tr><th>编码</th><th>名称</th><th>记录数</th><th>患者数</th></tr>
 *   <tr><td>{@code oi_FiO2(设定值)}</td><td>FiO2 设定值</td><td>112,080</td><td>1,020</td></tr>
 *   <tr><td>{@code oi_peep}</td><td>PEEP 设定值 cmH2O</td><td>99,237</td><td>798</td></tr>
 *   <tr><td>{@code oi_Ppeak}</td><td>峰压</td><td>96,212</td><td>457</td></tr>
 *   <tr><td>{@code oi_vt}</td><td>潮气量</td><td>42,855</td><td>335</td></tr>
 *   <tr><td>{@code oi_VTE}</td><td>呼气潮气量</td><td>21,623</td><td>2,975</td></tr>
 * </table>
 *
 * <p><b>最关键的一个发现：{@code item_value} 是 VARCHAR，同一个"数值"有四种形态。</b>
 * 实测 PEEP 取值里同时存在 {@code '5'}、{@code '5.0'}、{@code ''}、{@code null}：
 * <pre>
 *   item_value=5     49012 条
 *   item_value=5.0      29 条   ← 字符串形式的浮点，直接转 int 会抛异常
 *   item_value=（空串） 1105 条  ← 不是 null，isBlank 判不出来会被当 0
 *   item_value=null     650 条
 * </pre>
 * 因此所有数值必须经 {@link #parse} 转换，<b>不能用 {@code Double.parseDouble} 直转</b>，
 * 也不可依赖「非 null 即有值」的假设——空串会被解析成 0，
 * 而 PEEP=0 在临床上意味着「未上机」，会把大量已上机患者排除。
 */
public final class VentilationParams {

    private VentilationParams() {
    }

    // ---------- 编码常量（实测，B 院达梦） ----------

    /** FiO2 设定值（%），覆盖 1,020 患者，是四个参数里覆盖最好的 */
    public static final String FIO2_SET = "oi_FiO2(设定值)";

    /** FiO2 瞬时值（%），仅 96 患者，覆盖远低于设定值——不宜作为主取数源 */
    public static final String FIO2_INSTANT = "oi_fio2";

    /** PEEP 设定值（cmH2O），798 患者 */
    public static final String PEEP = "oi_peep";

    /** 峰压（cmH2O），457 患者 */
    public static final String PEAK_PRESSURE = "oi_Ppeak";

    /** 潮气量（ml），335 患者 */
    public static final String TIDAL_VOLUME = "oi_vt";

    /**
     * 呼气潮气量（ml），2,975 患者。
     * <p>
     * <b>患者数是 {@code oi_vt} 的近 9 倍</b>（2,975 vs 335），说明实际录入的是这一项。
     * 但记录数只有 21,623（{@code oi_vt} 是 42,855），即人均记录更少。
     * 两者不等价：{@code oi_VTE} 是呼出侧实测值，{@code oi_vt} 是设定值。
     * <b>做肺保护性通气判定应用 VTE（实际接受的通气量）</b>，
     * 用设定值会把「设定 6ml/kg 但实际呼出 8ml/kg」的患者误判为达标。
     */
    public static final String EXPIRED_TIDAL_VOLUME = "oi_VTE";

    /**
     * 解析 {@code item_value} 字符串。
     * <p>
     * 处理实测存在的四种形态：{@code null}、空串、{@code '5.0'}、正常整数。
     *
     * @param raw 源值
     * @return 数值；无法解析或为空时返回 null（<b>不返回 0</b>）
     */
    public static Double parse(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            // 实测 1105 条空串。返回 0 会让 PEEP=0 被当成「未上机」
            return null;
        }
        try {
            return Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 一次通气参数观测。
     *
     * @param fio2Percent FiO2 百分数（40 表示 40%）
     * @param peepCmH2O PEEP cmH2O
     * @param tidalVolumeMl 潮气量 ml
     * @param peakPressureCmH2O 峰压 cmH2O
     */
    public record Snapshot(Double fio2Percent, Double peepCmH2O,
                           Double tidalVolumeMl, Double peakPressureCmH2O) {

        /**
         * 是否可判定为「正在机械通气」。
         * <p>
         * 判据是<b>有 PEEP 或 FiO2 设定值</b>——这两个只能由呼吸机产生。
         * 不用潮气量，因为自主呼吸患者也有潮气量监测。
         * <p>
         * <b>PEEP=0 不等于未上机</b>（部分模式可设为 0），
         * 因此这里判的是「有没有值」而不是「值是否大于 0」。
         */
        public boolean onVentilator() {
            return peepCmH2O != null || fio2Percent != null;
        }

        /** FiO2 转小数，供 SOFA 呼吸项用 */
        public Double fio2Fraction() {
            return fio2Percent == null ? null : fio2Percent / 100.0;
        }

        /**
         * 驱动压 = 峰压 − PEEP。
         * <p>
         * <b>这是近似值，不是真驱动压。</b>真驱动压用<b>平台压</b>（Pplat）而非峰压，
         * 峰压含气道阻力。课题 3 的限制里明确写了「未确认平台压前不开展驱动压研究」，
         * 因此本方法的结果<b>不可用于驱动压研究</b>，只能作为数据完整性的参考。
         */
        public Double drivingPressureApprox() {
            if (peakPressureCmH2O == null || peepCmH2O == null) {
                return null;
            }
            return peakPressureCmH2O - peepCmH2O;
        }

        /**
         * 潮气量按<b>预测体重</b>（PBW）折算 ml/kg。
         *
         * <p><b>必须用 PBW，不能用实际体重——这是 ARDSnet 原文的口径。</b>
         * {@link LungProtective} 的判据（≤6 ml/kg）出自 ARDSnet，
         * 而该标准的分母是「按身高性别推算的预测体重」：肺容积随身高增长，
         * 不随脂肪组织增长。用实际体重代 PBW 会让肥胖患者的 ml/kg
         * <b>系统性偏小</b>——一位 100kg/165cm 的患者 PBW 约 58kg，
         * 设定 500ml 潮气量按 PBW 是 8.6 ml/kg（明显超标），
         * 按实际体重却只有 5.0 ml/kg（判为「达标」）。
         *
         * <p>偏差方向固定为「更容易判达标」，即<b>高估肺保护性通气的达标率</b>，
         * 而这个指标正是课题 3 的主要结局。且肥胖患者在该指标上占比不低，
         * 偏差不会被样本量抵消。
         *
         * @param predictedBodyWeightKg 预测体重 kg（见 {@link #predictedBodyWeight}）
         * @return ml/kg；缺任一则返回 null
         */
        public Double tidalVolumePerKgPredicted(Double predictedBodyWeightKg) {
            if (tidalVolumeMl == null || predictedBodyWeightKg == null
                    || predictedBodyWeightKg <= 0) {
                return null;
            }
            return tidalVolumeMl / predictedBodyWeightKg;
        }

        /**
         * 潮气量按实际体重折算 ml/kg。
         *
         * <p><b>不要用它做 ARDSnet 达标判定。</b>保留此方法只为数据探索与
         * 完整性参考（例如与 PBW 口径比较、观察肥胖人群偏差）。
         * 达标判定请用 {@link #tidalVolumePerKgPredicted}。
         *
         * @param weightKg 实际体重 kg
         */
        public Double tidalVolumePerKg(Double weightKg) {
            if (tidalVolumeMl == null || weightKg == null || weightKg <= 0) {
                return null;
            }
            return tidalVolumeMl / weightKg;
        }
    }

    /**
     * 肺保护性通气达标判定（ARDSnet 标准）。
     *
     * <p><b>{@code tidalVolumePerKg} 必须是「ml/kg 预测体重」，不是实际体重。</b>
     * 构造它时请用
     * {@code new Snapshot(...).tidalVolumePerKgPredicted(predictedBodyWeight(身高, 男性))}。
     * 用实际体重会让肥胖患者更容易被判达标，而达标率正是课题 3 的主要结局。
     * 参数名不改是为了兼容既有调用方，含义已在
     * {@link Snapshot#tidalVolumePerKgPredicted} 中钉住。
     *
     * @param tidalVolumePerKg 潮气量 ml/kg <b>预测体重</b>
     * @param peepCmH2O PEEP
     * @param plateauPressureCmH2O 平台压；<b>为 null 时不参与判定</b>
     */
    public record LungProtective(Double tidalVolumePerKg, Double peepCmH2O,
                                 Double plateauPressureCmH2O) {

        /** 潮气量 ≤ 6 ml/kg 为达标；> 8 明显不达标；6–8 之间为灰区 */
        public Boolean lowTidalVolume() {
            if (tidalVolumePerKg == null) {
                return null;
            }
            return tidalVolumePerKg <= 6.0;
        }

        /** PEEP ≥ 5 cmH2O 为达到常用最低水平 */
        public Boolean adequatePeep() {
            if (peepCmH2O == null) {
                return null;
            }
            return peepCmH2O >= 5.0;
        }

        /**
         * 平台压 ≤ 30 cmH2O 为安全。
         * <p><b>没有平台压时返回 null，不返回 true</b>——
         * 用峰压代替平台压会系统性高估压力（峰压含阻力），把达标判成不达标。
         */
        public Boolean safePlateau() {
            if (plateauPressureCmH2O == null) {
                return null;
            }
            return plateauPressureCmH2O <= 30.0;
        }

        /**
         * 三项全部达标才为 true；<b>任一项缺失则返回 null</b>，不判为达标。
         * <p>
         * 「缺失即不达标」会把数据缺失混进临床结论，「缺失即达标」则相反；
         * 两者都会污染「达标率」这个核心指标。返回 null 让统计时能显式分层。
         */
        public Boolean allMet() {
            Boolean vt = lowTidalVolume();
            Boolean peep = adequatePeep();
            Boolean plat = safePlateau();
            if (vt == null || peep == null || plat == null) {
                return null;
            }
            return vt && peep && plat;
        }
    }

    /**
     * 按 ARDSnet 公式推算预测体重（PBW，predicted body weight）。
     *
     * <pre>
     *   男性 PBW (kg) = 50 + 0.91 × (身高cm − 152.4)
     *   女性 PBW (kg) = 45.5 + 0.91 × (身高cm − 152.4)
     * </pre>
     *
     * <p><b>为什么肺保护性通气必须用它而不是实际体重：</b>ARDSnet 的
     * 6 ml/kg 分母是 PBW——肺容积随身高增长，不随脂肪增长。
     * 用实际体重会让肥胖患者的 ml/kg 系统性偏小、更容易被判为达标，
     * 从而高估达标率（详见 {@link Snapshot#tidalVolumePerKgPredicted}）。
     *
     * <p><b>身高缺失时返回 null，不用 170cm 默认值兜底。</b>
     * 身高差 10cm 会让 PBW 差约 9kg，对 60kg 上下的患者就是 15% 的偏差；
     * 而这会直接改变「是否 ≤6ml/kg」的判定，方向取决于个体，
     * 假阴性假阳性都会出现。宁可记为缺项。
     *
     * @param heightCm 身高 cm
     * @param male     true 男性 / false 女性；<b>未知性别传 null</b>并返回 null
     * @return PBW kg；输入缺失或身高超出生理可信区间时返回 null
     */
    public static Double predictedBodyWeight(Double heightCm, Boolean male) {
        if (heightCm == null || male == null) {
            return null;
        }
        // 生理可信区间。超出范围的多为录入错误（如 17 或 1700），
        // 直接返回 null 而不是截断——截断会把明显错误变成一个看似合理的体重。
        if (heightCm < 100.0 || heightCm > 250.0) {
            return null;
        }
        double base = male ? 50.0 : 45.5;
        return base + 0.91 * (heightCm - 152.4);
    }

    /**
     * 从一段时间内的多次观测中取代表值。
     * <p>
     * 用<b>中位数</b>而非最大值或均值：单次参数受吸痰、体位改变等瞬时扰动，
     * 最大值会被个别异常记录拉高（实测 PEEP 有 16、20 这类高值），
     * 均值则受记录条数分布影响（记录多的时段权重过大）。
     *
     * @param values 同一天内该参数的多次观测，可含 null
     * @return 中位数；无有效值时返回 null
     */
    public static Double median(List<Double> values) {
        if (values == null) {
            return null;
        }
        List<Double> valid = values.stream().filter(v -> v != null).sorted().toList();
        if (valid.isEmpty()) {
            return null;
        }
        int n = valid.size();
        if (n % 2 == 1) {
            return valid.get(n / 2);
        }
        return (valid.get(n / 2 - 1) + valid.get(n / 2)) / 2.0;
    }

    /**
     * 由 PEEP 与 FiO2 序列推断机械通气区间（课题 3 的关键规则）。
     * <p>
     * <b>为什么不直接读插管医嘱：</b>实测插管与呼吸机使用并非一一对应，
     * 课题 3 明确要求「结合插管、管路和医嘱确定有效通气区间」。
     * 本方法从参数侧给一个独立来源，用于与医嘱侧交叉验证——
     * 两者不一致的病例正是需要人工核查的。
     * <p>
     * 判据：<b>连续两次观测有 PEEP 或 FiO2 设定值</b>视为通气中。
     * 单次记录可能是误录（实测存在孤立的 PEEP 记录），连续两次更可靠。
     *
     * <p><b>原实现与这段判据不一致：</b>注释写「连续两次」，代码却是
     * {@code count(onVentilator) / size}——把<b>单次</b>孤立记录也算作通气中。
     * 这是一个「注释描述 A、代码实现 B」的缺陷，且无法从结果看出：
     * 占比只比真实值略高，看起来完全合理。若有患者在非通气期只被记录了一次
     * 误录的 PEEP，就会被整段计入通气中。
     *
     * <p>本方法按注释的本意实现：只有<b>相邻两条</b>都满足 {@link Snapshot#onVentilator()}
     * 时才把这两条各计一次。因此孤立的单次记录不计入。
     *
     * @param snapshots 按时间升序的观测序列
     * @return 通气中观测的占比；序列为空时返回 null
     */
    public static Double ventilatedRatio(List<Snapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return null;
        }
        int n = snapshots.size();
        if (n == 1) {
            // 只有一条记录：没有「相邻两条」，按判据无法确认为通气中。
            // 返回 0 而不是 1——单条孤立记录正是这个判据要排除的情形。
            return 0.0;
        }
        int counted = 0;
        for (int i = 0; i < n; i++) {
            boolean pairWithPrev = i > 0
                    && snapshots.get(i).onVentilator()
                    && snapshots.get(i - 1).onVentilator();
            boolean pairWithNext = i < n - 1
                    && snapshots.get(i).onVentilator()
                    && snapshots.get(i + 1).onVentilator();
            if (pairWithPrev || pairWithNext) {
                counted++;
            }
        }
        return (double) counted / n;
    }
}
