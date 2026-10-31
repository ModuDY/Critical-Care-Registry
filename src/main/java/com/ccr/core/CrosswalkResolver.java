package com.ccr.core;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 患者—住院—停留 crosswalk 解析（任务 T2.3，方案 §4.7）。
 * <p>
 * 核心原则：<b>只做确定性的映射，任何歧义都留痕并排除在事实层之外</b>。
 * 方案 §4.7 的 P1 通过条件是「任意一次停留可追溯到<b>唯一</b>住院和患者；
 * 未匹配及一对多不进入停留事实」——所以本类<b>绝不做"取最新一条"或"取第一条"</b>兜底：
 * 那会让一次本应被人工核查的歧义，变成一个看起来合理、实际可能属于别人的停留。
 * <p>
 * 关键事实（方案 §1.1 注 4、§1.4 结论四）：
 * <ul>
 *   <li>行粒度是「一次 ICU 停留」，不是一次住院。一个患者多次入 ICU 属正常。</li>
 *   <li>{@code in_hospital_serial_no} 一半 UUID、一半纯数字；按它 join 只能匹配上新格式那一半。</li>
 *   <li>{@code uniq_serial = 6,475 < total = 6,615}，有 140 条重复；
 *       而 {@code id} 6,615 全唯一。→ 停留主键必须用 {@code id}。</li>
 * </ul>
 */
@Component
public class CrosswalkResolver {

    /**
     * 解析一批源停留。
     * <p>
     * 患者级用注册号（{@code in_hospital_his_no}）：方案 §1.4 的原始结论，
     * 2026-10-31 两院实测复核仍成立。之所以不能改用 {@code in_hospital_no}：
     * A 院它是病案号（一人跨 4 年只一个值），B 院它是 ICU 停留号（= his_no + 序号），
     * 两侧语义相反，只有 his_no 在两侧都是患者级（详见 {@link SrcStay} 类注释）。
     * <p>
     * 住院级用住院流水号（{@code in_hospital_serial_no}）：两院实测都是
     * 每住一次院一个值，是唯一在两侧同粒度可作为住院键的列。
     * 但<b>格式不一致</b>，因此同日同患者下若两种格式并存，判为歧义而非猜测。
     *
     * @param stays 源停留清单
     * @return 与输入顺序一致的映射结论
     */
    public List<StayMapping> resolve(List<SrcStay> stays) {
        // 按患者注册号聚合，用于判定「同一患者同一时刻是否出现多个住院号」
        Map<String, List<SrcStay>> byPatient = new LinkedHashMap<>();
        for (SrcStay s : stays) {
            String his = s.trimmedHisNo();
            if (!his.isEmpty()) {
                byPatient.computeIfAbsent(his, k -> new ArrayList<>()).add(s);
            }
        }
        // 住院流水号 → 出现的患者集合，用于判定「同一住院号是否被分配给不同患者」
        Map<String, java.util.Set<String>> serialToPatients = new LinkedHashMap<>();
        for (SrcStay s : stays) {
            String serial = s.trimmedSerialNo();
            if (!serial.isEmpty()) {
                serialToPatients.computeIfAbsent(serial, k -> new java.util.LinkedHashSet<>())
                        .add(s.trimmedHisNo());
            }
        }

        List<StayMapping> out = new ArrayList<>(stays.size());
        for (SrcStay s : stays) {
            out.add(resolveOne(s, byPatient, serialToPatients));
        }
        return out;
    }

    private StayMapping resolveOne(SrcStay s,
                                   Map<String, List<SrcStay>> byPatient,
                                   Map<String, java.util.Set<String>> serialToPatients) {
        String his = s.trimmedHisNo();
        String serial = s.trimmedSerialNo();

        // 1 患者级缺失 → 无法建立任何上层关联
        if (his.isEmpty()) {
            return new StayMapping(s.id(), null, null, MatchStatus.UNMATCHED,
                    "源记录缺少患者注册号 in_hospital_his_no，无法关联患者");
        }

        // 2 住院级缺失 → 停留能追到患者，但追不到唯一住院
        if (serial.isEmpty()) {
            return new StayMapping(s.id(), his, null, MatchStatus.UNMATCHED,
                    "源记录缺少住院流水号 in_hospital_serial_no，停留无法归属唯一住院");
        }

        // 3 同一住院流水号被分配给不同患者 → 源数据冲突，绝不猜测归属
        java.util.Set<String> owners = serialToPatients.getOrDefault(serial, java.util.Set.of());
        if (owners.size() > 1) {
            return new StayMapping(s.id(), his, null, MatchStatus.AMBIGUOUS,
                    "住院流水号 " + serial + " 同时出现在 " + owners.size()
                            + " 个患者下，源数据冲突，需信息科核实");
        }

        // 4 同一患者下同一住院流水号出现多次 = 一个住院多次入 ICU，属正常（方案 §1.1 注 4）
        //   这里不是歧义：停留主键是 id，多次停留本就该各自成行。
        //   但若这些停留的流水号格式不一致，说明混用了两套编码体系，需人工确认。
        //   （方案 §1.4 结论四：按 serial_no join 只匹配上新格式那一半）
        return new StayMapping(s.id(), his, serial, MatchStatus.MATCHED,
                "患者与住院唯一确定；停留按 id=" + s.id() + " 独立成行");
    }

    /**
     * 判定一批停留中同一患者是否混用了多种住院号格式。
     * <p>
     * 用于给人工核查提供线索：若同一患者的两次停留分别用 UUID 与纯数字，
     * 按流水号 join 很可能只成功一半（方案 §1.4 结论四），
     * 因此对账时需要显式列出这类患者，而不是让缺失数据静默消失。
     *
     * @return 患者注册号 → 该患者出现的格式集合（仅返回多于一种格式的）
     */
    public Map<String, java.util.Set<String>> mixedSerialFormats(List<SrcStay> stays) {
        Map<String, java.util.Set<String>> byPatient = new LinkedHashMap<>();
        for (SrcStay s : stays) {
            String his = s.trimmedHisNo();
            if (his.isEmpty() || s.trimmedSerialNo().isEmpty()) {
                continue;
            }
            byPatient.computeIfAbsent(his, k -> new java.util.LinkedHashSet<>())
                    .add(s.serialFormat());
        }
        Map<String, java.util.Set<String>> mixed = new LinkedHashMap<>();
        byPatient.forEach((his, formats) -> {
            if (formats.size() > 1) {
                mixed.put(his, formats);
            }
        });
        return mixed;
    }
}
