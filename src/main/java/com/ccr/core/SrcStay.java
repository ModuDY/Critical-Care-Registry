package com.ccr.core;

/**
 * 源侧一条 ICU 停留（来自 {@code patient_info} 的一行）。
 * <p>
 * 三个键的层级（方案 §1.4，经 2026-10-31 两院实测校准）：
 * <pre>
 *   in_hospital_his_no     患者注册号  → 患者级
 *   in_hospital_serial_no  住院流水号  → 住院次级
 *   id                     ICU 停留    → 停留级
 * </pre>
 * <b>行粒度是「一次 ICU 停留」</b>：A 院 6,623 行对应 6,279 个注册号，
 * 一个患者多次入 ICU 是正常现象，不是数据错误（方案 §1.1 注 4）。
 *
 * <p><b>为什么患者级必须是 {@code in_hospital_his_no}：</b>
 * 原文档说用 {@code in_hospital_no}，实测两院都不成立，且语义相反——
 * <pre>
 *   列               A 院 distinct   B 院 distinct   实际语义
 *   in_hospital_no        6,027           3,255      A：病案号／B：ICU 停留号
 *   in_hospital_serial_no 6,483           3,026      每住一次院一个
 *   in_hospital_his_no    6,279           3,027      患者注册号
 * </pre>
 * A 院样例（his_no=300128296）：{@code in_hospital_no} 从 2022-10 到 2026-09
 * 始终是同一个值，而此时 serial_no 已换了 12 次、对应 12 次住院。
 * 把它当患者键 → 一个人的 12 次住院全落进一条 dim_patient；
 * B 院则相反，{@code in_hospital_no = his_no + 3 位序号}（1000624493003），
 * 是 ICU 停留号，当患者键会把一个人拆成 8 个。
 *
 * @param id       停留主键（源侧 {@code patient_info.id}，6,615 全唯一）
 * @param hisNo    患者注册号（源 {@code in_hospital_his_no}），可能为空
 * @param serialNo 住院流水号（源 {@code in_hospital_serial_no}），可能为空，
 *                 且实测 A 院一半 UUID 一半纯数字（方案 §1.4 结论四）
 */
public record SrcStay(String id, String hisNo, String serialNo) {

    public SrcStay {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("停留主键 id 不能为空");
        }
    }

    public String trimmedHisNo() {
        return hisNo == null ? "" : hisNo.trim();
    }

    public String trimmedSerialNo() {
        return serialNo == null ? "" : serialNo.trim();
    }

    /**
     * 住院流水号格式（方案 §1.4 结论四：一半 UUID、一半纯数字）。
     * <p>
     * 记录格式的意义：若某患者的两条停留分别是 UUID 与纯数字，
     * 说明它们来自不同年代的两种编码体系，**不能假定可互相比较**。
     */
    public String serialFormat() {
        String s = trimmedSerialNo();
        if (s.isEmpty()) {
            return "empty";
        }
        if (s.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            return "uuid";
        }
        if (s.matches("\\d+")) {
            return "numeric";
        }
        return "other";
    }
}
