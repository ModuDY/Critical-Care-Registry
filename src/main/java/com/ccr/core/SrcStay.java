package com.ccr.core;

/**
 * 源侧一条 ICU 停留（来自 {@code patient_info} 的一行）。
 * <p>
 * 三个键的层级（方案 §1.4）：
 * <pre>
 *   in_hospital_his_no     患者注册号  → 患者级
 *   in_hospital_serial_no  住院流水号  → 住院次级
 *   id                     ICU 停留    → 停留级
 * </pre>
 * <b>行粒度是「一次 ICU 停留」</b>：A 院 6,616 行对应 6,272 个注册号，
 * 一个患者多次入 ICU 是正常现象，不是数据错误（方案 §1.1 注 4）。
 *
 * @param id       停留主键（源侧 {@code patient_info.id}，6,615 全唯一）
 * @param hisNo    患者注册号，可能为空
 * @param serialNo 住院流水号，可能为空，且实测一半是 UUID 一半是纯数字（方案 §1.4 结论四）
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
